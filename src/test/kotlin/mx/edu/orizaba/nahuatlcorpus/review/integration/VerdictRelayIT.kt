package mx.edu.orizaba.nahuatlcorpus.review.integration

import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import mx.edu.orizaba.nahuatlcorpus.review.adapters.JdbcContributionProjection
import mx.edu.orizaba.nahuatlcorpus.review.adapters.JdbcReviews
import mx.edu.orizaba.nahuatlcorpus.review.adapters.JdbcTransactions
import mx.edu.orizaba.nahuatlcorpus.review.adapters.JdbcVerdictOutbox
import mx.edu.orizaba.nahuatlcorpus.review.adapters.KafkaVerdictPublisher
import mx.edu.orizaba.nahuatlcorpus.review.application.Reviews
import mx.edu.orizaba.nahuatlcorpus.review.application.VerdictRelay
import mx.edu.orizaba.nahuatlcorpus.review.config.KafkaVerdictConfiguration
import mx.edu.orizaba.nahuatlcorpus.review.config.VerdictRelaySchedule
import mx.edu.orizaba.nahuatlcorpus.review.domain.Contribution
import mx.edu.orizaba.nahuatlcorpus.review.domain.CorrectionCheck
import mx.edu.orizaba.nahuatlcorpus.review.domain.ReasonCategory
import mx.edu.orizaba.nahuatlcorpus.review.domain.Specialist
import mx.edu.orizaba.nahuatlcorpus.review.domain.Take
import mx.edu.orizaba.nahuatlcorpus.review.domain.Verdict
import mx.edu.orizaba.nahuatlcorpus.review.ports.VerdictRelayStore
import mx.edu.orizaba.nahuatlcorpus.shared.domain.ContributionKind
import mx.edu.orizaba.nahuatlcorpus.shared.domain.TakeStyle
import mx.edu.orizaba.nahuatlcorpus.shared.domain.TranslationState
import mx.edu.orizaba.nahuatlcorpus.shared.jsonapi.getOrNull
import org.apache.kafka.clients.admin.Admin
import org.apache.kafka.clients.admin.NewTopic
import org.apache.kafka.clients.consumer.ConsumerRecord
import org.apache.kafka.clients.consumer.KafkaConsumer
import org.apache.kafka.clients.producer.KafkaProducer
import org.apache.kafka.common.serialization.StringDeserializer
import org.apache.kafka.common.serialization.StringSerializer
import org.flywaydb.core.Flyway
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.transaction.support.TransactionTemplate
import org.testcontainers.kafka.KafkaContainer
import org.testcontainers.postgresql.PostgreSQLContainer

class VerdictRelayIT {
    @Test
    fun publishesReviewEventsInOrderWithStableIdsAcrossRollback() {
        PostgreSQLContainer("postgres:17-alpine").use { postgres ->
            KafkaContainer("apache/kafka:4.0.0").use { kafka ->
                postgres.start()
                kafka.start()
                verifyRelay(postgres, kafka)
            }
        }
    }

