package mx.edu.orizaba.nahuatlcorpus.review.config

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class KafkaReviewPropertiesTest {
    @Test
    fun rejectsEachMissingRequiredKafkaSettingByName() {
        val names = listOf("BOOTSTRAP", "USERNAME", "PASSWORD", "CA_PATH")
        val values = listOf("localhost:9093", "fixture", "fixture", "/unused")
        for (index in names.indices) {
            val missing = values.toMutableList().apply { this[index] = "" }
            val failure = assertFailsWith<IllegalArgumentException> {
                KafkaReviewProperties(missing[0], missing[1], missing[2], missing[3])
            }
            assertEquals("REVIEW_KAFKA_${names[index]} is required", failure.message)
        }
    }
}
