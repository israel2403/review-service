package mx.edu.orizaba.nahuatlcorpus.review.integration

import com.github.tomakehurst.wiremock.WireMockServer
import com.github.tomakehurst.wiremock.client.WireMock.*
import com.github.tomakehurst.wiremock.core.WireMockConfiguration
import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.crypto.ECDSASigner
import com.nimbusds.jose.jwk.Curve
import com.nimbusds.jose.jwk.JWKSet
import com.nimbusds.jose.jwk.gen.ECKeyGenerator
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.Date
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.*
import kotlinx.serialization.json.*
import mx.edu.orizaba.nahuatlcorpus.review.adapters.HttpFeedClient
import mx.edu.orizaba.nahuatlcorpus.review.adapters.JdbcAssignments
import mx.edu.orizaba.nahuatlcorpus.review.application.FeedPoller
import mx.edu.orizaba.nahuatlcorpus.review.observability.withRequestId
import mx.edu.orizaba.nahuatlcorpus.review.ports.FeedEvent
import mx.edu.orizaba.nahuatlcorpus.review.ports.FeedPage
import mx.edu.orizaba.nahuatlcorpus.shared.jsonapi.ErrorCode
import mx.edu.orizaba.nahuatlcorpus.shared.jsonapi.JSON_API_MEDIA_TYPE
import org.junit.jupiter.api.AfterAll
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.boot.testcontainers.service.connection.ServiceConnection
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.context.annotation.Primary
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.testcontainers.postgresql.PostgreSQLContainer

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = ["review.feed.poll-interval=1h"])
@Import(ReviewApiIT.Dependencies::class)
class ReviewApiIT {
    @Test
    fun recordingFeedClientForwardsTheCurrentRequestId() {
        val requestId = "abc12345-${UUID.randomUUID()}"
        val cursor = Long.MAX_VALUE
        page(cursor, emptyList())
        val result = withRequestId(requestId) {
            HttpFeedClient(mock.baseUrl(), "fixture-feed-token").read(cursor, 200)
        }
        assertEquals(cursor, result.lastSeq)
        mock.verify(getRequestedFor(urlPathEqualTo("/internal/v1/events"))
            .withQueryParam("after", equalTo(cursor.toString()))
            .withHeader("X-Request-Id", equalTo(requestId)))
    }

    @TestConfiguration(proxyBeanMethods = false)
    class Dependencies {
        @Bean @ServiceConnection
        fun postgres(): PostgreSQLContainer = PostgreSQLContainer("postgres:17-alpine")

        @Bean @Primary
        fun reviewClock(): Clock = MutableClock(ZoneOffset.UTC)

        private class MutableClock(private val timeZone: ZoneId) : Clock() {
            override fun getZone() = timeZone
            override fun withZone(zone: ZoneId): Clock = MutableClock(zone)
            override fun instant(): Instant = now.get()
        }
    }

    @LocalServerPort private var port: Int = 0
    @Autowired lateinit var poller: FeedPoller
    @Autowired lateinit var jdbc: JdbcClient

