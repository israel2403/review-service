package mx.edu.orizaba.nahuatlcorpus.review.application

import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.UUID
import kotlin.test.*
import kotlinx.serialization.json.*
import mx.edu.orizaba.nahuatlcorpus.review.api.ApiErrors
import mx.edu.orizaba.nahuatlcorpus.review.domain.*
import mx.edu.orizaba.nahuatlcorpus.review.ports.ReviewRepository
import mx.edu.orizaba.nahuatlcorpus.review.ports.Transactions
import mx.edu.orizaba.nahuatlcorpus.review.ports.VerdictEvent
import mx.edu.orizaba.nahuatlcorpus.review.ports.VerdictOutbox
import mx.edu.orizaba.nahuatlcorpus.shared.domain.ContributionKind
import mx.edu.orizaba.nahuatlcorpus.shared.domain.TakeStyle
import mx.edu.orizaba.nahuatlcorpus.shared.domain.TranslationState
import mx.edu.orizaba.nahuatlcorpus.shared.jsonapi.ErrorCode
import mx.edu.orizaba.nahuatlcorpus.shared.jsonapi.Outcome
import mx.edu.orizaba.nahuatlcorpus.shared.jsonapi.getOrNull

class ReviewsTest {
    private val clock = Clock.fixed(Instant.parse("2026-12-10T05:59:59Z"), ZoneOffset.UTC)
    private val zone = ZoneId.of("America/Mexico_City")
    private val id = UUID.randomUUID()
    private val owner = UUID.randomUUID()
    private val reviewer = Specialist(UUID.randomUUID(), "Inés")
    private val repo = MemoryReviews(ReviewItem(
        Contribution(id, 7, owner, "Ana", ContributionKind.WORD, "Atl", null, TranslationState.PENDING,
            null, null, "naturaleza", "zongolica-ver", null, null, Instant.EPOCH, SentState.NOT_SENT),
        Summary(ReviewResult.NOT_SENT, 0, 0),
        TakeStyle.entries.mapIndexed { index, style -> ReviewedTake(Take(index + 1, style, 500, -3.0, false, Instant.EPOCH)) },
    ))
    private val reviews = Reviews(repo, repo, clock, zone, repo)

    @Test
    fun enforcesFinalVerdictsOptimisticLockingAndSingleCorrection() {
        fun correct(number: Int, version: Int, asUser: Specialist = reviewer) =
            reviews.verdict(id, number, asUser, version, Verdict.CORRECT, null, null)
        fun correction(number: Int, version: Int) =
            reviews.correct(id, number, reviewer, version, listOf(CorrectionCheck.AUDIO_QUALITY), null)

        assertEquals(ErrorCode.RESOURCE_NOT_FOUND, correct(4, 0).problem().code)
        assertEquals(ErrorCode.SELF_REVIEW_FORBIDDEN, correct(1, 0, Specialist(owner, null)).problem().code)
        assertEquals(ErrorCode.CONTRIBUTION_NOT_SENT, correct(1, 0).problem().code)
        assertEquals(ErrorCode.CONTRIBUTION_NOT_SENT, correction(1, 0).problem().code)
        repo.item = repo.item.copy(contribution = repo.item.contribution.copy(sentState = SentState.SENT))
        assertEquals("/meta/version", correct(1, 1).problem().source?.pointer)
        assertEquals(ErrorCode.CORRECTION_NEEDS_INCORRECT_TAKE, correction(1, 0).problem().code)
        assertTrue(repo.events.isEmpty())
        assertEquals(ReviewResult.IN_REVIEW, correct(1, 0).getOrNull()?.summary?.result)
        assertEquals(ErrorCode.TAKE_ALREADY_REVIEWED, correct(1, 1).problem().code)
        val incorrect = reviews.verdict(id, 2, reviewer, 1, Verdict.INCORRECT, ReasonCategory.OTHER, "Motivo")
        assertEquals(ReviewResult.IN_REVIEW, incorrect.getOrNull()?.summary?.result)
        assertEquals(ReviewResult.CORRECTION_REQUESTED, correction(2, 2).getOrNull()?.summary?.result)
        assertNull(repo.item.summary.completedAt)
        assertEquals(ErrorCode.CORRECTION_NEEDS_INCORRECT_TAKE, correction(2, 3).problem().code)
        val completed = assertNotNull(correct(3, 3).getOrNull())
        assertEquals(4, completed.contribution.version)
        assertEquals(3, completed.summary.reviewedTakes)
        assertEquals(2, completed.summary.correctTakes)
        assertEquals(clock.instant(), completed.summary.completedAt)
        assertEquals(reviewer.id, completed.summary.completedBy)
        assertEquals(ReviewResult.CORRECTION_REQUESTED, completed.summary.result)
        assertEquals(listOf("TakeVerdictGiven", "TakeVerdictGiven", "CorrectionRequested", "TakeVerdictGiven", "ReviewClosed"),
            repo.events.map { it.type })
        assertTrue(repo.events.all { it.contributionId == id && it.occurredAt == clock.instant() })
        val incorrectEvent = repo.events[1].data
        assertEquals(JsonPrimitive("INCORRECT"), incorrectEvent["verdict"])
        assertEquals(JsonPrimitive("OTHER"), incorrectEvent["reasonCode"])
        assertEquals(JsonPrimitive("Motivo"), incorrectEvent["note"])
        assertFalse("note" in repo.events.first().data)
        val correctionEvent = repo.events[2].data
        assertEquals(JsonPrimitive(2), correctionEvent["takeNumber"])
        assertEquals(JsonArray(listOf(JsonPrimitive("AUDIO_QUALITY"))), correctionEvent["reason"]?.jsonObject?.get("checks"))
        val closed = repo.events.last().data
        assertEquals(JsonPrimitive(owner.toString()), closed["contributorId"])
        assertEquals(JsonPrimitive("CORRECTION_REQUESTED"), closed["result"])
        assertEquals(JsonPrimitive(2), closed["correctTakes"])
        assertEquals(JsonPrimitive(1), closed["incorrectTakes"])
    }

