package mx.edu.orizaba.nahuatlcorpus.review.config

import org.springframework.boot.context.properties.ConfigurationProperties

@ConfigurationProperties("review.kafka")
class KafkaReviewProperties(
    val bootstrap: String,
    val username: String,
    val password: String,
    val caPath: String,
    val topic: String = "recording.contributions",
    val assignmentsTopic: String = "admin.assignments",
    val retryMs: Long = 2_000,
    val publishTopic: String = "review.verdicts",
    val batchSize: Int = 100,
) {
    init {
        require(bootstrap.isNotBlank()) { "REVIEW_KAFKA_BOOTSTRAP is required" }
        require(username.isNotBlank()) { "REVIEW_KAFKA_USERNAME is required" }
        require(password.isNotBlank()) { "REVIEW_KAFKA_PASSWORD is required" }
        require(caPath.isNotBlank()) { "REVIEW_KAFKA_CA_PATH is required" }
    }

    fun connection(): Map<String, Any> = mapOf(
        "bootstrap.servers" to bootstrap,
        "security.protocol" to "SASL_SSL",
        "sasl.mechanism" to "SCRAM-SHA-512",
        "sasl.jaas.config" to scramLogin(username, password),
        "ssl.truststore.type" to "PEM",
        "ssl.truststore.location" to caPath,
    )
}

private fun scramLogin(username: String, password: String): String {
    fun quote(value: String) = "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
    return "org.apache.kafka.common.security.scram.ScramLoginModule required " +
        "username=${quote(username)} password=${quote(password)};"
}
