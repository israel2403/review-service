package mx.edu.orizaba.nahuatlcorpus.review.config

import mx.edu.orizaba.nahuatlcorpus.review.adapters.KafkaVerdictPublisher
import mx.edu.orizaba.nahuatlcorpus.review.application.VerdictRelay
import mx.edu.orizaba.nahuatlcorpus.review.ports.Transactions
import mx.edu.orizaba.nahuatlcorpus.review.ports.VerdictRelayStore
import org.apache.kafka.clients.producer.KafkaProducer
import org.apache.kafka.common.serialization.StringSerializer
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "review.kafka", name = ["publish-enabled"], havingValue = "true")
@EnableConfigurationProperties(KafkaReviewProperties::class)
class KafkaVerdictConfiguration {
    // The relay may wait on broker acks while the feed or Kafka consumer continues polling.
    @Bean
    fun taskScheduler() = ThreadPoolTaskScheduler().apply {
        setPoolSize(2)
        setThreadNamePrefix("review-scheduler-")
    }

    @Bean(destroyMethod = "close")
    fun verdictProducer(properties: KafkaReviewProperties): KafkaProducer<String, String> = KafkaProducer(
        properties.connection() + mapOf(
            "enable.idempotence" to true,
            "acks" to "all",
            "max.in.flight.requests.per.connection" to 5,
            "max.block.ms" to 10_000,
            "request.timeout.ms" to 10_000,
            "delivery.timeout.ms" to 30_000,
        ), StringSerializer(), StringSerializer(),
    )

    @Bean
    fun verdictRelaySchedule(
        properties: KafkaReviewProperties,
        store: VerdictRelayStore,
        producer: KafkaProducer<String, String>,
        transactions: Transactions,
    ): VerdictRelaySchedule {
        require(properties.publishTopic.isNotBlank() && properties.batchSize in 1..1000)
        return VerdictRelaySchedule(VerdictRelay(
            store, KafkaVerdictPublisher(producer, properties.publishTopic), transactions, properties.batchSize,
        ))
    }
}

class VerdictRelaySchedule(private val relay: VerdictRelay) {
    @Scheduled(fixedDelayString = "\${review.kafka.publish-interval:2s}")
    fun publish() = relay.publishBatch()
}
