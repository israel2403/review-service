package mx.edu.orizaba.nahuatlcorpus.review.application

import java.time.Instant
import java.util.UUID
import kotlin.test.*
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import mx.edu.orizaba.nahuatlcorpus.review.adapters.KafkaContributionConsumer
import mx.edu.orizaba.nahuatlcorpus.review.domain.Contribution
import mx.edu.orizaba.nahuatlcorpus.review.domain.Take
import mx.edu.orizaba.nahuatlcorpus.review.ports.AssignmentProjection
import mx.edu.orizaba.nahuatlcorpus.review.ports.FeedProjection
import mx.edu.orizaba.nahuatlcorpus.review.ports.Transactions
import org.apache.kafka.clients.consumer.ConsumerRecord
import org.apache.kafka.clients.consumer.MockConsumer
import org.apache.kafka.common.TopicPartition

class AssignmentEventsTest {
    private val owner = UUID.randomUUID()
    private val specialist = UUID.randomUUID()
    private val other = UUID.randomUUID()
    private val at = Instant.parse("2026-12-10T00:00:00Z")
    private data class Assignment(val specialist: UUID?, val version: Int, val updatedAt: Instant)
    private var current: Assignment? = null
    private val events = AssignmentEvents(AssignmentProjection { contributor, assigned, version, updatedAt ->
        assertEquals(owner, contributor)
        if (version > (current?.version ?: -1)) current = Assignment(assigned, version, updatedAt)
    })

    @Test
    fun consumerCommitsAssignmentsAndLeavesBadKeysUncommitted() {
        val topic = "admin.assignments"
        val partition = TopicPartition(topic, 0)
        val consumer = MockConsumer<String, String>("earliest")
        val transactions = object : Transactions {
            override fun <T : Any> run(block: () -> T): T = block()
        }
        val unusedFeed = object : FeedProjection {
            override fun cursor(lock: Boolean): Long = error("Unexpected recording event")
            override fun advance(seq: Long): Unit = error("Unexpected recording event")
            override fun markProcessed(event: UUID): Boolean = error("Unexpected recording event")
            override fun announce(contribution: Contribution, occurredAt: Instant): Unit = error("Unexpected recording event")
            override fun storeTake(id: UUID, take: Take): Unit = error("Unexpected recording event")
            override fun submit(id: UUID, at: Instant): Unit = error("Unexpected recording event")
            override fun delete(id: UUID): Unit = error("Unexpected recording event")
        }
        KafkaContributionConsumer(consumer, "recording.contributions", ContributionEvents(unusedFeed),
            transactions, 60_000, topic, events).use { adapter ->
            assertEquals(setOf("recording.contributions", topic), consumer.subscription())
            consumer.updateBeginningOffsets(mapOf(partition to 0L))
            consumer.rebalance(listOf(partition))
            fun deliver(offset: Long, event: ContributionEvent, key: UUID = owner) {
                consumer.addRecord(ConsumerRecord(topic, 0, offset, key.toString(), Json.encodeToString(event)))
                adapter.poll()
            }

            val latest = event(specialist, 2)
            deliver(0, latest)
            assertEquals(Assignment(specialist, 2, at), current)
            deliver(1, event(other, 1))
            deliver(2, latest)
            deliver(3, event(other, 2))
            assertEquals(Assignment(specialist, 2, at), current)
            deliver(4, event(null, 3))
            assertEquals(Assignment(null, 3, at), current)
            deliver(5, event(other, 4).copy(type = "Unknown"))
            assertEquals(6L, consumer.committed(setOf(partition))[partition]?.offset())
            assertEquals(Assignment(null, 3, at), current)

            deliver(6, event(other, 4), key = other)
            assertEquals(6L, consumer.committed(setOf(partition))[partition]?.offset())
            assertEquals(setOf(partition), consumer.paused())
            assertEquals(Assignment(null, 3, at), current)
        }
    }

    @Test
    fun rejectsUnsupportedEnvelopeVersionAndMalformedAssignments() {
        assertFailsWith<IllegalArgumentException> { events.apply(owner.toString(), event(specialist, 1).copy(version = 2)) }
        assertFailsWith<IllegalArgumentException> { events.apply(owner.toString(), event(specialist, -1)) }
        assertFailsWith<IllegalArgumentException> { events.apply(null, event(specialist, 1)) }
        assertNull(current)
    }

    private fun event(specialist: UUID?, version: Int) = ContributionEvent(
        UUID.randomUUID().toString(), "ContributorAssignmentChanged", 1, at.toString(), buildJsonObject {
            put("contributorId", owner.toString())
            put("specialistId", specialist?.toString())
            put("assignmentVersion", version)
        },
    )
}
