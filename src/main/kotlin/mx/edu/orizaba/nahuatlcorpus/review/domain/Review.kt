package mx.edu.orizaba.nahuatlcorpus.review.domain

import java.time.Instant
import java.util.UUID
import kotlinx.serialization.json.JsonObject
import mx.edu.orizaba.nahuatlcorpus.shared.domain.ContributionKind
import mx.edu.orizaba.nahuatlcorpus.shared.domain.REQUIRED_TAKES
import mx.edu.orizaba.nahuatlcorpus.shared.domain.TakeStyle
import mx.edu.orizaba.nahuatlcorpus.shared.domain.TranslationState
import mx.edu.orizaba.nahuatlcorpus.shared.jsonapi.ErrorCode
import mx.edu.orizaba.nahuatlcorpus.shared.jsonapi.ErrorSource
import mx.edu.orizaba.nahuatlcorpus.shared.jsonapi.Outcome

enum class SentState { NOT_SENT, SENT, DELETED }
enum class ReviewResult { NOT_SENT, PENDING, IN_REVIEW, COMPLETE, PARTIAL, INCORRECT, CORRECTION_REQUESTED }
enum class Verdict { CORRECT, INCORRECT }
enum class ReasonCategory { AUDIO_NOT_VERIFIABLE, LINGUISTIC_INCONSISTENCY, DUPLICATE, OTHER }
enum class CorrectionCheck { TRANSCRIPTION, TRANSLATION, AUDIO_QUALITY, MORPHOLOGY }

data class Specialist(val id: UUID, val name: String?)

data class Contribution(
    val id: UUID,
    val publicCode: Long,
    val contributorId: UUID,
    val contributorName: String?,
    val kind: ContributionKind,
    val nahuatlText: String,
    val spanishText: String?,
    val translationState: TranslationState,
    val knownWord: String?,
    val knownWordMeaning: String?,
    val categoryCode: String,
    val variantCode: String,
    val notes: String?,
    val recordedAt: Instant?,
    val createdAt: Instant,
    val sentState: SentState = SentState.NOT_SENT,
    val submittedAt: Instant? = null,
    val version: Int = 0,
)

data class Take(
    val number: Int,
    val style: TakeStyle,
    val durationMs: Long,
    val peakDbfs: Double,
    val clipped: Boolean,
    val uploadedAt: Instant,
)

data class Decision(
    val verdict: Verdict,
    val reasonCategory: ReasonCategory?,
    val reason: String?,
    val specialist: Specialist,
    val decidedAt: Instant,
)

data class Correction(
    val checks: List<CorrectionCheck>,
    val observations: String?,
    val specialist: Specialist,
    val requestedAt: Instant,
)

data class ReviewedTake(val take: Take, val decision: Decision? = null, val correction: Correction? = null)

data class Summary(
    val result: ReviewResult,
    val reviewedTakes: Int,
    val correctTakes: Int,
    val completedAt: Instant? = null,
    val completedBy: UUID? = null,
) {
    companion object {
        fun calculate(state: SentState, takes: List<ReviewedTake>, previous: Summary? = null): Summary {
            val decisions = takes.mapNotNull { it.decision }
            val correct = decisions.count { it.verdict == Verdict.CORRECT }
            val result = when {
                state == SentState.NOT_SENT -> ReviewResult.NOT_SENT
                takes.any { it.correction != null } -> ReviewResult.CORRECTION_REQUESTED
                correct == REQUIRED_TAKES -> ReviewResult.COMPLETE
                decisions.isEmpty() -> ReviewResult.PENDING
                decisions.size < REQUIRED_TAKES -> ReviewResult.IN_REVIEW
                correct > 0 -> ReviewResult.PARTIAL
                else -> ReviewResult.INCORRECT
            }
            return Summary(result, decisions.size, correct, previous?.completedAt, previous?.completedBy)
        }
    }
}

data class ReviewItem(val contribution: Contribution, val summary: Summary, val takes: List<ReviewedTake>)

data class Contributor(
    val id: UUID,
    val name: String?,
    val variantCodes: List<String>,
    val counts: Map<ReviewResult, Long>,
    val lastActivityAt: Instant,
)

data class RecentVerdict(
    val contributionId: UUID,
    val publicCode: Long,
    val nahuatlText: String,
    val spanishText: String?,
    val variantCode: String,
    val number: Int,
    val verdict: Verdict,
    val result: ReviewResult,
    val decidedAt: Instant,
    val specialistName: String?,
)

data class GoalProgress(val done: Long, val target: Int)
data class Stats(
    val date: String,
    val words: GoalProgress,
    val phrases: GoalProgress,
    val counts: Map<ReviewResult, Long>,
    val recent: List<RecentVerdict>,
)

enum class ItemSort { CREATED, SUBMITTED, SUBMITTED_DESC, COMPLETED_DESC }

data class ItemFilter(
    val contributor: UUID? = null,
    val category: String? = null,
    val kind: ContributionKind? = null,
    val results: Set<ReviewResult> = emptySet(),
    val query: String? = null,
    val sort: ItemSort = ItemSort.CREATED,
)

/** One page of a list: [number] starts at 1. */
data class PageRequest(val number: Int, val size: Int) {
    val offset: Long get() = (number - 1).toLong() * size
}

data class ItemPage(val items: List<ReviewItem>, val total: Long, val request: PageRequest) {
    val totalPages: Long get() = (total + request.size - 1) / request.size
}

data class Problem(
    val code: ErrorCode,
    val source: ErrorSource? = null,
    val meta: JsonObject? = null,
    // Shared 0.4.0 has no FORBIDDEN code. Keep its HTTP status and use the assignment-specific wire code.
    val assignmentDenied: Boolean = false,
) {
    val publicCode: String get() = if (assignmentDenied) "FORBIDDEN" else code.name
    val publicTitle: String get() = if (assignmentDenied) "Forbidden" else code.title
}
typealias ReviewOutcome<T> = Outcome<T, List<Problem>>

fun failure(code: ErrorCode, pointer: String? = null): Outcome.Failure<List<Problem>> =
    Outcome.Failure(listOf(Problem(code, pointer?.let { ErrorSource(pointer = it) })))


fun assignmentForbidden(): Outcome.Failure<List<Problem>> =
    Outcome.Failure(listOf(Problem(ErrorCode.INSUFFICIENT_ROLE, assignmentDenied = true)))
