package mx.edu.orizaba.nahuatlcorpus.review.observability

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.LoggerContext
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.OutputStreamAppender
import jakarta.servlet.FilterChain
import java.io.ByteArrayOutputStream
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import org.slf4j.MDC
import org.springframework.boot.logging.logback.StructuredLogEncoder
import org.springframework.core.env.Environment
import org.springframework.mock.env.MockEnvironment
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse

class RequestIdFilterTest {
    @Test
    fun correlatesValidMissingAndMalformedIdsIncludingRejections() {
        val logger = LoggerFactory.getLogger(RequestIdFilter::class.java) as Logger
        val output = ByteArrayOutputStream()
        val environment = MockEnvironment()
            .withProperty("logging.structured.ecs.service.name", "review-service")
            .withProperty("logging.structured.ecs.service.environment", "test")
        val encodingContext = LoggerContext().apply {
            putObject(Environment::class.java.name, environment)
        }
        val encoder = StructuredLogEncoder().apply {
            context = encodingContext
            setFormat("ecs")
            start()
        }
        val appender = OutputStreamAppender<ILoggingEvent>().apply {
            context = logger.loggerContext
            setEncoder(encoder)
            setOutputStream(output)
            start()
        }
        logger.addAppender(appender)
        try {
            val accepted = request("abc12345-test", 401)
            assertEquals("abc12345-test", accepted)
            val generated = request(null, 200)
            val replacement = request("invalid id", 400)
            assertEquals(generated, UUID.fromString(generated).toString())
            assertEquals(replacement, UUID.fromString(replacement).toString())
            assertNotEquals(generated, replacement)
            val records = output.toString(Charsets.UTF_8).lineSequence().filter(String::isNotBlank)
                .map { Json.parseToJsonElement(it).jsonObject }.toList()
            assertEquals(listOf(accepted, generated, replacement),
                records.map { it.getValue("request").jsonObject.getValue("id").jsonPrimitive.content })
            val first = records.first()
            assertEquals("HTTP request completed with status 401", first.getValue("message").jsonPrimitive.content)
            assertEquals("review-service", first.getValue("service").jsonObject.getValue("name").jsonPrimitive.content)
            assertEquals("test", first.getValue("service").jsonObject.getValue("environment").jsonPrimitive.content)
        } finally {
            logger.detachAppender(appender)
            appender.stop()
            encoder.stop()
            encodingContext.stop()
        }
    }

    @Test
    fun clearsTheIdAfterAnException() {
        assertFailsWith<IllegalStateException> {
            RequestIdFilter().doFilter(MockHttpServletRequest(), MockHttpServletResponse(), FilterChain { _, _ ->
                error("Fixture failure")
            })
        }
        assertNull(MDC.get(REQUEST_ID_MDC))
    }

    private fun request(sent: String?, status: Int): String {
        val request = MockHttpServletRequest("GET", "/api/v1/fixture")
        sent?.let { request.addHeader(REQUEST_ID_HEADER, it) }
        val response = MockHttpServletResponse()
        RequestIdFilter().doFilter(request, response, FilterChain { _, _ ->
            assertEquals(response.getHeader(REQUEST_ID_HEADER), MDC.get(REQUEST_ID_MDC))
            response.status = status
        })
        assertNull(MDC.get(REQUEST_ID_MDC))
        return requireNotNull(response.getHeader(REQUEST_ID_HEADER))
    }
}
