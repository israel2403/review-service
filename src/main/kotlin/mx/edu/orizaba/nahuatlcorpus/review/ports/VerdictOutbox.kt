package mx.edu.orizaba.nahuatlcorpus.review.ports

import java.time.Instant
import java.util.UUID
import kotlinx.serialization.json.JsonObject

data class VerdictEvent(val type: String, val contributionId: UUID, val occurredAt: Instant, val data: JsonObject)

fun interface VerdictOutbox {
    fun append(event: VerdictEvent)
}

data class PendingVerdictEvent(val seq: Long, val eventId: UUID, val event: VerdictEvent)

interface VerdictRelayStore {
    fun tryAcquireRelay(): Boolean
    fun unpublished(limit: Int): List<PendingVerdictEvent>
    fun markPublished(sequences: List<Long>)
}

fun interface VerdictPublisher {
    fun publish(event: PendingVerdictEvent)
}
