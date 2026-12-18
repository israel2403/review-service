package mx.edu.orizaba.nahuatlcorpus.review.integration

import java.time.Duration
import java.time.Instant
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import mx.edu.orizaba.nahuatlcorpus.review.adapters.JdbcAssignments
import mx.edu.orizaba.nahuatlcorpus.review.adapters.JdbcContributionProjection
import mx.edu.orizaba.nahuatlcorpus.review.adapters.JdbcTransactions
import mx.edu.orizaba.nahuatlcorpus.review.adapters.KafkaContributionConsumer
import mx.edu.orizaba.nahuatlcorpus.review.application.AssignmentEvents
import mx.edu.orizaba.nahuatlcorpus.review.application.ContributionEvent
import mx.edu.orizaba.nahuatlcorpus.review.application.ContributionEvents
import mx.edu.orizaba.nahuatlcorpus.review.ports.Transactions
import org.apache.kafka.clients.admin.Admin
import org.apache.kafka.clients.admin.NewTopic
import org.apache.kafka.clients.consumer.KafkaConsumer
import org.apache.kafka.clients.producer.KafkaProducer
import org.apache.kafka.clients.producer.ProducerRecord
import org.apache.kafka.common.TopicPartition
import org.apache.kafka.common.serialization.StringDeserializer
import org.apache.kafka.common.serialization.StringSerializer
import org.flywaydb.core.Flyway
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.transaction.support.TransactionTemplate
import org.testcontainers.kafka.KafkaContainer
import org.testcontainers.postgresql.PostgreSQLContainer

class KafkaProjectionIT {
    @Test
    fun replayFromKafkaProjectsOnceAndCommitsOnlyAfterTheDatabase() {
        PostgreSQLContainer("postgres:17-alpine").use { postgres ->
            KafkaContainer("apache/kafka:4.0.0").use { kafka ->
                postgres.start()
                kafka.start()
                projectEvents(postgres, kafka)
            }
        }
    }

