package mx.edu.orizaba.nahuatlcorpus.review.integration

import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import mx.edu.orizaba.nahuatlcorpus.review.adapters.JdbcContributionProjection
import mx.edu.orizaba.nahuatlcorpus.review.adapters.JdbcReviews
import mx.edu.orizaba.nahuatlcorpus.review.adapters.JdbcTransactions
import mx.edu.orizaba.nahuatlcorpus.review.adapters.JdbcVerdictOutbox
import mx.edu.orizaba.nahuatlcorpus.review.application.Reviews
import mx.edu.orizaba.nahuatlcorpus.review.domain.Contribution
import mx.edu.orizaba.nahuatlcorpus.review.domain.CorrectionCheck
import mx.edu.orizaba.nahuatlcorpus.review.domain.ReasonCategory
import mx.edu.orizaba.nahuatlcorpus.review.domain.Specialist
import mx.edu.orizaba.nahuatlcorpus.review.domain.Take
import mx.edu.orizaba.nahuatlcorpus.review.domain.Verdict
import mx.edu.orizaba.nahuatlcorpus.review.ports.VerdictEvent
import mx.edu.orizaba.nahuatlcorpus.shared.domain.ContributionKind
import mx.edu.orizaba.nahuatlcorpus.shared.domain.TakeStyle
import mx.edu.orizaba.nahuatlcorpus.shared.domain.TranslationState
import mx.edu.orizaba.nahuatlcorpus.shared.jsonapi.getOrNull
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.Test
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.transaction.support.TransactionTemplate
import org.testcontainers.postgresql.PostgreSQLContainer

class VerdictBackfillIT {
    @Test
    fun backfillsHistoricalEventsWithLivePayloadsAndPreservesExistingEvents() {
        PostgreSQLContainer("postgres:17-alpine").use { postgres ->
            postgres.start()
            val source = DriverManagerDataSource(postgres.jdbcUrl, postgres.username, postgres.password)
            val flyway = Flyway.configure().dataSource(source).schemas("review_service").defaultSchema("review_service")
            flyway.target("2").load().migrate()

            val db = JdbcClient.create(source)
            val transactions = JdbcTransactions(TransactionTemplate(DataSourceTransactionManager(source)))
            val projection = JdbcContributionProjection(db)
            val repository = JdbcReviews(db)
            val outbox = JdbcVerdictOutbox(db)
            val expected = mutableListOf<VerdictEvent>()
            val specialist = Specialist(UUID.randomUUID(), "Fixture specialist")
            val at = Instant.parse("2026-12-10T05:59:59Z")
            val milliseconds = at.plusMillis(120)
            val microseconds = milliseconds.plusNanos(345_000)

            fun contribution(code: Long): UUID {
                val id = UUID.randomUUID()
                transactions.run {
                    projection.announce(Contribution(id, code, UUID.randomUUID(), "Fixture owner",
                        ContributionKind.WORD, "Atl", null, TranslationState.PENDING, null, null,
                        "naturaleza", "zongolica-ver", null, null, at), at)
                    TakeStyle.entries.forEachIndexed { i, style ->
                        projection.storeTake(id, Take(i + 1, style, 500, -3.0, false, at))
                    }
                    projection.submit(id, at)
                }
                return id
            }

            // Persist reviews using the real application, capturing the payloads
            // it builds without writing them to the outbox, as before V2.
            fun reviews(time: Instant) =
                Reviews(repository, transactions, Clock.fixed(time, ZoneOffset.UTC), ZoneOffset.UTC, outbox = { expected.add(it) })

            val closed = contribution(7)
            assertNotNull(reviews(at).verdict(closed, 1, specialist, 0,
                Verdict.INCORRECT, ReasonCategory.OTHER, "Nota de prueba").getOrNull())
            assertNotNull(reviews(milliseconds).correct(closed, 1, specialist, 1,
                listOf(CorrectionCheck.AUDIO_QUALITY), "Observación de prueba").getOrNull())
            assertNotNull(reviews(microseconds).verdict(closed, 2, specialist, 2, Verdict.CORRECT, null, null).getOrNull())
            assertNotNull(reviews(microseconds).verdict(closed, 3, specialist, 3, Verdict.CORRECT, null, null).getOrNull())

            val deleted = contribution(8)
            assertNotNull(reviews(at).verdict(deleted, 1, specialist, 0,
                Verdict.INCORRECT, ReasonCategory.OTHER, null).getOrNull())
            assertNotNull(reviews(milliseconds).correct(deleted, 1, specialist, 1,
                listOf(CorrectionCheck.AUDIO_QUALITY), null).getOrNull())
            transactions.run { projection.delete(deleted) }

            val complete = contribution(9)
            for (number in 1..3) {
                assertNotNull(reviews(microseconds.plusSeconds(1)).verdict(complete, number,
                    specialist, number - 1, Verdict.CORRECT, null, null).getOrNull())
            }

            // Simulate V2 having already written a published verdict and a queued closure.
            val publishedVerdict = expected.first()
            val queuedClosure = expected.single { it.type == "ReviewClosed" && it.contributionId == closed }
            transactions.run {
                outbox.append(publishedVerdict)
                outbox.markPublished(listOf(outbox.unpublished(10).single().seq))
                outbox.append(queuedClosure)
            }
            val existing = outbox.unpublished(10).single()

            val migration = flyway.target("3").load()
            assertEquals(1, migration.migrate().migrationsExecuted)
            val originalOrder = outbox.unpublished(20)
            assertEquals(existing, originalOrder.first())
            val missing = expected.filterNot {
                it == publishedVerdict || it == queuedClosure ||
                    (it.type == "CorrectionRequested" && it.contributionId == deleted)
            }
            assertEquals(missing.sortedBy(VerdictEvent::occurredAt), originalOrder.drop(1).map { it.event })
            assertEquals(0, migration.migrate().migrationsExecuted)
            assertEquals(originalOrder, outbox.unpublished(20))

            val live = contribution(10)
            val liveReviews = Reviews(repository, transactions, Clock.fixed(at.plusSeconds(2), ZoneOffset.UTC),
                ZoneOffset.UTC, outbox)
            assertNotNull(liveReviews.verdict(live, 1, specialist, 0, Verdict.CORRECT, null, null).getOrNull())
            assertTrue(outbox.unpublished(20).last().seq > originalOrder.last().seq)
        }
    }
}
