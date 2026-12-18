package mx.edu.orizaba.nahuatlcorpus.review.config

import java.time.Clock
import java.time.ZoneId
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import mx.edu.orizaba.nahuatlcorpus.review.adapters.HttpFeedClient
import mx.edu.orizaba.nahuatlcorpus.review.adapters.JdbcAssignments
import mx.edu.orizaba.nahuatlcorpus.review.adapters.JdbcFeedProjection
import mx.edu.orizaba.nahuatlcorpus.review.adapters.JdbcReviews
import mx.edu.orizaba.nahuatlcorpus.review.adapters.JdbcTransactions
import mx.edu.orizaba.nahuatlcorpus.review.adapters.JdbcVerdictOutbox
import mx.edu.orizaba.nahuatlcorpus.review.application.FeedPoller
import mx.edu.orizaba.nahuatlcorpus.review.application.Reviews
import mx.edu.orizaba.nahuatlcorpus.review.observability.withRequestIds
import mx.edu.orizaba.nahuatlcorpus.review.ports.*
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate

@Configuration(proxyBeanMethods = false)
class ReviewConfiguration {
    @Bean fun verdictOutbox(db: JdbcClient) = JdbcVerdictOutbox(db)
    @Bean fun clock(): Clock = Clock.systemUTC()
    @Bean fun reviewsRepository(db: JdbcClient): ReviewRepository = JdbcReviews(db)
    @Bean fun assignments(db: JdbcClient): AssignmentProjection = JdbcAssignments(db)
    @Bean fun projection(db: JdbcClient): FeedProjection = JdbcFeedProjection(db)
    @Bean fun transactions(manager: PlatformTransactionManager): Transactions = JdbcTransactions(TransactionTemplate(manager))

    @Bean
    fun reviews(
        repository: ReviewRepository, tx: Transactions, clock: Clock,
        @Value("\${review.time-zone}") zone: String, outbox: VerdictOutbox,
        @Value("\${review.assignments.enforced:false}") assignmentsEnforced: Boolean,
    ) = Reviews(repository, tx, clock, ZoneId.of(zone), outbox, assignmentsEnforced)
}

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "review", name = ["source"], havingValue = "feed", matchIfMissing = true)
class FeedConfiguration {
    @Bean
    fun feedClient(@Value("\${review.feed.url}") url: String, @Value("\${review.feed.token}") token: String): FeedClient =
        HttpFeedClient(url, token)

    @Bean(destroyMethod = "shutdownNow")
    fun feedExecutor(): ExecutorService = Executors.newSingleThreadExecutor { task -> Thread(task, "recording-feed") }

    @Bean
    fun feedPoller(
        client: FeedClient, projection: FeedProjection, tx: Transactions, clock: Clock, feedExecutor: ExecutorService,
    ) = FeedPoller(client, projection, tx, clock, feedExecutor.withRequestIds()) { log.warn("Recording feed poll failed") }

    @Bean fun feedSchedule(poller: FeedPoller) = FeedSchedule(poller)

    private companion object { val log = LoggerFactory.getLogger(FeedConfiguration::class.java) }
}

class FeedSchedule(private val poller: FeedPoller) {
    @Scheduled(fixedDelayString = "\${review.feed.poll-interval:2s}")
    fun poll() = poller.poll()
}
