package mx.edu.orizaba.nahuatlcorpus.review.adapters

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import mx.edu.orizaba.nahuatlcorpus.review.ports.PendingVerdictEvent
import mx.edu.orizaba.nahuatlcorpus.review.ports.VerdictPublisher
import org.apache.kafka.clients.producer.Producer
import org.apache.kafka.clients.producer.ProducerRecord

class KafkaVerdictPublisher(private val producer: Producer<String, String>, private val topic: String) : VerdictPublisher {
    override fun publish(pending: PendingVerdictEvent) {
        val event = pending.event
        val id = pending.eventId.toString()
        val envelope = buildJsonObject {
            put("eventId", id)
            put("type", event.type)
            put("version", 1)
            put("occurredAt", event.occurredAt.toString())
            put("data", event.data)
        }
        val record = ProducerRecord(topic, event.contributionId.toString(), envelope.toString())
        record.headers().add("eventId", id.toByteArray()).add("type", event.type.toByteArray())
        try {
            producer.send(record).get()
        } catch (error: InterruptedException) {
            Thread.currentThread().interrupt()
            throw error
        }
    }
}
