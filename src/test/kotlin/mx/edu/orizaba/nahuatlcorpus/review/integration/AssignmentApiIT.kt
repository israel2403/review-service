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
import java.time.Instant
import java.util.Date
import java.util.UUID
import kotlin.test.*
import kotlinx.serialization.json.*
import mx.edu.orizaba.nahuatlcorpus.review.adapters.JdbcAssignments
import mx.edu.orizaba.nahuatlcorpus.review.adapters.KafkaContributionConsumer
import org.springframework.test.context.bean.override.mockito.MockitoBean
import mx.edu.orizaba.nahuatlcorpus.review.application.AssignmentEvents
import mx.edu.orizaba.nahuatlcorpus.review.application.ContributionEvent
import mx.edu.orizaba.nahuatlcorpus.review.domain.Contribution
import mx.edu.orizaba.nahuatlcorpus.review.domain.Take
import mx.edu.orizaba.nahuatlcorpus.review.ports.ContributionProjection
import mx.edu.orizaba.nahuatlcorpus.review.ports.Transactions
import mx.edu.orizaba.nahuatlcorpus.shared.domain.ContributionKind
import mx.edu.orizaba.nahuatlcorpus.shared.domain.TakeStyle
import mx.edu.orizaba.nahuatlcorpus.shared.domain.TranslationState
import mx.edu.orizaba.nahuatlcorpus.shared.jsonapi.JSON_API_MEDIA_TYPE
import org.junit.jupiter.api.AfterAll
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.boot.testcontainers.service.connection.ServiceConnection
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.testcontainers.postgresql.PostgreSQLContainer

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = ["review.assignments.enforced=true", "review.kafka.bootstrap=localhost:1", "review.kafka.username=fixture",
        "review.kafka.password=fixture", "review.kafka.ca-path=/unused"])
@Import(AssignmentApiIT.Dependencies::class)
class AssignmentApiIT {
    @TestConfiguration(proxyBeanMethods = false)
    class Dependencies {
        @Bean @ServiceConnection
        fun postgres(): PostgreSQLContainer = PostgreSQLContainer("postgres:17-alpine")
    }

    @LocalServerPort private var port: Int = 0
    @MockitoBean lateinit var kafkaConsumer: KafkaContributionConsumer
    @Autowired lateinit var db: JdbcClient
    @Autowired lateinit var projection: ContributionProjection
    @Autowired lateinit var transactions: Transactions