    @Test
    fun reviewsProjectedRecordsThroughTheSpecialistApi() {
        val specialistId = UUID.randomUUID()
        val contributor = UUID.randomUUID()
        val specialist = token(specialistId, "SPECIALIST", "Lingüista")
        val self = token(contributor, "SPECIALIST")
        val contributorToken = token(contributor, "CONTRIBUTOR")
        val receiving = UUID.randomUUID()
        val older = UUID.randomUUID()
        val deleted = UUID.randomUUID()
        val feed = mutableListOf<FeedEvent>()
        fun event(type: String, at: String = "2026-12-09T14:00:00Z", data: JsonObjectBuilder.() -> Unit) {
            feed += FeedEvent(feed.size + 1L, UUID.randomUUID().toString(), type, 1, at, buildJsonObject(data))
        }
        fun announce(id: UUID, code: Int, word: String, created: String) =
            event("ContributionAnnounced", created) {
                put("id", id.toString()); put("publicCode", code); put("contributorId", contributor.toString())
                put("contributorName", if (code == 16) "Ána López" else null)
                put("kind", "WORD"); put("nahuatlText", word); put("spanishText", if (code == 16) "Fúego" else null)
                put("translationState", if (code == 16) "COMPLETE" else "PENDING")
                put("knownWord", null as String?); put("knownWordMeaning", null as String?)
                put("categoryCode", "naturaleza"); put("variantCode", "zongolica-ver")
                put("notes", null as String?); put("recordedAt", null as String?); put("createdAt", created)
            }
        fun take(id: UUID, number: Int) = event("TakeStored") {
            put("contributionId", id.toString()); put("number", number); put("durationMs", 500)
            put("style", listOf("NORMAL", "SLOWER", "EXPRESSIVE")[number - 1]); put("peakDbfs", -3.0)
            put("clipped", false); put("uploadedAt", "2026-12-09T14:00:00Z")
        }
        fun submit(id: UUID, at: String) = event("ContributionSubmitted", at) {
            put("contributionId", id.toString()); put("submittedAt", at); put("version", 4)
        }
        announce(receiving, 16, "Tlētl", "2026-12-09T13:00:00Z")
        take(receiving, 1)
        announce(older, 15, "Ātl", "2026-12-09T12:00:00Z")
        (1..3).forEach { take(older, it) }
        submit(older, "2026-12-09T16:00:00Z")
        announce(deleted, 17, "Yōllōtl", "2026-12-09T13:30:00Z")
        event("ContributionDeleted") { put("contributionId", deleted.toString()) }
        event("UnknownEvent") {}
        val firstCursor = feed.last().seq
        page(0, feed)
        page(firstCursor, emptyList())
        poller.poll()
        // An initial scheduled poll may have already started with the empty page.
        if (jdbc.sql("SELECT last_seq FROM review_service.feed_cursor WHERE source = 'recording'")
                .query(Long::class.javaObjectType).single() == 0L
        ) poller.poll()

        // With the flag off, even an assignment to a different specialist changes no response.
        JdbcAssignments(jdbc).assign(contributor, UUID.randomUUID(), 1, Instant.EPOCH)
        val url = "/api/v1/review-items/$receiving"
        val takeOne = "$url/takes/1"
        val malformed = "/api/v1/review-items/bad"
        expectError(request("GET", url, null), ErrorCode.AUTHENTICATION_REQUIRED)
        expectError(request("GET", url, contributorToken), ErrorCode.INSUFFICIENT_ROLE)
        expectError(request("GET", malformed, specialist), ErrorCode.RESOURCE_NOT_FOUND)
        expectError(request("GET", "/api/v1/review-items/$deleted", specialist), ErrorCode.RESOURCE_NOT_FOUND)
        assertEquals(200, request("GET", "/actuator/health/liveness", null, accept = "*/*").statusCode())

        val contributors = request("GET", "/api/v1/contributors?filter%5Bq%5D=ana", specialist).data().jsonArray
        val contributorAttrs = contributors.single().jsonObject.getValue("attributes").jsonObject
        assertEquals("Ána López", contributorAttrs.text("name"))
        assertEquals(2, contributorAttrs.getValue("counts").jsonObject.getValue("total").jsonPrimitive.int)
        val detail = request("GET", url, specialist).data().jsonObject
        val attributes = detail.getValue("attributes").jsonObject
        assertEquals("NOT_SENT", attributes.text("result"))
        assertEquals("REG-000016", attributes.text("publicCode"))
        val takes = attributes.getValue("takes").jsonArray
        assertEquals(3, takes.size)
        assertEquals(JsonNull, takes[1].jsonObject["durationMs"])
        assertEquals("EXPRESSIVE", takes[2].jsonObject.text("style"))
        assertEquals(url, detail.getValue("links").jsonObject.text("self"))
        assertEquals(firstCursor, jdbc.sql("SELECT last_seq FROM review_service.feed_cursor WHERE source = 'recording'")
            .query(Long::class.javaObjectType).single())
        assertEquals(firstCursor, jdbc.sql("SELECT count(*) FROM review_service.processed_events")
            .query(Long::class.javaObjectType).single())

        expectError(verdict(takeOne, self, 0), ErrorCode.SELF_REVIEW_FORBIDDEN)
        expectError(verdict(takeOne, specialist, 0), ErrorCode.CONTRIBUTION_NOT_SENT)
        expectError(verdict("$url/takes/2", specialist, 0), ErrorCode.RESOURCE_NOT_FOUND)
        expectError(verdict("$url/takes/4", specialist, 0), ErrorCode.RESOURCE_NOT_FOUND)
        expectError(verdict(takeOne, specialist, 0, """{"verdict":"INCORRECT"}"""), ErrorCode.REQUIRED_FIELD,
            "/data/attributes/reasonCategory")
        expectError(verdict(takeOne, specialist, 0, """{"verdict":"INCORRECT","reasonCategory":"OTHER","reason":"${"x".repeat(601)}"}"""),
            ErrorCode.INVALID_VALUE, "/data/attributes/reason")
        expectError(correction(takeOne, specialist, 0, "{}"), ErrorCode.REQUIRED_FIELD)
        expectError(correction(takeOne, specialist, 0, """{"observations":"${"x".repeat(601)}"}"""), ErrorCode.INVALID_VALUE)
        expectError(request("GET", "/api/v1/review-items?sort=bad", specialist), ErrorCode.INVALID_VALUE)
        expectError(request("GET", "/api/v1/review-items?bad=1", specialist), ErrorCode.UNSUPPORTED_QUERY_PARAMETER)
        expectError(request("PUT", "$takeOne/verdict", specialist, "{"), ErrorCode.MALFORMED_JSON)

        take(receiving, 2)
        take(receiving, 3)
        submit(receiving, "2026-12-09T17:00:00Z")
        // Replay an event ID under a new sequence to exercise idempotency in PostgreSQL.
        feed += feed.first().copy(seq = feed.size + 1L)
        val last = feed.last().seq
        page(firstCursor, feed.drop(firstCursor.toInt()))
        page(last, emptyList())
        now.set(Instant.parse("2026-12-10T05:59:59Z"))
        assertEquals("PENDING", request("GET", url, specialist).attributes().text("result"))

        for (value in listOf("tletl", "fuego", "reg-000016", "ana")) {
            val found = request("GET", "/api/v1/review-items?filter%5Bq%5D=$value" +
                "&filter%5Bcategory%5D=naturaleza&filter%5Bkind%5D=WORD&filter%5Bcontributor%5D=$contributor" +
                "&filter%5Bresult%5D=PENDING,IN_REVIEW&sort=submittedAt", specialist).data().jsonArray
            assertTrue(found.any { it.jsonObject.text("id") == receiving.toString() }, "search by $value")
            if (value == "ana") assertEquals(listOf(older, receiving).map(UUID::toString),
                found.map { it.jsonObject.text("id") })
            else assertEquals(1, found.size)
        }
        val sorted = request("GET", "/api/v1/review-items?sort=-submittedAt", specialist).data().jsonArray
        assertEquals(listOf(receiving, older).map(UUID::toString), sorted.map { it.jsonObject.text("id") })

        // Paging returns the same order as the unpaged list, one slice at a time, with the totals in meta.
        val all = request("GET", "/api/v1/review-items?sort=-submittedAt", specialist).data().jsonArray
            .map { it.jsonObject.text("id") }
        val pages = (1..all.size + 1).map { number ->
            val response = request("GET", "/api/v1/review-items?sort=-submittedAt&page%5Bnumber%5D=$number&page%5Bsize%5D=1", specialist)
            val meta = Json.parseToJsonElement(response.body()).jsonObject.getValue("meta").jsonObject.getValue("page").jsonObject
            assertEquals(all.size.toLong(), meta.getValue("total").jsonPrimitive.content.toLong())
            assertEquals(all.size.toLong(), meta.getValue("totalPages").jsonPrimitive.content.toLong())
            assertEquals(number.toString(), meta.text("number"))
            response.data().jsonArray.map { it.jsonObject.text("id") }
        }
        assertEquals(all, pages.dropLast(1).flatten())
        assertTrue(pages.last().isEmpty(), "a page past the last is empty")
        val mine = request("GET", "/api/v1/review-items?filter%5Bcontributor%5D=$contributor&page%5Bnumber%5D=1&page%5Bsize%5D=5", specialist)
        val mineMeta = Json.parseToJsonElement(mine.body()).jsonObject.getValue("meta").jsonObject.getValue("page").jsonObject
        assertEquals(mine.data().jsonArray.size.toLong(), mineMeta.getValue("total").jsonPrimitive.content.toLong())
        assertTrue(mine.data().jsonArray.all { it.jsonObject.getValue("attributes").jsonObject.text("contributorId") == contributor.toString() })
        expectError(request("GET", "/api/v1/review-items?page%5Bnumber%5D=0&page%5Bsize%5D=5", specialist), ErrorCode.INVALID_VALUE)
        expectError(request("GET", "/api/v1/review-items?page%5Bnumber%5D=1&page%5Bsize%5D=101", specialist), ErrorCode.INVALID_VALUE)
        expectError(request("GET", "/api/v1/review-items?page%5Bnumber%5D=1", specialist), ErrorCode.INVALID_VALUE)
        assertTrue("meta" !in Json.parseToJsonElement(
            request("GET", "/api/v1/review-items", specialist).body()).jsonObject, "unpaged list has no meta")

        expectError(verdict(takeOne, specialist, 99), ErrorCode.VERSION_CONFLICT, "/meta/version")
        expectError(correction(takeOne, specialist, 0), ErrorCode.CORRECTION_NEEDS_INCORRECT_TAKE)
        assertEquals("IN_REVIEW", verdict(takeOne, specialist, 0).attributes().text("result"))
        expectError(verdict(takeOne, specialist, 1), ErrorCode.TAKE_ALREADY_REVIEWED)
        verdict("$url/takes/2", specialist, 1, """{"verdict":"INCORRECT","reasonCategory":"OTHER","reason":"Detalle"}""").attributes()
        assertEquals("PARTIAL", verdict("$url/takes/3", specialist, 2).attributes().text("result"))
        val corrected = correction("$url/takes/2", specialist, 3).attributes()
        assertEquals("CORRECTION_REQUESTED", corrected.text("result"))
        assertEquals("Lingüista", corrected.getValue("takes").jsonArray[1].jsonObject.text("specialistName"))
        expectError(correction("$url/takes/2", specialist, 4), ErrorCode.CORRECTION_NEEDS_INCORRECT_TAKE)

        val stats = request("GET", "/api/v1/review-stats/me", specialist).attributes()
        val goal = stats.getValue("goal").jsonObject
        assertEquals("2026-12-09", goal.text("date"))
        assertEquals(1, goal.getValue("words").jsonObject.getValue("done").jsonPrimitive.int)
        assertEquals(3, stats.getValue("recent").jsonArray.size)
        now.set(Instant.parse("2026-12-10T06:00:00Z"))
        val next = request("GET", "/api/v1/review-stats/me", specialist).attributes().getValue("goal").jsonObject
        assertEquals("2026-12-10", next.text("date"))
        assertEquals(0, next.getValue("words").jsonObject.getValue("done").jsonPrimitive.int)
        assertEquals(5, next.getValue("words").jsonObject.getValue("target").jsonPrimitive.int)
        assertEquals(3, next.getValue("phrases").jsonObject.getValue("target").jsonPrimitive.int)

        val corrupt = FeedEvent(last + 2, UUID.randomUUID().toString(), "TakeStored", 1,
            "2026-12-09T18:00:00Z", buildJsonObject {})
        val tombstone = FeedEvent(last + 1, UUID.randomUUID().toString(), "ContributionDeleted", 1,
            "2026-12-09T18:00:00Z", buildJsonObject { put("contributionId", receiving.toString()) })
        page(last, listOf(tombstone, corrupt))
        poller.poll()
        assertEquals(last, jdbc.sql("SELECT last_seq FROM review_service.feed_cursor WHERE source = 'recording'")
            .query(Long::class.javaObjectType).single())
        assertEquals("CORRECTION_REQUESTED", request("GET", url, specialist).attributes().text("result"))
    }

