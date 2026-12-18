package mx.edu.orizaba.nahuatlcorpus.review.config

import mx.edu.orizaba.nahuatlcorpus.review.adapters.KafkaContributionConsumer
import mx.edu.orizaba.nahuatlcorpus.review.application.AssignmentEvents
import mx.edu.orizaba.nahuatlcorpus.review.application.ContributionEvents
import mx.edu.orizaba.nahuatlcorpus.review.ports.AssignmentProjection
import mx.edu.orizaba.nahuatlcorpus.review.ports.FeedProjection
import mx.edu.orizaba.nahuatlcorpus.review.ports.Transactions
import org.apache.kafka.clients.consumer.KafkaConsumer
import org.apache.kafka.common.serialization.StringDeserializer
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.scheduling.annotation.Scheduled

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "review", name = ["source"], havingValue = "kafka")
@EnableConfigurationProperties(KafkaReviewProperties::class)
class KafkaConsumerConfiguration {
    @Bean(destroyMethod = "close")
    fun kafkaContributionConsumer(
        properties: KafkaReviewProperties, projection: FeedProjection, assignments: AssignmentProjection, transactions: Transactions,
    ): KafkaContributionConsumer {
        require(properties.topic.isNotBlank() && properties.assignmentsTopic.isNotBlank() &&
            properties.topic != properties.assignmentsTopic && properties.retryMs in 1..300_000)
        val consumer = KafkaConsumer(
            properties.connection() + mapOf(
                "group.id" to "review",
                "auto.offset.reset" to "earliest",
                "enable.auto.commit" to false,
                "isolation.level" to "read_committed",
                "max.poll.records" to 1,
            ), StringDeserializer(), StringDeserializer(),
        )
        return KafkaContributionConsumer(
            consumer, properties.topic, ContributionEvents(projection), transactions, properties.retryMs,
            properties.assignmentsTopic, AssignmentEvents(assignments),
        )
    }

    @Bean
    fun kafkaConsumerSchedule(consumer: KafkaContributionConsumer) = KafkaConsumerSchedule(consumer)
}

class KafkaConsumerSchedule(private val consumer: KafkaContributionConsumer) {
    @Scheduled(fixedDelayString = "\${review.kafka.interval:100ms}")
    fun poll() = consumer.poll()
}
