package mx.edu.orizaba.nahuatlcorpus.review.config

import java.time.Clock
import java.time.ZoneId
import mx.edu.orizaba.nahuatlcorpus.review.adapters.JdbcAssignments
import mx.edu.orizaba.nahuatlcorpus.review.adapters.JdbcContributionProjection
import mx.edu.orizaba.nahuatlcorpus.review.adapters.JdbcReviews
import mx.edu.orizaba.nahuatlcorpus.review.adapters.JdbcTransactions
import mx.edu.orizaba.nahuatlcorpus.review.adapters.JdbcVerdictOutbox
import mx.edu.orizaba.nahuatlcorpus.review.application.Reviews
import mx.edu.orizaba.nahuatlcorpus.review.ports.*
import org.springframework.beans.factory.annotation.Value
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate

@Configuration(proxyBeanMethods = false)
class ReviewConfiguration {
    @Bean fun verdictOutbox(db: JdbcClient) = JdbcVerdictOutbox(db)
    @Bean fun clock(): Clock = Clock.systemUTC()
    @Bean fun reviewsRepository(db: JdbcClient): ReviewRepository = JdbcReviews(db)
    @Bean fun assignments(db: JdbcClient): AssignmentProjection = JdbcAssignments(db)
    @Bean fun projection(db: JdbcClient): ContributionProjection = JdbcContributionProjection(db)
    @Bean fun transactions(manager: PlatformTransactionManager): Transactions = JdbcTransactions(TransactionTemplate(manager))

    @Bean
    fun reviews(
        repository: ReviewRepository, tx: Transactions, clock: Clock,
        @Value("\${review.time-zone}") zone: String, outbox: VerdictOutbox,
        @Value("\${review.assignments.enforced:false}") assignmentsEnforced: Boolean,
    ) = Reviews(repository, tx, clock, ZoneId.of(zone), outbox, assignmentsEnforced)
}
