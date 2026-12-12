package mx.edu.orizaba.nahuatlcorpus.review.api

import jakarta.servlet.http.HttpServletRequest
import java.util.Collections
import java.util.UUID
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.*
import mx.edu.orizaba.nahuatlcorpus.review.domain.*
import mx.edu.orizaba.nahuatlcorpus.shared.domain.ContributionId
import mx.edu.orizaba.nahuatlcorpus.shared.domain.ContributionKind
import mx.edu.orizaba.nahuatlcorpus.shared.domain.TakeNumber
import mx.edu.orizaba.nahuatlcorpus.shared.jsonapi.*
import org.springframework.http.MediaType
import org.springframework.security.oauth2.jwt.Jwt

internal val jsonApiMedia = MediaType.parseMediaType(JSON_API_MEDIA_TYPE)
internal fun HttpServletRequest.accepts(target: MediaType = jsonApiMedia) {
    val header = Collections.list(getHeaders("Accept")).joinToString(",")
    if (header.isBlank()) return
    val ranges = try {
        MediaType.parseMediaTypes(header)
    } catch (_: IllegalArgumentException) {
        reject(ErrorCode.NOT_ACCEPTABLE)
    }
    val candidates = ranges.filter {
        it.includes(target) && it.parameters.keys.all { param -> param == "q" || (target == jsonApiMedia && param == "profile") }
    }
    if (target == jsonApiMedia && ranges.any { it.type == target.type && it.subtype == target.subtype } &&
        candidates.none { it.type == target.type && it.subtype == target.subtype }
    ) reject(ErrorCode.NOT_ACCEPTABLE)
    val preferred = candidates.maxWithOrNull(compareBy<MediaType> {
        if (it.isWildcardType) 0 else if (it.subtype == "*") 1 else if (it.isWildcardSubtype) 2 else 3
    }.thenBy { it.qualityValue })
    if (preferred == null || preferred.qualityValue <= 0) reject(ErrorCode.NOT_ACCEPTABLE)
}

internal fun HttpServletRequest.requireBodyType(expected: MediaType) {
    val type = try {
        MediaType.parseMediaType(contentType.orEmpty())
    } catch (_: IllegalArgumentException) {
        reject(ErrorCode.UNSUPPORTED_MEDIA_TYPE)
    }
    if (type.type != expected.type || type.subtype != expected.subtype ||
        type.parameters.keys.any { it != "profile" || expected != jsonApiMedia }
    ) reject(ErrorCode.UNSUPPORTED_MEDIA_TYPE)
}

internal fun HttpServletRequest.query(vararg allowed: String) {
    parameterMap.entries.forEach { (name, values) ->
        val safe = name.takeIf { it.matches(Regex("[a-zA-Z0-9_.\\[\\]-]{1,64}")) }
        if (name !in allowed) reject(ErrorCode.UNSUPPORTED_QUERY_PARAMETER, ErrorSource(parameter = safe))
        if (values.size != 1) reject(ErrorCode.INVALID_VALUE, ErrorSource(parameter = safe))
    }
}

internal data class Mutation(val attributes: JsonObject, val version: Int) {
    fun text(name: String, required: Boolean = false): String? {
        val source = ErrorSource(pointer = "/data/attributes/$name")
        val value = attributes[name]
        if (value == null || value == JsonNull) {
            if (required) reject(ErrorCode.REQUIRED_FIELD, source)
            return null
        }
        return (value as? JsonPrimitive)?.takeIf { it.isString }?.content
            ?.also { if ('\u0000' in it) reject(ErrorCode.INVALID_VALUE, source) }
            ?: reject(ErrorCode.INVALID_TYPE, source)
    }

    inline fun <reified T : Enum<T>> choice(name: String, required: Boolean = false): T? =
        text(name, required)?.let { raw ->
            enumValues<T>().firstOrNull { it.name == raw }
                ?: reject(ErrorCode.INVALID_VALUE, ErrorSource(pointer = "/data/attributes/$name"))
        }

    fun checks(): List<CorrectionCheck> {
        val source = ErrorSource(pointer = "/data/attributes/checks")
        val raw = attributes["checks"] ?: return emptyList()
        val list = raw as? JsonArray ?: reject(ErrorCode.INVALID_TYPE, source)
        return list.map {
            val value = (it as? JsonPrimitive)?.takeIf { value -> value.isString }?.content
                ?: reject(ErrorCode.INVALID_TYPE, source)
            CorrectionCheck.entries.firstOrNull { it.name == value } ?: reject(ErrorCode.INVALID_VALUE, source)
        }
    }
}

