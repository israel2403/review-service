package mx.edu.orizaba.nahuatlcorpus.review.api

import java.util.UUID
import mx.edu.orizaba.nahuatlcorpus.review.domain.Problem
import mx.edu.orizaba.nahuatlcorpus.review.domain.ReviewOutcome
import mx.edu.orizaba.nahuatlcorpus.shared.jsonapi.ErrorCode
import mx.edu.orizaba.nahuatlcorpus.shared.jsonapi.ErrorObject
import mx.edu.orizaba.nahuatlcorpus.shared.jsonapi.ErrorSource
import mx.edu.orizaba.nahuatlcorpus.shared.jsonapi.JSON_API_MEDIA_TYPE
import mx.edu.orizaba.nahuatlcorpus.shared.jsonapi.JsonApiDocument
import mx.edu.orizaba.nahuatlcorpus.shared.jsonapi.JsonApiJson
import mx.edu.orizaba.nahuatlcorpus.shared.jsonapi.Outcome
import org.slf4j.LoggerFactory
import org.springframework.http.ResponseEntity
import org.springframework.web.HttpRequestMethodNotSupportedException
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.RestControllerAdvice
import org.springframework.web.servlet.resource.NoResourceFoundException

class ApiError(
    val problems: List<Problem>,
    val status: Int = if (problems.any { it.code.httpStatus == 400 }) 400 else problems.first().code.httpStatus,
) : RuntimeException("Review API request failed")

internal fun reject(code: ErrorCode, source: ErrorSource? = null): Nothing = throw ApiError(listOf(Problem(code, source)))

internal fun <T> ReviewOutcome<T>.value(): T = when (this) {
    is Outcome.Success -> value
    is Outcome.Failure -> throw ApiError(error)
}

object ApiErrors {
    private val log = LoggerFactory.getLogger(ApiErrors::class.java)

    fun body(problems: List<Problem>, requestId: String? = null, statusOverride: Int? = null): String =
        JsonApiJson.encodeToString(JsonApiDocument(errors = problems.map { problem ->
            val id = UUID.randomUUID().toString()
            log.info("Review API error {} request {} code {}", id, requestId, problem.publicCode)
            ErrorObject(
                id = id, status = (statusOverride ?: problem.code.httpStatus).toString(), code = problem.publicCode,
                title = problem.publicTitle, detail = problem.publicTitle.takeUnless { problem.code == ErrorCode.INTERNAL_ERROR },
                source = problem.source, meta = problem.meta,
            )
        }))
}

@RestControllerAdvice
class ErrorAdvice {
    @ExceptionHandler(ApiError::class)
    fun application(error: ApiError, request: jakarta.servlet.http.HttpServletResponse): ResponseEntity<String> {
        val response = ResponseEntity.status(error.status)
            .header("Content-Type", JSON_API_MEDIA_TYPE)
            .header("Cache-Control", "no-store")
            .header("Vary", "Accept")
        val statusOverride = error.status.takeIf { error.problems.size == 1 }
        return response.body(ApiErrors.body(error.problems, request.getHeader("X-Request-Id"), statusOverride))
    }

    @ExceptionHandler(NoResourceFoundException::class)
    fun notFound(response: jakarta.servlet.http.HttpServletResponse) =
        application(ApiError(listOf(Problem(ErrorCode.RESOURCE_NOT_FOUND))), response)

    @ExceptionHandler(HttpRequestMethodNotSupportedException::class)
    fun unsupportedMethod(error: HttpRequestMethodNotSupportedException, response: jakarta.servlet.http.HttpServletResponse):
        ResponseEntity<String> {
        error.headers.allow.takeIf { it.isNotEmpty() }?.let { response.setHeader("Allow", it.joinToString(", ")) }
        return application(ApiError(listOf(Problem(ErrorCode.METHOD_NOT_ALLOWED))), response)
    }

    @ExceptionHandler(Exception::class)
    fun unexpected(error: Exception, response: jakarta.servlet.http.HttpServletResponse): ResponseEntity<String> {
        // Type and origin only: messages may carry request data.
        unexpectedLog.error("Unexpected {} at {}", error.javaClass.name, error.stackTrace.firstOrNull())
        return application(ApiError(listOf(Problem(ErrorCode.INTERNAL_ERROR))), response)
    }

    private val unexpectedLog = LoggerFactory.getLogger(ApiErrors::class.java)
}
