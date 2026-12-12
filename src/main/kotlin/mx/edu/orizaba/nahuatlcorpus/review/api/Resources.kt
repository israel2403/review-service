package mx.edu.orizaba.nahuatlcorpus.review.api

import java.util.Locale
import kotlinx.serialization.json.*
import mx.edu.orizaba.nahuatlcorpus.review.domain.*
import mx.edu.orizaba.nahuatlcorpus.shared.domain.REQUIRED_TAKES
import mx.edu.orizaba.nahuatlcorpus.shared.domain.TakeNumber
import mx.edu.orizaba.nahuatlcorpus.shared.domain.TakeStyle
import mx.edu.orizaba.nahuatlcorpus.shared.jsonapi.JsonApiDocument
import mx.edu.orizaba.nahuatlcorpus.shared.jsonapi.JsonApiJson
import mx.edu.orizaba.nahuatlcorpus.shared.jsonapi.ResourceObject
import mx.edu.orizaba.nahuatlcorpus.shared.jsonapi.getOrNull

internal fun ReviewItem.resource(): ResourceObject<JsonObject> = contribution.run {
    ResourceObject("review-items", id.toString(), buildJsonObject {
        put("publicCode", publicCode.formatted())
        put("contributorId", contributorId.toString())
        put("contributorName", contributorName)
        put("kind", kind.name)
        put("nahuatlText", nahuatlText)
        put("spanishText", spanishText)
        put("translationState", translationState.name)
        put("knownWord", knownWord)
        put("knownWordMeaning", knownWordMeaning)
        put("categoryCode", categoryCode)
        put("variantCode", variantCode)
        put("notes", notes)
        put("recordedAt", recordedAt?.toString())
        put("createdAt", createdAt.toString())
        put("submittedAt", submittedAt?.toString())
        put("result", summary.result.name)
        put("reviewedTakes", summary.reviewedTakes)
        put("correctTakes", summary.correctTakes)
        put("completedAt", summary.completedAt?.toString())
        val byNumber = takes.associateBy { it.take.number }
        putJsonArray("takes") {
            for (number in 1..REQUIRED_TAKES) add(takeAttributes(number, byNumber[number]))
        }
    }, meta = buildJsonObject { put("version", version) },
        links = buildJsonObject { put("self", "/api/v1/review-items/$id") })
}

private fun takeAttributes(number: Int, reviewed: ReviewedTake?) = buildJsonObject {
    val take = reviewed?.take
    val decision = reviewed?.decision
    val correction = reviewed?.correction
    put("number", number)
    put("style", (take?.style ?: TakeStyle.forTake(requireNotNull(TakeNumber.of(number).getOrNull()))).name)
    put("durationMs", take?.durationMs)
    put("peakDbfs", take?.peakDbfs)
    put("clipped", take?.clipped)
    put("verdict", decision?.verdict?.name ?: "PENDING")
    put("reasonCategory", decision?.reasonCategory?.name)
    put("reason", decision?.reason)
    put("decidedAt", decision?.decidedAt?.toString())
    put("specialistName", decision?.specialist?.name)
    put("correction", correction?.let {
        buildJsonObject {
            putJsonArray("checks") { it.checks.forEach { check -> add(check.name) } }
            put("observations", it.observations)
            put("requestedAt", it.requestedAt.toString())
            put("specialistName", it.specialist.name)
        }
    } ?: JsonNull)
}

internal fun Contributor.resource() = ResourceObject("contributors", id.toString(), buildJsonObject {
    put("name", name)
    putJsonArray("variantCodes") { variantCodes.forEach { add(it) } }
    put("counts", counts.json(total = true))
    put("lastActivityAt", lastActivityAt.toString())
})

internal fun Stats.resource() = ResourceObject("review-stats", "me", buildJsonObject {
    putJsonObject("goal") {
        put("date", date)
        put("words", words.json())
        put("phrases", phrases.json())
        put("met", words.done >= words.target && phrases.done >= phrases.target)
    }
    put("counts", counts.json())
    putJsonArray("recent") {
        for (entry in recent) add(buildJsonObject {
            put("contributionId", entry.contributionId.toString())
            put("publicCode", entry.publicCode.formatted())
            put("nahuatlText", entry.nahuatlText)
            put("spanishText", entry.spanishText)
            put("variantCode", entry.variantCode)
            put("number", entry.number)
            put("verdict", entry.verdict.name)
            put("result", entry.result.name)
            put("decidedAt", entry.decidedAt.toString())
            put("specialistName", entry.specialistName)
        })
    }
})

private fun Map<ReviewResult, Long>.json(total: Boolean = false) = buildJsonObject {
    put("notSent", getOrDefault(ReviewResult.NOT_SENT, 0))
    put("pending", getOrDefault(ReviewResult.PENDING, 0))
    put("inReview", getOrDefault(ReviewResult.IN_REVIEW, 0))
    put("complete", getOrDefault(ReviewResult.COMPLETE, 0))
    put("partial", getOrDefault(ReviewResult.PARTIAL, 0))
    put("incorrect", getOrDefault(ReviewResult.INCORRECT, 0))
    put("correctionRequested", getOrDefault(ReviewResult.CORRECTION_REQUESTED, 0))
    if (total) put("total", values.sum())
}

private fun GoalProgress.json() = buildJsonObject {
    put("done", done)
    put("target", target)
}

internal fun ResourceObject<JsonObject>.document() = JsonApiDocument(data = JsonApiJson.encodeToJsonElement(this))
internal fun ItemPage.meta() = buildJsonObject {
    put("page", buildJsonObject {
        put("number", request.number)
        put("size", request.size)
        put("total", total)
        put("totalPages", totalPages)
    })
}
internal fun List<ResourceObject<JsonObject>>.document() = JsonApiDocument(data = JsonApiJson.encodeToJsonElement(this))
private fun Long.formatted() = String.format(Locale.ROOT, "REG-%06d", this)
