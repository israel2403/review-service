package mx.edu.orizaba.nahuatlcorpus.review.config

import mx.edu.orizaba.nahuatlcorpus.review.adapters.KafkaContributionConsumer
import mx.edu.orizaba.nahuatlcorpus.review.application.ContributionEvents
import mx.edu.orizaba.nahuatlcorpus.review.ports.FeedProjection
import mx.edu.orizaba.nahuatlcorpus.review.ports.Transactions
import org.apache.kafka.clients.consumer.KafkaConsumer
import org.apache.kafka.common.serialization.StringDeserializer
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.scheduling.annotation.Scheduled

@ConfigurationProperties("review.kafka")
class KafkaReviewProperties(
    val bootstrap: String,
    val username: String,
    val password: String,
    val caPath: String,
    val topic: String = "recording.contributions",
    val retryMs: Long = 2_000,
) {
    init {
        require(listOf(bootstrap, username, password, caPath, topic).none(String::isBlank))
        require(retryMs in 1..300_000)
    }
}

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "review", name = ["source"], havingValue = "kafka")
@EnableConfigurationProperties(KafkaReviewProperties::class)
class KafkaConsumerConfiguration {
    @Bean(destroyMethod = "close")
    fun kafkaContributionConsumer(properties: KafkaReviewProperties, projection: FeedProjection, transactions: Transactions):
        KafkaContributionConsumer {
        val consumer = KafkaConsumer(
            mapOf(
                "bootstrap.servers" to properties.bootstrap,
                "group.id" to "review",
                "security.protocol" to "SASL_SSL",
                "sasl.mechanism" to "SCRAM-SHA-512",
                "sasl.jaas.config" to scramLogin(properties.username, properties.password),
                "ssl.truststore.type" to "PEM",
                "ssl.truststore.location" to properties.caPath,
                "auto.offset.reset" to "earliest",
                "enable.auto.commit" to false,
                "isolation.level" to "read_committed",
                "max.poll.records" to 1,
            ), StringDeserializer(), StringDeserializer(),
        )
        return KafkaContributionConsumer(consumer, properties.topic, ContributionEvents(projection), transactions, properties.retryMs)
    }

    @Bean
    fun kafkaConsumerSchedule(consumer: KafkaContributionConsumer) = KafkaConsumerSchedule(consumer)
}

class KafkaConsumerSchedule(private val consumer: KafkaContributionConsumer) {
    @Scheduled(fixedDelayString = "\${review.kafka.interval:100ms}")
    fun poll() = consumer.poll()
}

private fun scramLogin(username: String, password: String): String {
    fun quote(value: String) = "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
    return "org.apache.kafka.common.security.scram.ScramLoginModule required " +
        "username=${quote(username)} password=${quote(password)};"
}
