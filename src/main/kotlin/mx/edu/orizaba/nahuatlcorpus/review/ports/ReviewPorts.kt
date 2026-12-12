package mx.edu.orizaba.nahuatlcorpus.review.ports

import java.time.Instant
import java.util.UUID
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import mx.edu.orizaba.nahuatlcorpus.review.domain.*
import mx.edu.orizaba.nahuatlcorpus.shared.domain.ContributionKind

interface Transactions {
    fun <T : Any> run(block: () -> T): T
    fun <T : Any> read(block: () -> T): T = run(block)
}

interface ReviewRepository {
    fun contributors(query: String?): List<Contributor>
    fun list(filter: ItemFilter): List<ReviewItem>
    fun page(filter: ItemFilter, page: PageRequest): ItemPage
    fun find(id: UUID, lock: Boolean = false): ReviewItem?
    fun recordVerdict(id: UUID, number: Int, decision: Decision)
    fun recordCorrection(id: UUID, number: Int, correction: Correction)
    fun updateSummary(id: UUID, summary: Summary)
    fun counts(): Map<ReviewResult, Long>
    fun goalProgress(specialist: UUID, from: Instant, to: Instant): Map<ContributionKind, GoalProgress>
    fun recent(): List<RecentVerdict>
}

fun interface FeedClient {
    fun read(after: Long, limit: Int): FeedPage
}

@Serializable
data class FeedPage(val events: List<FeedEvent>, val lastSeq: Long)

@Serializable
data class FeedEvent(
    val seq: Long,
    val eventId: String,
    val type: String,
    val version: Int,
    val occurredAt: String,
    val data: JsonObject,
)

interface FeedProjection {
    fun cursor(lock: Boolean = false): Long
    fun advance(seq: Long)
    fun markProcessed(event: UUID): Boolean
    fun announce(contribution: Contribution, occurredAt: Instant)
    fun storeTake(id: UUID, take: Take)
    fun submit(id: UUID, at: Instant)
    fun delete(id: UUID)
}
