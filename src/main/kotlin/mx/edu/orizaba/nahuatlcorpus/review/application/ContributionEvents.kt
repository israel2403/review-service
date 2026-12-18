package mx.edu.orizaba.nahuatlcorpus.review.application

import java.time.Instant
import java.util.UUID
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import mx.edu.orizaba.nahuatlcorpus.review.domain.Contribution
import mx.edu.orizaba.nahuatlcorpus.review.domain.Take
import mx.edu.orizaba.nahuatlcorpus.review.ports.ContributionProjection
import mx.edu.orizaba.nahuatlcorpus.shared.domain.ContributionKind
import mx.edu.orizaba.nahuatlcorpus.shared.domain.TakeStyle
import mx.edu.orizaba.nahuatlcorpus.shared.domain.TranslationState

@Serializable
data class ContributionEvent(
    val eventId: String,
    val type: String,
    val version: Int,
    val occurredAt: String,
    val data: JsonObject,
)

class ContributionEvents(private val projection: ContributionProjection) {
    // The caller owns the transaction for both deduplication and projection updates.
    fun apply(event: ContributionEvent) {
        if (!projection.markProcessed(UUID.fromString(event.eventId))) return
        when (event.type) {
            "ContributionAnnounced" -> {
                require(event.version == 1)
                val value = json.decodeFromJsonElement(Announced.serializer(), event.data)
                projection.announce(value.contribution(), Instant.parse(event.occurredAt))
            }
            "TakeStored" -> {
                require(event.version == 1)
                val value = json.decodeFromJsonElement(Stored.serializer(), event.data)
                projection.storeTake(UUID.fromString(value.contributionId), value.take())
            }
            "ContributionSubmitted" -> {
                require(event.version == 1)
                val value = json.decodeFromJsonElement(Submitted.serializer(), event.data)
                projection.submit(UUID.fromString(value.contributionId), Instant.parse(value.submittedAt))
            }
            "ContributionDeleted" -> {
                require(event.version == 1)
                val value = json.decodeFromJsonElement(Deleted.serializer(), event.data)
                projection.delete(UUID.fromString(value.contributionId))
            }
        }
    }

    private companion object { val json = Json { ignoreUnknownKeys = true } }
}

@Serializable
private data class Announced(
    val id: String, val publicCode: Long, val contributorId: String, val contributorName: String?,
    val kind: ContributionKind, val nahuatlText: String, val spanishText: String?,
    val translationState: TranslationState, val knownWord: String?, val knownWordMeaning: String?,
    val categoryCode: String, val variantCode: String, val notes: String?, val recordedAt: String?, val createdAt: String,
) {
    fun contribution() = Contribution(
        UUID.fromString(id), publicCode, UUID.fromString(contributorId), contributorName, kind, nahuatlText, spanishText,
        translationState, knownWord, knownWordMeaning, categoryCode, variantCode, notes, recordedAt?.let(Instant::parse),
        Instant.parse(createdAt),
    )
}

@Serializable
private data class Stored(
    val contributionId: String, val number: Int, val style: TakeStyle, val durationMs: Long,
    val peakDbfs: Double, val clipped: Boolean, val uploadedAt: String,
) {
    fun take() = Take(number, style, durationMs, peakDbfs, clipped, Instant.parse(uploadedAt))
}

@Serializable
private data class Submitted(val contributionId: String, val submittedAt: String)

@Serializable
private data class Deleted(val contributionId: String)