    @Test
    fun closesAgainOnlyWhenACorrectionChangesTheFinalResult() {
        repo.item = repo.item.copy(contribution = repo.item.contribution.copy(sentState = SentState.SENT))
        for (number in 1..3) {
            assertNotNull(reviews.verdict(id, number, reviewer, number - 1, Verdict.INCORRECT,
                ReasonCategory.OTHER, null).getOrNull())
        }
        for (number in 1..2) {
            assertNotNull(reviews.correct(id, number, reviewer, number + 2,
                listOf(CorrectionCheck.TRANSLATION), null).getOrNull())
        }
        assertEquals(listOf("INCORRECT", "CORRECTION_REQUESTED"),
            repo.events.filter { it.type == "ReviewClosed" }.map { it.data.getValue("result").jsonPrimitive.content })
        assertEquals(2, repo.events.count { it.type == "CorrectionRequested" })
    }

    @Test
    fun calculatesGoalUsingTheConfiguredLocalDay() {
        val stats = reviews.stats(reviewer.id)
        assertEquals("2026-12-09", stats.date)
        assertEquals(Instant.parse("2026-12-09T06:00:00Z") to Instant.parse("2026-12-10T06:00:00Z"), repo.bounds)
        assertEquals(GoalProgress(0, 5), stats.words)
        val next = Reviews(repo, repo, Clock.offset(clock, java.time.Duration.ofSeconds(1)), zone, repo).stats(reviewer.id)
        assertEquals("2026-12-10", next.date)
        assertEquals(Instant.parse("2026-12-10T06:00:00Z") to Instant.parse("2026-12-11T06:00:00Z"), repo.bounds)
    }

