package mx.edu.orizaba.nahuatlcorpus.review.domain

import java.time.Instant
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import mx.edu.orizaba.nahuatlcorpus.shared.domain.TakeStyle

class ReviewRulesTest {
    @Test
    fun calculatesEveryResultAndPreservesTheCompletion() {
        val specialist = Specialist(UUID.randomUUID(), null)
        val instant = Instant.EPOCH
        val correct = Decision(Verdict.CORRECT, null, null, specialist, instant)
        val incorrect = Decision(Verdict.INCORRECT, ReasonCategory.OTHER, null, specialist, instant)
        val correction = Correction(listOf(CorrectionCheck.AUDIO_QUALITY), null, specialist, instant)
        fun take(number: Int, verdict: Decision? = null, request: Correction? = null) = ReviewedTake(
            Take(number, TakeStyle.entries[number - 1], 400, -10.0, false, instant), verdict, request,
        )
        data class Example(val state: SentState, val takes: List<ReviewedTake>, val result: ReviewResult)
        val cases = listOf(
            Example(SentState.NOT_SENT, listOf(take(1, incorrect, correction)), ReviewResult.NOT_SENT),
            Example(SentState.SENT, emptyList(), ReviewResult.PENDING),
            Example(SentState.SENT, listOf(take(1, correct)), ReviewResult.IN_REVIEW),
            Example(SentState.SENT, listOf(take(1, correct), take(2, correct), take(3, correct)), ReviewResult.COMPLETE),
            Example(SentState.SENT, listOf(take(1, correct), take(2, incorrect), take(3, incorrect)), ReviewResult.PARTIAL),
            Example(SentState.SENT, listOf(take(1, incorrect), take(2, incorrect), take(3, incorrect)), ReviewResult.INCORRECT),
            Example(SentState.SENT, listOf(take(1, incorrect, correction)), ReviewResult.CORRECTION_REQUESTED),
        )
        for ((state, takes, expected) in cases) {
            val result = Summary.calculate(state, takes)
            assertEquals(expected, result.result)
            assertEquals(takes.count { it.decision != null }, result.reviewedTakes)
            assertEquals(takes.count { it.decision?.verdict == Verdict.CORRECT }, result.correctTakes)
        }
        val done = Summary(ReviewResult.PARTIAL, 3, 1, instant, specialist.id)
        val amended = Summary.calculate(SentState.SENT, listOf(take(1, incorrect, correction)), done)
        assertEquals(instant, amended.completedAt)
        assertEquals(specialist.id, amended.completedBy)
    }
}
