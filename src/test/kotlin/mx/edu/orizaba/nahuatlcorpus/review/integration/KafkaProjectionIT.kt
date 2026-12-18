package mx.edu.orizaba.nahuatlcorpus.review.integration

import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.Executors
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import mx.edu.orizaba.nahuatlcorpus.review.adapters.JdbcAssignments
import mx.edu.orizaba.nahuatlcorpus.review.adapters.JdbcFeedProjection
import mx.edu.orizaba.nahuatlcorpus.review.adapters.JdbcTransactions
import mx.edu.orizaba.nahuatlcorpus.review.adapters.KafkaContributionConsumer
import mx.edu.orizaba.nahuatlcorpus.review.application.AssignmentEvents
import mx.edu.orizaba.nahuatlcorpus.review.application.ContributionEvent
import mx.edu.orizaba.nahuatlcorpus.review.application.ContributionEvents
import mx.edu.orizaba.nahuatlcorpus.review.application.FeedPoller
import mx.edu.orizaba.nahuatlcorpus.review.ports.FeedClient
import mx.edu.orizaba.nahuatlcorpus.review.ports.FeedEvent
import mx.edu.orizaba.nahuatlcorpus.review.ports.FeedPage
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
    fun replayFromKafkaMatchesFeedAndCommitsOnlyAfterTheDatabase() {
        PostgreSQLContainer("postgres:17-alpine").use { postgres ->
            KafkaContainer("apache/kafka:4.0.0").use { kafka ->
                postgres.start()
                kafka.start()
                compareSources(postgres, kafka)
            }
        }
    }

    private fun compareSources(postgres: PostgreSQLContainer, kafka: KafkaContainer) {
        val source = DriverManagerDataSource(postgres.jdbcUrl, postgres.username, postgres.password)
        Flyway.configure().dataSource(source).schemas("review_service").defaultSchema("review_service").load().migrate()
        val db = JdbcClient.create(source)
        val projection = JdbcFeedProjection(db)
        val tx = JdbcTransactions(TransactionTemplate(DataSourceTransactionManager(source)))
        val id = UUID.randomUUID().toString()
        val page = events(id)
        fun snapshot() = listOf("contributors", "contributions", "takes").map { table ->
            db.sql("SELECT to_jsonb(item)::text FROM review_service.$table AS item").query(String::class.java).list()
        }
        fun processed() = db.sql("SELECT count(*) FROM review_service.processed_events").query(Long::class.javaObjectType).single()

        Executors.newSingleThreadExecutor().use { executor ->
            val feed = FeedClient { after, _ -> FeedPage(page.filter { it.seq > after }, page.last().seq) }
            val poller = FeedPoller(feed, projection, tx, Clock.systemUTC(), executor) { error("Unexpected feed failure") }
            poller.poll()
        }
        val fromFeed = snapshot()
        assertEquals(listOf(1, 1, 1), fromFeed.map { it.size })
        assertEquals(page.last().seq, projection.cursor())
        assertEquals(page.size.toLong(), processed())
        db.sql("TRUNCATE review_service.contributors, review_service.contributions, review_service.takes, review_service.processed_events CASCADE").update()
        projection.advance(0)

        val bootstrap = mapOf("bootstrap.servers" to kafka.bootstrapServers)
        Admin.create(bootstrap).use { it.createTopics(listOf(NewTopic(topic, 1, 1.toShort()), NewTopic(assignmentsTopic, 3, 1.toShort()))).all().get() }
        KafkaProducer(bootstrap, StringSerializer(), StringSerializer()).use { producer ->
            for (event in page + page) {
                val value = ContributionEvent(event.eventId, event.type, event.version, event.occurredAt, event.data)
                producer.send(ProducerRecord(topic, id, Json.encodeToString(ContributionEvent.serializer(), value))).get()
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
            val expectedOffset = page.size * 2L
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
        assertEquals(0L, projection.cursor())
        assertEquals(page.size.toLong(), processed())
        assertEquals(fromFeed, snapshot())
    }

    private fun events(id: String): List<FeedEvent> {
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
        ).mapIndexed { index, (type, data) ->
            FeedEvent(index + 1L, UUID.randomUUID().toString(), type, 1, time, Json.decodeFromString<JsonObject>(data))
        }
    }

    private companion object {
        const val topic = "recording.contributions"
        const val assignmentsTopic = "admin.assignments"
    }
}