    private fun projectEvents(postgres: PostgreSQLContainer, kafka: KafkaContainer) {
        val source = DriverManagerDataSource(postgres.jdbcUrl, postgres.username, postgres.password)
        Flyway.configure().dataSource(source).schemas("review_service").defaultSchema("review_service").load().migrate()
        val db = JdbcClient.create(source)
        val projection = JdbcContributionProjection(db)
        val tx = JdbcTransactions(TransactionTemplate(DataSourceTransactionManager(source)))
        val id = UUID.randomUUID().toString()
        val events = events(id)
        fun snapshot() = listOf("contributors", "contributions", "takes").map { table ->
            db.sql("SELECT to_jsonb(item)::text FROM review_service.$table AS item").query(String::class.java).list()
        }
        fun processed() = db.sql("SELECT count(*) FROM review_service.processed_events").query(Long::class.javaObjectType).single()

        val bootstrap = mapOf("bootstrap.servers" to kafka.bootstrapServers)
        Admin.create(bootstrap).use { it.createTopics(listOf(NewTopic(topic, 1, 1.toShort()), NewTopic(assignmentsTopic, 3, 1.toShort()))).all().get() }
        KafkaProducer(bootstrap, StringSerializer(), StringSerializer()).use { producer ->
            for (event in events + events) {
                producer.send(ProducerRecord(topic, id, Json.encodeToString(ContributionEvent.serializer(), event))).get()
            }
        }
        val consumerConfig = bootstrap + mapOf(
            "group.id" to "review", "auto.offset.reset" to "earliest", "enable.auto.commit" to false,
            "isolation.level" to "read_committed", "max.poll.records" to 1,
        )
        val consumer = KafkaConsumer(consumerConfig, StringDeserializer(), StringDeserializer())
        val partition = TopicPartition(topic, 0)
        fun offset() = consumer.committed(setOf(partition))[partition]?.offset()
        var reject = true
        var rejectionObserved = false
        val retryTx = object : Transactions {
            override fun <T : Any> run(block: () -> T): T = tx.run {
                val result = block()
                if (reject) {
                    reject = false
                    rejectionObserved = true
                    error("Simulate a database rollback after projection")
                }
                result
            }
        }
        KafkaContributionConsumer(consumer, topic, ContributionEvents(projection), retryTx, 10,
            assignmentsTopic, AssignmentEvents(JdbcAssignments(db))).use { adapter ->
            val deadline = Instant.now().plusSeconds(30)
            while (!rejectionObserved && Instant.now().isBefore(deadline)) adapter.poll()
            assertEquals(true, rejectionObserved)
            assertEquals(0L, processed())
            assertNull(offset())
            val expectedOffset = events.size * 2L
            while (offset() != expectedOffset && Instant.now().isBefore(deadline)) adapter.poll()
            assertEquals(expectedOffset, offset())

            val contributor = UUID.randomUUID().toString()
            val reviewer = UUID.randomUUID().toString()
            val assignmentPartition = TopicPartition(assignmentsTopic, 0)
            fun assignment(version: Int, specialist: String?) = ContributionEvent(
                UUID.randomUUID().toString(), "ContributorAssignmentChanged", 1, "2026-01-01T00:00:00Z",
                buildJsonObject {
                    put("contributorId", contributor)
                    put("specialistId", specialist)
                    put("assignmentVersion", version)
                },
            )
            val latest = assignment(2, reviewer)
            val assignmentEvents = listOf(latest, assignment(1, null), latest, assignment(3, null))
            KafkaProducer(bootstrap, StringSerializer(), StringSerializer()).use { producer ->
                for (event in assignmentEvents) {
                    producer.send(ProducerRecord(assignmentsTopic, 0, contributor,
                        Json.encodeToString(ContributionEvent.serializer(), event))).get()
                }
            }
            val assignmentDeadline = Instant.now().plusSeconds(30)
            fun assignmentOffset() = consumer.committed(setOf(assignmentPartition))[assignmentPartition]?.offset()
            while (assignmentOffset() != assignmentEvents.size.toLong() && Instant.now().isBefore(assignmentDeadline)) adapter.poll()
            assertEquals(assignmentEvents.size.toLong(), assignmentOffset())
            assertEquals(1L, db.sql("""
                SELECT count(*) FROM review_service.assignments
                WHERE contributor_id = :id AND specialist_id IS NULL AND assignment_version = 3
            """).param("id", UUID.fromString(contributor)).query(Long::class.javaObjectType).single())
        }
        assertEquals(events.size.toLong(), processed())
        assertEquals(listOf(1, 1, 1), snapshot().map { it.size })
        assertEquals("SENT", db.sql("SELECT sent_state FROM review_service.contributions WHERE id = :id")
            .param("id", UUID.fromString(id)).query(String::class.java).single())
        assertEquals(1, db.sql("SELECT number FROM review_service.takes WHERE contribution_id = :id")
            .param("id", UUID.fromString(id)).query(Int::class.javaObjectType).single())
    }

    private fun events(id: String): List<ContributionEvent> {
        val time = "2026-01-01T00:00:00Z"
        return listOf(
            "ContributionAnnounced" to """{
                "id":"$id", "publicCode":1, "contributorId":"${UUID.randomUUID()}",
                "contributorName":"Ana", "kind":"WORD", "nahuatlText":"Ātl", "spanishText":"Agua",
                "translationState":"COMPLETE", "knownWord":null, "knownWordMeaning":null,
                "categoryCode":"naturaleza", "variantCode":"zongolica-ver",
                "notes":null, "recordedAt":null, "createdAt":"$time"
            }""",
            "TakeStored" to """{
                "contributionId":"$id", "number":1, "style":"NORMAL", "durationMs":400,
                "peakDbfs":-10.0, "clipped":false, "uploadedAt":"$time"
            }""",
            "ContributionSubmitted" to """{"contributionId":"$id", "submittedAt":"$time"}""",
            "FutureEvent" to "{}",
        ).map { (type, data) ->
            ContributionEvent(UUID.randomUUID().toString(), type, 1, time, Json.decodeFromString<JsonObject>(data))
        }
    }

    private companion object {
        const val topic = "recording.contributions"
        const val assignmentsTopic = "admin.assignments"
    }
}
