package mx.edu.orizaba.nahuatlcorpus.review.observability

import jakarta.servlet.FilterChain
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import java.util.UUID
import java.util.concurrent.Executor
import org.slf4j.LoggerFactory
import org.slf4j.MDC
import org.springframework.core.Ordered
import org.springframework.core.annotation.Order
import org.springframework.stereotype.Component
import org.springframework.web.filter.OncePerRequestFilter

@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
class RequestIdFilter : OncePerRequestFilter() {
    override fun doFilterInternal(request: HttpServletRequest, response: HttpServletResponse, chain: FilterChain) {
        val id = request.getHeader(REQUEST_ID_HEADER)?.takeIf(idPattern::matches) ?: UUID.randomUUID().toString()
        response.setHeader(REQUEST_ID_HEADER, id)
        withRequestId(id) {
            chain.doFilter(request, response)
            if (!request.requestURI.startsWith("/actuator/health")) {
                log.info("HTTP request completed with status {}", response.status)
            }
        }
    }

    private companion object {
        val idPattern = Regex("[A-Za-z0-9-]{8,64}")
        val log = LoggerFactory.getLogger(RequestIdFilter::class.java)
    }
}

internal const val REQUEST_ID_HEADER = "X-Request-Id"
internal const val REQUEST_ID_MDC = "request.id"

internal inline fun <T> withRequestId(id: String, block: () -> T): T {
    val previous = MDC.get(REQUEST_ID_MDC)
    MDC.put(REQUEST_ID_MDC, id)
    try {
        return block()
    } finally {
        if (previous == null) MDC.remove(REQUEST_ID_MDC) else MDC.put(REQUEST_ID_MDC, previous)
    }
}


// A shared poll keeps the context of the caller that submitted it.
internal fun Executor.withRequestIds() = Executor { task ->
    val id = MDC.get(REQUEST_ID_MDC) ?: UUID.randomUUID().toString()
    execute { withRequestId(id) { task.run() } }
}
