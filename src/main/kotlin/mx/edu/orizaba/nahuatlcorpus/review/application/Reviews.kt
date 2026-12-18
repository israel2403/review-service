package mx.edu.orizaba.nahuatlcorpus.review.application

import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import java.util.UUID
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import mx.edu.orizaba.nahuatlcorpus.review.domain.*
import mx.edu.orizaba.nahuatlcorpus.review.ports.ReviewRepository
import mx.edu.orizaba.nahuatlcorpus.review.ports.Transactions
import mx.edu.orizaba.nahuatlcorpus.review.ports.VerdictEvent
import mx.edu.orizaba.nahuatlcorpus.review.ports.VerdictOutbox
import mx.edu.orizaba.nahuatlcorpus.shared.domain.ContributionKind
import mx.edu.orizaba.nahuatlcorpus.shared.domain.REQUIRED_TAKES
import mx.edu.orizaba.nahuatlcorpus.shared.jsonapi.ErrorCode
import mx.edu.orizaba.nahuatlcorpus.shared.jsonapi.Outcome

class Reviews(
    private val repo: ReviewRepository,
    private val transactions: Transactions,
    private val clock: Clock,
    private val zone: ZoneId,
    private val outbox: VerdictOutbox,
    private val assignmentsEnforced: Boolean = false,
) {
    private fun scope(specialist: UUID): UUID? = specialist.takeIf { assignmentsEnforced }

    fun contributors(query: String?, specialist: UUID) = repo.contributors(query, scope(specialist))
    fun list(filter: ItemFilter, specialist: UUID) = transactions.read { repo.list(filter, scope(specialist)) }
    fun page(filter: ItemFilter, page: PageRequest, specialist: UUID) =
        transactions.read { repo.page(filter, page, scope(specialist)) }
    fun detail(id: UUID, specialist: UUID): ReviewOutcome<ReviewItem> = transactions.read {
        val item = repo.find(id) ?: return@read failure(ErrorCode.RESOURCE_NOT_FOUND)
        if (assignmentsEnforced && !repo.assignedTo(item.contribution.contributorId, specialist)) {
            return@read assignmentForbidden()
        }
        Outcome.Success(item)
    }

    fun verdict(
        id: UUID, number: Int, specialist: Specialist, version: Int,
        verdict: Verdict, category: ReasonCategory?, reason: String?,
    ): ReviewOutcome<ReviewItem> {
        val invalid = when {
            verdict == Verdict.INCORRECT && category == null -> failure(ErrorCode.REQUIRED_FIELD, "/data/attributes/reasonCategory")
            reason.lengthExceeded() -> failure(ErrorCode.INVALID_VALUE, "/data/attributes/reason")
            else -> null
        }
        return mutate(id, number, specialist, version, invalid) { contribution, take, now ->
            if (take.decision != null) return@mutate failure(ErrorCode.TAKE_ALREADY_REVIEWED)
            val incorrect = verdict == Verdict.INCORRECT
            val decision = Decision(verdict, category.takeIf { incorrect },
                reason?.trim()?.takeIf { incorrect && it.isNotEmpty() }, specialist, now)
            repo.recordVerdict(id, number, decision)
            append(contribution, "TakeVerdictGiven", now) {
                put("takeNumber", number)
                put("verdict", decision.verdict.name)
                decision.reasonCategory?.let { put("reasonCode", it.name) }
                decision.reason?.let { put("note", it) }
                put("specialistId", specialist.id.toString())
                put("decidedAt", now.toString())
            }
            Outcome.Success(take.copy(decision = decision))
        }
    }

    fun correct(
        id: UUID, number: Int, specialist: Specialist, version: Int, checks: List<CorrectionCheck>, observations: String?,
    ): ReviewOutcome<ReviewItem> {
        val notes = observations?.trim()?.takeIf { it.isNotEmpty() }
        val invalid = when {
            observations.lengthExceeded() -> failure(ErrorCode.INVALID_VALUE, "/data/attributes/observations")
            checks.isEmpty() && notes == null -> failure(ErrorCode.REQUIRED_FIELD, "/data/attributes")
            else -> null
        }
        return mutate(id, number, specialist, version, invalid) { contribution, take, now ->
            if (take.decision?.verdict != Verdict.INCORRECT || take.correction != null) {
                return@mutate failure(ErrorCode.CORRECTION_NEEDS_INCORRECT_TAKE)
            }
            val correction = Correction(checks.distinct(), notes, specialist, now)
            repo.recordCorrection(id, number, correction)
            append(contribution, "CorrectionRequested", now) {
                put("takeNumber", number)
                putJsonObject("reason") {
                    putJsonArray("checks") { correction.checks.forEach { add(it.name) } }
                    correction.observations?.let { put("observations", it) }
                }
                put("specialistId", specialist.id.toString())
                put("requestedAt", now.toString())
            }
            Outcome.Success(take.copy(correction = correction))
        }
    }

    private fun mutate(
        id: UUID, number: Int, specialist: Specialist, version: Int,
        invalid: Outcome.Failure<List<Problem>>?,
        change: (Contribution, ReviewedTake, Instant) -> ReviewOutcome<ReviewedTake>,
    ): ReviewOutcome<ReviewItem> {
        // Keep legacy validation precedence when enforcement is disabled.
        if (!assignmentsEnforced && invalid != null) return invalid
        return transactions.run {
            val item = repo.find(id, lock = true) ?: return@run failure(ErrorCode.RESOURCE_NOT_FOUND)
            if (assignmentsEnforced && !repo.assignedTo(item.contribution.contributorId, specialist.id, lock = true)) {
                return@run assignmentForbidden()
            }
            if (invalid != null) return@run invalid
            val take = item.takes.firstOrNull { it.take.number == number } ?: return@run failure(ErrorCode.RESOURCE_NOT_FOUND)
            if (item.contribution.contributorId == specialist.id) return@run failure(ErrorCode.SELF_REVIEW_FORBIDDEN)
            if (item.contribution.sentState == SentState.NOT_SENT) return@run failure(ErrorCode.CONTRIBUTION_NOT_SENT)
            if (item.contribution.version != version) return@run failure(ErrorCode.VERSION_CONFLICT, "/meta/version")

            val now = clock.instant().truncatedTo(ChronoUnit.MICROS)
            val updated = when (val result = change(item.contribution, take, now)) {
                is Outcome.Success -> result.value
                is Outcome.Failure -> return@run result
            }
            val takes = item.takes.map { if (it.take.number == number) updated else it }
            val summary = Summary.calculate(item.contribution.sentState, takes, item.summary).let {
                if (it.reviewedTakes == REQUIRED_TAKES && it.completedAt == null) {
                    it.copy(completedAt = now, completedBy = specialist.id)
                } else it
            }
            repo.updateSummary(id, summary)
            // A correction can appear in the API before all takes have verdicts.
            // Close once all are decided, and emit again only for a changed final result.
            if (summary.reviewedTakes == REQUIRED_TAKES &&
                (item.summary.completedAt == null || summary.result != item.summary.result)
            ) {
                append(item.contribution, "ReviewClosed", now) {
                    put("result", summary.result.name)
                    put("correctTakes", summary.correctTakes)
                    put("incorrectTakes", summary.reviewedTakes - summary.correctTakes)
                    put("closedAt", now.toString())
                }
            }
            Outcome.Success(ReviewItem(item.contribution.copy(version = version + 1), summary, takes))
        }
    }

    private fun append(contribution: Contribution, type: String, at: Instant, fields: JsonObjectBuilder.() -> Unit) {
        val data = buildJsonObject {
            put("contributionId", contribution.id.toString())
            put("contributorId", contribution.contributorId.toString())
            fields()
        }
        outbox.append(VerdictEvent(type, contribution.id, at, data))
    }

    fun stats(specialist: UUID): Stats = transactions.read {
        val date = LocalDate.now(clock.withZone(zone))
        val progress = repo.goalProgress(specialist, date.atStartOfDay(zone).toInstant(), date.plusDays(1).atStartOfDay(zone).toInstant())
        Stats(date.toString(), progress.getValue(ContributionKind.WORD), progress.getValue(ContributionKind.PHRASE),
            repo.counts(), repo.recent())
    }

    private fun String?.lengthExceeded(): Boolean = this != null && codePointCount(0, length) > 600
}