    private fun verdict(take: String, token: String, version: Int, attrs: String = """{"verdict":"CORRECT"}""") =
        request("PUT", "$take/verdict", token, """{"data":{"type":"take-verdicts","attributes":$attrs},"meta":{"version":$version}}""")

    private fun correction(take: String, token: String, version: Int, attrs: String = """{"checks":["AUDIO_QUALITY"]}""") =
        request("POST", "$take/correction-request", token,
            """{"data":{"type":"correction-requests","attributes":$attrs},"meta":{"version":$version}}""")

    @Test
    fun exposesPrometheusScrapeWithoutOpeningOtherActuatorEndpoints() {
        assertEquals(401, request("GET", "/actuator/private-fixture-segment", null).statusCode())
        assertEquals(401, request("GET", "/actuator/env", null).statusCode())
        assertEquals(401, request("POST", "/actuator/prometheus", null).statusCode())

        val reviewer = UUID.randomUUID()
        val itemId = UUID.randomUUID()
        val bearer = token(reviewer, "SPECIALIST")
        expectError(request("GET", "/api/v1/review-items/$itemId", bearer), ErrorCode.RESOURCE_NOT_FOUND)

        val scrape = request("GET", "/actuator/prometheus", null, accept = "text/plain")
        assertEquals(200, scrape.statusCode())
        assertTrue(scrape.headers().firstValue("Content-Type").orElse("").startsWith("text/plain"))
        assertTrue("jvm_" in scrape.body())
        assertTrue("http_server_requests" in scrape.body())
        assertTrue("private-fixture-segment" !in scrape.body())
        assertTrue("uri=\"/api/v1/review-items/{id}\"" in scrape.body())
        assertTrue(itemId.toString() !in scrape.body())
        assertTrue(reviewer.toString() !in scrape.body())
        assertTrue(bearer !in scrape.body())
    }