    private fun verifyRelay(postgres: PostgreSQLContainer, kafka: KafkaContainer) {
        val source = DriverManagerDataSource(postgres.jdbcUrl, postgres.username, postgres.password)
        Flyway.configure().dataSource(source).schemas("review_service").defaultSchema("review_service").load().migrate()
        val db = JdbcClient.create(source)
        val tx = JdbcTransactions(TransactionTemplate(DataSourceTransactionManager(source)))
        val store = JdbcVerdictOutbox(db)
        val id = UUID.randomUUID()
        val owner = UUID.randomUUID()
        val specialist = Specialist(UUID.randomUUID(), null)
        val at = Instant.parse("2026-12-10T05:59:59Z")
        val projection = JdbcContributionProjection(db)
        tx.run {
            projection.announce(Contribution(id, 7, owner, null, ContributionKind.WORD, "Atl", null,
                TranslationState.PENDING, null, null, "naturaleza", "zongolica-ver", null, null, at), at)
            TakeStyle.entries.forEachIndexed { i, style ->
                projection.storeTake(id, Take(i + 1, style, 500, -3.0, false, at))
            }
            projection.submit(id, at)
        }
        val reviews = Reviews(JdbcReviews(db), tx, Clock.fixed(at, ZoneOffset.UTC), ZoneOffset.UTC, store)
        assertNotNull(reviews.verdict(id, 1, specialist, 0, Verdict.INCORRECT, ReasonCategory.OTHER, "Nota").getOrNull())
        assertNotNull(reviews.correct(id, 1, specialist, 1, listOf(CorrectionCheck.AUDIO_QUALITY), null).getOrNull())
        assertNotNull(reviews.verdict(id, 2, specialist, 2, Verdict.CORRECT, null, null).getOrNull())
        assertNotNull(reviews.verdict(id, 3, specialist, 3, Verdict.CORRECT, null, null).getOrNull())

        val bootstrap = mapOf("bootstrap.servers" to kafka.bootstrapServers)
        Admin.create(bootstrap).use { it.createTopics(listOf(NewTopic(topic, 3, 1.toShort()))).all().get() }
        val config = bootstrap + mapOf("group.id" to "verdict-test", "auto.offset.reset" to "earliest")
        val history = store.unpublished(20)
        assertEquals(listOf("TakeVerdictGiven", "CorrectionRequested", "TakeVerdictGiven", "TakeVerdictGiven", "ReviewClosed"),
            history.map { it.event.type })
        tx.run { store.append(history.last().event) }
        assertEquals(history, store.unpublished(20))
        ApplicationContextRunner().withUserConfiguration(KafkaVerdictConfiguration::class.java)
            .withPropertyValues("review.kafka.publish-enabled=false").run { context ->
                assertNull(context.startupFailure)
                assertTrue(context.getBeansOfType(VerdictRelaySchedule::class.java).isEmpty())
            }
        KafkaConsumer(config, StringDeserializer(), StringDeserializer()).use { consumer ->
            consumer.subscribe(listOf(topic))
            assertTrue(consumer.poll(Duration.ofSeconds(2)).isEmpty())
            val failing = object : VerdictRelayStore by store {
                override fun markPublished(sequences: List<Long>) {
                    store.markPublished(sequences)
                    error("Simulate a crash after broker acknowledgment")
                }
            }
            KafkaProducer(bootstrap + mapOf("enable.idempotence" to true, "acks" to "all"),
                StringSerializer(), StringSerializer()).use { producer ->
                val publisher = KafkaVerdictPublisher(producer, topic)
                VerdictRelay(failing, publisher, tx, 20).publishBatch()
                assertEquals(history, store.unpublished(20))
                VerdictRelay(store, publisher, tx, 20).publishBatch()
                assertTrue(store.unpublished(20).isEmpty())
            }
            val replayed = history + history
            val records = mutableListOf<ConsumerRecord<String, String>>()
            val deadline = Instant.now().plusSeconds(20)
            while (records.size < replayed.size && Instant.now().isBefore(deadline)) {
                records.addAll(consumer.poll(Duration.ofMillis(500)))
            }
            assertEquals(replayed.size, records.size)
            assertEquals(1, records.map { it.partition() }.distinct().size)
            records.zip(replayed).forEach { (record, expected) ->
                assertEquals(id.toString(), record.key())
                val envelope = Json.decodeFromString<JsonObject>(record.value())
                assertEquals(setOf("eventId", "type", "version", "occurredAt", "data"), envelope.keys)
                assertEquals("1", envelope.getValue("version").jsonPrimitive.content)
                assertEquals(at.toString(), envelope.getValue("occurredAt").jsonPrimitive.content)
                assertEquals(expected.event.data, envelope["data"])
                for ((header, value) in mapOf("eventId" to expected.eventId.toString(), "type" to expected.event.type)) {
                    assertEquals(value, envelope.getValue(header).jsonPrimitive.content)
                    assertEquals(value, record.headers().lastHeader(header).value().decodeToString())
                }
            }
        }
    }

    private companion object { const val topic = "review.verdicts" }
}