internal fun HttpServletRequest.mutation(type: String, vararg allowed: String): Mutation {
    query()
    requireBodyType(jsonApiMedia)
    accepts()
    val bytes = inputStream.readNBytes(65_537)
    if (bytes.size > 65_536) reject(ErrorCode.REQUEST_TOO_LARGE)
    val element = try {
        JsonApiJson.parseToJsonElement(bytes.decodeToString(throwOnInvalidSequence = true))
    } catch (_: SerializationException) {
        reject(ErrorCode.MALFORMED_JSON)
    } catch (_: java.nio.charset.CharacterCodingException) {
        reject(ErrorCode.MALFORMED_JSON)
    }
    if (element !is JsonObject || "errors" in element) invalid("")
    val doc = try {
        JsonApiJson.decodeFromJsonElement<JsonApiDocument>(element)
    } catch (_: IllegalArgumentException) {
        invalid("")
    }
    if (doc.included?.isNotEmpty() == true) invalid("/included")
    val data = doc.data as? JsonObject ?: invalid("/data")
    val actual = (data["type"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: invalid("/data/type")
    if (actual != type) reject(ErrorCode.RESOURCE_TYPE_CONFLICT, ErrorSource(pointer = "/data/type"))
    if ("relationships" in data) reject(ErrorCode.UNSUPPORTED_FIELD, ErrorSource(pointer = "/data/relationships"))
    val attrs = data["attributes"] as? JsonObject ?: invalid("/data/attributes")
    if (attrs.keys.any { it !in allowed }) reject(ErrorCode.UNSUPPORTED_FIELD, ErrorSource(pointer = "/data/attributes"))
    val version = (doc.meta?.get("version") as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull?.takeIf { it >= 0 }
        ?: invalid("/meta/version")
    return Mutation(attrs, version)
}

internal fun HttpServletRequest.itemFilter(): ItemFilter {
    query("filter[contributor]", "filter[category]", "filter[kind]", "filter[result]", "filter[q]", "sort",
        "page[number]", "page[size]")
    val owner = getParameter("filter[contributor]")?.let {
        mx.edu.orizaba.nahuatlcorpus.shared.domain.UserId.parse(it).getOrNull()?.value?.let(UUID::fromString)
            ?: badParameter("filter[contributor]")
    }
    val kind = getParameter("filter[kind]")?.let { raw ->
        ContributionKind.entries.firstOrNull { it.name == raw } ?: badParameter("filter[kind]")
    }
    val results = getParameter("filter[result]")?.split(',')?.map { raw ->
        ReviewResult.entries.firstOrNull { it.name == raw.trim() } ?: badParameter("filter[result]")
    }?.toSet().orEmpty()
    val sort = when (getParameter("sort")) {
        null, "createdAt" -> ItemSort.CREATED
        "submittedAt" -> ItemSort.SUBMITTED
        "-submittedAt" -> ItemSort.SUBMITTED_DESC
        "-completedAt" -> ItemSort.COMPLETED_DESC
        else -> badParameter("sort")
    }
    val category = getParameter("filter[category]")?.also {
        if (it.isBlank() || '\u0000' in it) badParameter("filter[category]")
    }
    return ItemFilter(owner, category, kind, results, search(), sort)
}

/** `page[number]` and `page[size]` together, or neither (the unpaged list). */
internal fun HttpServletRequest.pageRequest(): PageRequest? {
    val number = getParameter("page[number]")
    val size = getParameter("page[size]")
    if (number == null && size == null) return null
    val parsedNumber = number?.toIntOrNull()?.takeIf { it >= 1 } ?: badParameter("page[number]")
    val parsedSize = size?.toIntOrNull()?.takeIf { it in 1..MAX_PAGE_SIZE } ?: badParameter("page[size]")
    return PageRequest(parsedNumber, parsedSize)
}

private const val MAX_PAGE_SIZE = 100

internal fun HttpServletRequest.search(): String? = getParameter("filter[q]")?.trim()?.takeIf { it.isNotEmpty() }
    ?.also { if ('\u0000' in it) badParameter("filter[q]") }

internal fun String.resourceId(): UUID = ContributionId.parse(this).getOrNull()?.value?.let(UUID::fromString)
    ?: reject(ErrorCode.RESOURCE_NOT_FOUND)

internal fun String.takeNumber(): Int = toIntOrNull()?.let { TakeNumber.of(it).getOrNull()?.value }
    ?: reject(ErrorCode.RESOURCE_NOT_FOUND)

internal fun Jwt.specialist() = Specialist(
    UUID.fromString(subject ?: reject(ErrorCode.AUTHENTICATION_REQUIRED)),
    (claims["name"] as? String)?.trim()?.takeIf { it.isNotEmpty() && '\u0000' !in it },
)

private fun invalid(pointer: String): Nothing = reject(ErrorCode.INVALID_DOCUMENT, ErrorSource(pointer = pointer))
private fun badParameter(name: String): Nothing = reject(ErrorCode.INVALID_VALUE, ErrorSource(parameter = name))
