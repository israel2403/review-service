package mx.edu.orizaba.nahuatlcorpus.review.application

import java.time.Instant
import java.util.UUID
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import mx.edu.orizaba.nahuatlcorpus.review.ports.AssignmentProjection

class AssignmentEvents(private val projection: AssignmentProjection) {
    // The versioned upsert also deduplicates replays, including unassignments.
    fun apply(key: String?, event: ContributionEvent) {
        if (event.type != "ContributorAssignmentChanged") return
        require(event.version == 1)
        event.eventId.uuid()
        val assignment = json.decodeFromJsonElement(Assignment.serializer(), event.data)
        require(key == assignment.contributorId && assignment.assignmentVersion >= 0)
        projection.assign(
            assignment.contributorId.uuid(), assignment.specialistId?.uuid(),
            assignment.assignmentVersion, Instant.parse(event.occurredAt),
        )
    }

    private fun String.uuid(): UUID = UUID.fromString(this).also { require(it.toString().equals(this, ignoreCase = true)) }

    private companion object { val json = Json { ignoreUnknownKeys = true } }
}

@Serializable
private data class Assignment(val contributorId: String, val specialistId: String?, val assignmentVersion: Int)
