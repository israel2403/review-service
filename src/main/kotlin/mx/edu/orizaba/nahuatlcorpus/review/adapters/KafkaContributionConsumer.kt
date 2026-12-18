package mx.edu.orizaba.nahuatlcorpus.review.adapters

import java.time.Duration
import java.util.UUID
import kotlinx.serialization.json.Json
import mx.edu.orizaba.nahuatlcorpus.review.application.AssignmentEvents
import mx.edu.orizaba.nahuatlcorpus.review.application.ContributionEvent
import mx.edu.orizaba.nahuatlcorpus.review.application.ContributionEvents
import mx.edu.orizaba.nahuatlcorpus.review.ports.Transactions
import org.apache.kafka.clients.consumer.Consumer
import org.apache.kafka.clients.consumer.ConsumerRebalanceListener
import org.apache.kafka.clients.consumer.ConsumerRecord
import org.apache.kafka.clients.consumer.OffsetAndMetadata
import org.apache.kafka.common.TopicPartition
import org.slf4j.LoggerFactory

class KafkaContributionConsumer(
    private val consumer: Consumer<String, String>,
    topic: String,
    private val events: ContributionEvents,
    private val transactions: Transactions,
    private val retryMs: Long,
    private val assignmentsTopic: String,
    private val assignments: AssignmentEvents,
) : AutoCloseable {
    private val retryAt = mutableMapOf<TopicPartition, Long>()

    init {
        consumer.subscribe(listOf(topic, assignmentsTopic), object : ConsumerRebalanceListener {
            override fun onPartitionsRevoked(partitions: Collection<TopicPartition>) {
                retryAt.keys.removeAll(partitions.toSet())
            }

            override fun onPartitionsAssigned(partitions: Collection<TopicPartition>) = Unit
        })
    }

    @Synchronized
    fun poll() {
        try {
            val ready = retryAt.filterValues { it - System.nanoTime() <= 0 }.keys
            if (ready.isNotEmpty()) {
                consumer.resume(ready)
                retryAt.keys.removeAll(ready)
            }
            for (record in consumer.poll(Duration.ofMillis(500))) process(record)
        } catch (_: Exception) {
            log.warn("Kafka review poll failed")
        }
    }

    private fun process(record: ConsumerRecord<String, String>) {
        val partition = TopicPartition(record.topic(), record.partition())
        // The production consumer polls at most one record, but never process later offsets
        // from a partition once a record on it has failed.
        if (partition in retryAt) return

        var event: ContributionEvent? = null
        try {
            val decoded = json.decodeFromString<ContributionEvent>(record.value())
            event = decoded
            transactions.run {
                if (record.topic() == assignmentsTopic) assignments.apply(record.key(), decoded)
                else events.apply(decoded)
            }
            consumer.commitSync(mapOf(partition to OffsetAndMetadata(record.offset() + 1)), Duration.ofSeconds(5))
        } catch (_: Exception) {
            val id = (event?.eventId ?: header(record, "eventId"))?.let { runCatching { UUID.fromString(it) }.getOrNull() }
            val type = (event?.type ?: header(record, "type"))?.takeIf { eventType.matches(it) }
            log.warn("Kafka review event failed: eventId={} type={} partition={} offset={}",
                id, type, record.partition(), record.offset())
            if (partition in consumer.assignment()) {
                consumer.seek(partition, record.offset())
                consumer.pause(setOf(partition))
                retryAt[partition] = System.nanoTime() + Duration.ofMillis(retryMs).toNanos()
            }
        }
    }

    @Synchronized
    override fun close() = consumer.close(Duration.ofSeconds(5))

    private fun header(record: ConsumerRecord<String, String>, name: String): String? =
        record.headers().lastHeader(name)?.value()?.takeIf { it.size <= 80 }?.decodeToString()

    private companion object {
        val json = Json { ignoreUnknownKeys = true }
        val eventType = Regex("[A-Za-z][A-Za-z0-9]{0,79}")
        val log = LoggerFactory.getLogger(KafkaContributionConsumer::class.java)
    }
}
