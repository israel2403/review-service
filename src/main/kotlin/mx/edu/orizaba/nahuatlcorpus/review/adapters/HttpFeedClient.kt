package mx.edu.orizaba.nahuatlcorpus.review.adapters

import java.net.http.HttpClient
import java.time.Duration
import kotlinx.serialization.json.Json
import mx.edu.orizaba.nahuatlcorpus.review.ports.FeedClient
import mx.edu.orizaba.nahuatlcorpus.review.ports.FeedPage
import org.springframework.http.MediaType
import org.springframework.http.client.JdkClientHttpRequestFactory
import org.springframework.web.client.RestClient

class HttpFeedClient(baseUrl: String, private val token: String) : FeedClient {
    private val json = Json { ignoreUnknownKeys = true }
    private val http = RestClient.builder().baseUrl(baseUrl)
        .requestFactory(JdkClientHttpRequestFactory(
            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build(),
        ).apply { setReadTimeout(Duration.ofSeconds(3)) })
        .build()

    override fun read(after: Long, limit: Int): FeedPage {
        if (token.isBlank()) return FeedPage(emptyList(), after)
        val response = http.get().uri("/internal/v1/events?after={after}&limit={limit}", after, limit)
            .accept(MediaType.APPLICATION_JSON).headers { it.setBearerAuth(token) }
            .retrieve().body(String::class.java)
        return json.decodeFromString<FeedPage>(requireNotNull(response))
    }
}