    @Test
    fun versionedProjectionScopesListsAndRejectsUnauthorizedMutations() {
        val reviewer = UUID.randomUUID()
        val other = UUID.randomUUID()
        val firstOwner = UUID.randomUUID()
        val otherOwner = UUID.randomUUID()
        val unassignedOwner = UUID.randomUUID()
        val first = UUID.randomUUID()
        val second = UUID.randomUUID()
        val hidden = UUID.randomUUID()
        val unassigned = UUID.randomUUID()
        val at = Instant.parse("2026-12-10T00:00:00Z")
        val events = AssignmentEvents(JdbcAssignments(db))

        fun assign(owner: UUID, specialist: UUID?, version: Int, timestamp: Instant = at) {
            val event = ContributionEvent(UUID.randomUUID().toString(), "ContributorAssignmentChanged", 1,
                timestamp.toString(), buildJsonObject {
                    put("contributorId", owner.toString())
                    put("specialistId", specialist?.toString())
                    put("assignmentVersion", version)
                })
            transactions.run { events.apply(owner.toString(), event) }
        }
        // Assignment records can precede recording events, and timestamps cannot override the version.
        assign(firstOwner, reviewer, 2)
        assign(firstOwner, other, 1, at.plusSeconds(10))
        assign(firstOwner, other, 2, at.plusSeconds(20))
        assign(otherOwner, other, 1)
        assign(unassignedOwner, reviewer, 1)
        assign(unassignedOwner, null, 2)
        assign(unassignedOwner, reviewer, 1)
        val stored = db.sql("SELECT specialist_id, assignment_version, updated_at FROM review_service.assignments WHERE contributor_id = :id")
            .param("id", firstOwner).query { row, _ ->
                Triple(row.getObject("specialist_id", UUID::class.java), row.getInt("assignment_version"),
                    row.getObject("updated_at", java.time.OffsetDateTime::class.java).toInstant())
            }.single()
        assertEquals(Triple(reviewer, 2, at), stored)
        assertEquals(1L, db.sql("""
            SELECT count(*) FROM review_service.assignments
            WHERE contributor_id = :id AND specialist_id IS NULL AND assignment_version = 2
        """).param("id", unassignedOwner).query(Long::class.javaObjectType).single())

        fun announce(id: UUID, owner: UUID, code: Long) = transactions.run {
            projection.announce(Contribution(id, code, owner, "Contributor fixture", ContributionKind.WORD,
                "Atl", "Agua", TranslationState.COMPLETE, null, null, "naturaleza", "zongolica-ver",
                null, null, at.plusSeconds(code)), at)
            projection.storeTake(id, Take(1, TakeStyle.NORMAL, 400, -3.0, false, at))
            projection.submit(id, at)
        }
        announce(first, firstOwner, 1)
        announce(second, firstOwner, 2)
        announce(hidden, otherOwner, 3)
        announce(unassigned, unassignedOwner, 4)

        val mine = token(reviewer)
        val theirs = token(other)
        val path = "/api/v1/review-items"
        fun ids(response: HttpResponse<String>): List<String> {
            assertEquals(200, response.statusCode(), response.body())
            return Json.parseToJsonElement(response.body()).jsonObject.getValue("data").jsonArray.map {
                it.jsonObject.getValue("id").jsonPrimitive.content
            }
        }
        assertEquals(listOf(first.toString(), second.toString()), ids(request("GET", path, mine)))
        assertEquals(listOf(hidden.toString()), ids(request("GET", path, theirs)))
        assertTrue(ids(request("GET", "$path?filter%5Bcontributor%5D=$otherOwner", mine)).isEmpty())
        val directory = request("GET", "/api/v1/contributors", mine)
        assertEquals(listOf(firstOwner.toString()), ids(directory))
        val counts = Json.parseToJsonElement(directory.body()).jsonObject.getValue("data").jsonArray.single()
            .jsonObject.getValue("attributes").jsonObject.getValue("counts").jsonObject
        assertEquals(2, counts.getValue("total").jsonPrimitive.int)
        val paged = request("GET", "$path?page%5Bnumber%5D=2&page%5Bsize%5D=1", mine)
        assertEquals(listOf(second.toString()), ids(paged))
        val page = Json.parseToJsonElement(paged.body()).jsonObject.getValue("meta").jsonObject.getValue("page").jsonObject
        assertEquals(2L, page.getValue("total").jsonPrimitive.long)
        assertEquals(2L, page.getValue("totalPages").jsonPrimitive.long)
        assertEquals(200, request("GET", "$path/$first", mine).statusCode())

        fun outboxCount() = db.sql("SELECT count(*) FROM review_service.outbox").query(Long::class.javaObjectType).single()
        val before = outboxCount()
        for (id in listOf(hidden, unassigned)) {
            forbidden(request("GET", "$path/$id", mine))
            forbidden(request("PUT", "$path/$id/takes/1/verdict", mine,
                """{"data":{"type":"take-verdicts","attributes":{"verdict":"CORRECT"}},"meta":{"version":0}}"""))
            forbidden(request("POST", "$path/$id/takes/1/correction-request", mine,
                """{"data":{"type":"correction-requests","attributes":{"checks":["AUDIO_QUALITY"]}},"meta":{"version":0}}"""))
        }
        assertEquals(before, outboxCount())
        assertEquals(0L, db.sql("SELECT count(*) FROM review_service.take_verdicts").query(Long::class.javaObjectType).single())
        assertEquals(0L, db.sql("SELECT count(*) FROM review_service.correction_requests").query(Long::class.javaObjectType).single())
        assertEquals(200, request("GET", "/api/v1/review-stats/me", mine).statusCode())
        assertEquals(404, request("GET", "$path/${UUID.randomUUID()}", mine).statusCode())

        assign(firstOwner, other, 3)
        assertTrue(ids(request("GET", path, mine)).isEmpty())
        forbidden(request("GET", "$path/$first", mine))
        assertEquals(200, request("GET", "$path/$first", theirs).statusCode())
    }

    private fun forbidden(response: HttpResponse<String>) {
        assertEquals(403, response.statusCode(), response.body())
        assertEquals(JSON_API_MEDIA_TYPE, response.headers().firstValue("Content-Type").orElse("").substringBefore(';'))
        val error = Json.parseToJsonElement(response.body()).jsonObject.getValue("errors").jsonArray.single().jsonObject
        assertEquals("403", error.getValue("status").jsonPrimitive.content)
        assertEquals("FORBIDDEN", error.getValue("code").jsonPrimitive.content)
    }

    private fun request(method: String, path: String, bearer: String, body: String? = null): HttpResponse<String> {
        val builder = HttpRequest.newBuilder(URI("http://localhost:$port$path"))
            .header("Accept", JSON_API_MEDIA_TYPE).header("Authorization", "Bearer $bearer")
        body?.let { builder.header("Content-Type", JSON_API_MEDIA_TYPE) }
        return HttpClient.newHttpClient().use {
            it.send(builder.method(method, body?.let(HttpRequest.BodyPublishers::ofString)
                ?: HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString())
        }
    }

    companion object {
        private val signing = ECKeyGenerator(Curve.P_384).keyID("assignment-test").generate()
        private val mock = WireMockServer(WireMockConfiguration.options().dynamicPort())

        @JvmStatic @DynamicPropertySource
        fun properties(registry: DynamicPropertyRegistry) {
            mock.start()
            mock.stubFor(get(urlEqualTo("/jwks")).willReturn(okJson(JWKSet(signing.toPublicJWK()).toString())))
            registry.add("spring.security.oauth2.resourceserver.jwt.jwk-set-uri") { "${mock.baseUrl()}/jwks" }
        }

        private fun token(id: UUID): String {
            val claims = JWTClaimsSet.Builder().subject(id.toString()).issuer("nahuatl-corpus").audience("nahuatl-corpus")
                .expirationTime(Date.from(Instant.now().plusSeconds(300))).claim("roles", listOf("SPECIALIST")).build()
            return SignedJWT(JWSHeader.Builder(JWSAlgorithm.ES384).keyID(signing.keyID).build(), claims)
                .apply { sign(ECDSASigner(signing)) }.serialize()
        }

        @JvmStatic @AfterAll fun close() = mock.stop()
    }
}
