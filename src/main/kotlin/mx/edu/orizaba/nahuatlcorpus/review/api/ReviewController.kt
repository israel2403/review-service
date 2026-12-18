package mx.edu.orizaba.nahuatlcorpus.review.api

import jakarta.servlet.http.HttpServletRequest
import mx.edu.orizaba.nahuatlcorpus.review.application.FeedPoller
import mx.edu.orizaba.nahuatlcorpus.review.application.Reviews
import mx.edu.orizaba.nahuatlcorpus.review.domain.ReasonCategory
import mx.edu.orizaba.nahuatlcorpus.review.domain.Verdict
import mx.edu.orizaba.nahuatlcorpus.shared.jsonapi.JsonApiDocument
import mx.edu.orizaba.nahuatlcorpus.shared.jsonapi.JsonApiJson
import org.springframework.http.ResponseEntity
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.web.bind.annotation.*

@RestController
class ReviewController(private val reviews: Reviews, private val poller: FeedPoller?) {
    @GetMapping("/api/v1/contributors")
    fun contributors(@AuthenticationPrincipal actor: Jwt, request: HttpServletRequest): ResponseEntity<String> {
        request.accepts()
        request.query("filter[q]")
        val query = request.search()
        poller?.catchUpIfStale()
        return json(reviews.contributors(query, actor.specialist().id).map { it.resource() }.document())
    }

    @GetMapping("/api/v1/review-items")
    fun list(@AuthenticationPrincipal actor: Jwt, request: HttpServletRequest): ResponseEntity<String> {
        request.accepts()
        val filter = request.itemFilter()
        val page = request.pageRequest()
        poller?.catchUpIfStale()
        if (page == null) return json(reviews.list(filter, actor.specialist().id).map { it.resource() }.document())
        val result = reviews.page(filter, page, actor.specialist().id)
        return json(result.items.map { it.resource() }.document().copy(meta = result.meta()))
    }

    @GetMapping("/api/v1/review-items/{id}")
    fun detail(@PathVariable("id") id: String, @AuthenticationPrincipal actor: Jwt, request: HttpServletRequest): ResponseEntity<String> {
        request.accepts()
        request.query()
        val key = id.resourceId()
        poller?.catchUpIfStale()
        return json(reviews.detail(key, actor.specialist().id).value().resource().document())
    }

    @PutMapping("/api/v1/review-items/{id}/takes/{n}/verdict")
    fun verdict(
        @PathVariable("id") id: String, @PathVariable("n") number: String,
        @AuthenticationPrincipal actor: Jwt, request: HttpServletRequest,
    ): ResponseEntity<String> {
        val key = id.resourceId()
        val take = number.takeNumber()
        val mutation = request.mutation("take-verdicts", "verdict", "reasonCategory", "reason")
        val result = reviews.verdict(key, take, actor.specialist(), mutation.version,
            requireNotNull(mutation.choice<Verdict>("verdict", required = true)),
            mutation.choice<ReasonCategory>("reasonCategory"), mutation.text("reason"))
        return json(result.value().resource().document())
    }

    @PostMapping("/api/v1/review-items/{id}/takes/{n}/correction-request")
    fun correction(
        @PathVariable("id") id: String, @PathVariable("n") number: String,
        @AuthenticationPrincipal actor: Jwt, request: HttpServletRequest,
    ): ResponseEntity<String> {
        val key = id.resourceId()
        val take = number.takeNumber()
        val mutation = request.mutation("correction-requests", "checks", "observations")
        val result = reviews.correct(key, take, actor.specialist(), mutation.version,
            mutation.checks(), mutation.text("observations"))
        return json(result.value().resource().document())
    }

    @GetMapping("/api/v1/review-stats/me")
    fun stats(@AuthenticationPrincipal actor: Jwt, request: HttpServletRequest): ResponseEntity<String> {
        request.accepts()
        request.query()
        poller?.catchUpIfStale()
        return json(reviews.stats(actor.specialist().id).resource().document())
    }

    private fun json(document: JsonApiDocument): ResponseEntity<String> =
        ResponseEntity.ok().contentType(jsonApiMedia).header("Cache-Control", "no-store").header("Vary", "Accept")
            .body(JsonApiJson.encodeToString(document))
}