    private fun request(
        method: String, path: String, token: String?, body: String? = null, accept: String = JSON_API_MEDIA_TYPE,
    ): HttpResponse<String> {
        val builder = HttpRequest.newBuilder(URI("http://localhost:$port$path")).header("Accept", accept)
        token?.let { builder.header("Authorization", "Bearer $it") }
        body?.let { builder.header("Content-Type", JSON_API_MEDIA_TYPE) }
        return HttpClient.newHttpClient().use {
            it.send(builder.method(method, body?.let(HttpRequest.BodyPublishers::ofString)
                ?: HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString())
        }
    }

    private fun HttpResponse<String>.data(): JsonElement {
        assertEquals(200, statusCode(), body())
        return Json.parseToJsonElement(body()).jsonObject.getValue("data")
    }

    private fun HttpResponse<String>.attributes() = data().jsonObject.getValue("attributes").jsonObject

    private fun expectError(response: HttpResponse<String>, code: ErrorCode, pointer: String? = null) {
        assertEquals(code.httpStatus, response.statusCode(), response.body())
        assertEquals(JSON_API_MEDIA_TYPE, response.headers().firstValue("Content-Type").orElse("").substringBefore(';'))
        val error = Json.parseToJsonElement(response.body()).jsonObject.getValue("errors").jsonArray.single().jsonObject
        assertEquals(code.name, error.text("code"))
        if (pointer != null) assertEquals(pointer, error.getValue("source").jsonObject.text("pointer"))
    }

    private fun JsonObject.text(field: String) = getValue(field).jsonPrimitive.content

    companion object {
        private val now = AtomicReference(Instant.parse("2026-12-09T05:59:59Z"))
        private val signing = ECKeyGenerator(Curve.P_384).keyID("test-key").generate()
        private val mock = WireMockServer(WireMockConfiguration.options().dynamicPort())

        @JvmStatic @DynamicPropertySource
        fun properties(registry: DynamicPropertyRegistry) {
            mock.start()
            mock.stubFor(get(urlEqualTo("/jwks")).willReturn(okJson(JWKSet(signing.toPublicJWK()).toString())))
            page(0, emptyList())
            registry.add("spring.security.oauth2.resourceserver.jwt.jwk-set-uri") { "${mock.baseUrl()}/jwks" }
            registry.add("review.feed.url") { mock.baseUrl() }
            registry.add("review.feed.token") { "fixture-feed-token" }
        }

        private fun page(after: Long, events: List<FeedEvent>) {
            mock.stubFor(get(urlPathEqualTo("/internal/v1/events"))
                .withHeader("Authorization", equalTo("Bearer fixture-feed-token"))
                .withQueryParam("after", equalTo(after.toString())).withQueryParam("limit", equalTo("200"))
                .willReturn(okJson(Json.encodeToString(FeedPage(events, events.lastOrNull()?.seq ?: after)))))
        }

        private fun token(id: UUID, role: String, name: String? = null): String {
            val claims = JWTClaimsSet.Builder().subject(id.toString()).issuer("nahuatl-corpus").audience("nahuatl-corpus")
                .expirationTime(Date.from(Instant.now().plusSeconds(300))).claim("roles", listOf(role))
                .apply { if (name != null) claim("name", name) }.build()
            return SignedJWT(JWSHeader.Builder(JWSAlgorithm.ES384).keyID(signing.keyID).build(), claims)
                .apply { sign(ECDSASigner(signing)) }.serialize()
        }

        @JvmStatic @AfterAll fun close() = mock.stop()
    }
}