    @Test
    fun assignmentFlagScopesReadsAndRejectsWritesBeforeAnySideEffect() {
        repo.item = repo.item.copy(contribution = repo.item.contribution.copy(sentState = SentState.SENT))
        val original = repo.item
        val enforced = Reviews(repo, repo, clock, zone, repo, assignmentsEnforced = true)
        val someoneElse = UUID.randomUUID()
        val filter = ItemFilter()
        repo.assigned = someoneElse
        assertEquals(listOf(original), reviews.list(filter, reviewer.id))
        assertEquals(1L, reviews.page(filter, PageRequest(1, 1), reviewer.id).total)
        assertTrue(enforced.list(filter, reviewer.id).isEmpty())
        assertEquals(0L, enforced.page(filter, PageRequest(1, 1), reviewer.id).total)
        val denied = enforced.detail(id, reviewer.id).problem()
        assertEquals("FORBIDDEN", denied.publicCode)
        val error = Json.parseToJsonElement(ApiErrors.body(listOf(denied))).jsonObject
            .getValue("errors").jsonArray.single().jsonObject
        assertEquals("403", error.getValue("status").jsonPrimitive.content)
        assertEquals("FORBIDDEN", error.getValue("code").jsonPrimitive.content)
        assertEquals("FORBIDDEN", enforced.verdict(id, 1, reviewer, 0, Verdict.CORRECT, null, null).problem().publicCode)
        assertEquals("FORBIDDEN", enforced.correct(id, 1, reviewer, 0,
            listOf(CorrectionCheck.AUDIO_QUALITY), null).problem().publicCode)
        assertEquals(original, repo.item)
        assertTrue(repo.events.isEmpty())
        repo.assigned = null
        assertTrue(enforced.list(filter, reviewer.id).isEmpty())
        repo.assigned = reviewer.id
        assertEquals(original, enforced.detail(id, reviewer.id).getOrNull())
        assertEquals(1L, enforced.page(filter, PageRequest(1, 1), reviewer.id).total)
        assertNotNull(enforced.verdict(id, 1, reviewer, 0, Verdict.CORRECT, null, null).getOrNull())
        assertEquals(1, repo.events.size)
    }

    private fun ReviewOutcome<*>.problem() = assertIs<Outcome.Failure<List<Problem>>>(this).error.single()

    private class MemoryReviews(var item: ReviewItem) : ReviewRepository, Transactions, VerdictOutbox {
        val events = mutableListOf<VerdictEvent>()

        override fun append(event: VerdictEvent) {
            assertTrue(inTransaction)
            events.add(event)
        }

        private var inTransaction = false
        var bounds: Pair<Instant, Instant>? = null
        override fun <T : Any> run(block: () -> T): T {
            inTransaction = true
            return try { block() } finally { inTransaction = false }
        }

        override fun find(id: UUID, lock: Boolean): ReviewItem? {
            if (lock) assertTrue(inTransaction)
            return item.takeIf { it.contribution.id == id }
        }

        var assigned: UUID? = null
        override fun assignedTo(contributor: UUID, specialist: UUID, lock: Boolean): Boolean {
            if (lock) assertTrue(inTransaction)
            return item.contribution.contributorId == contributor && assigned == specialist
        }

        override fun recordVerdict(id: UUID, number: Int, decision: Decision) {
            assertTrue(inTransaction)
            item = item.copy(takes = item.takes.map { if (it.take.number == number) it.copy(decision = decision) else it })
        }

        override fun recordCorrection(id: UUID, number: Int, correction: Correction) {
            assertTrue(inTransaction)
            item = item.copy(takes = item.takes.map { if (it.take.number == number) it.copy(correction = correction) else it })
        }

        override fun updateSummary(id: UUID, summary: Summary) {
            assertTrue(inTransaction)
            item = item.copy(summary = summary, contribution = item.contribution.copy(version = item.contribution.version + 1))
        }

        override fun recent() = emptyList<RecentVerdict>()
        override fun counts() = emptyMap<ReviewResult, Long>()
        override fun list(filter: ItemFilter, assignedSpecialist: UUID?) =
            listOf(item).filter { assignedSpecialist == null || assignedSpecialist == assigned }
        override fun page(filter: ItemFilter, page: PageRequest, assignedSpecialist: UUID?) =
            list(filter, assignedSpecialist).let { ItemPage(it, it.size.toLong(), page) }
        override fun contributors(query: String?, assignedSpecialist: UUID?) = emptyList<Contributor>()
        override fun goalProgress(specialist: UUID, from: Instant, to: Instant): Map<ContributionKind, GoalProgress> {
            bounds = from to to
            return mapOf(ContributionKind.WORD to GoalProgress(0, 5), ContributionKind.PHRASE to GoalProgress(0, 3))
        }
    }
}
