package mx.edu.orizaba.nahuatlcorpus.review.adapters

import java.time.OffsetDateTime
import java.util.UUID
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import mx.edu.orizaba.nahuatlcorpus.review.ports.PendingVerdictEvent
import mx.edu.orizaba.nahuatlcorpus.review.ports.VerdictEvent
import mx.edu.orizaba.nahuatlcorpus.review.ports.VerdictOutbox
import mx.edu.orizaba.nahuatlcorpus.review.ports.VerdictRelayStore
import org.springframework.jdbc.core.simple.JdbcClient

class JdbcVerdictOutbox(private val db: JdbcClient) : VerdictOutbox, VerdictRelayStore {
    override fun append(event: VerdictEvent) {
        // Keep sequence allocation ordered through commit, including across service replicas.
        db.sql("LOCK TABLE review_service.outbox IN SHARE ROW EXCLUSIVE MODE").update()
        db.sql("""
            INSERT INTO review_service.outbox(event_id, type, aggregate_id, payload, created_at)
            VALUES (:eventId, :type, :id, CAST(:payload AS jsonb), :createdAt)
            ON CONFLICT (aggregate_id, (payload->>'result')) WHERE type = 'ReviewClosed' DO NOTHING
        """).param("eventId", UUID.randomUUID()).param("type", event.type).param("id", event.contributionId)
            .param("payload", event.data.toString()).param("createdAt", event.occurredAt.utc()).update()
    }

    override fun tryAcquireRelay(): Boolean =
        db.sql("SELECT pg_try_advisory_xact_lock(hashtext('review_service.outbox.relay')::bigint)")
            .query(Boolean::class.javaObjectType).single()

    override fun unpublished(limit: Int): List<PendingVerdictEvent> = db.sql("""
        SELECT seq, event_id, type, aggregate_id, payload, created_at
        FROM review_service.outbox WHERE published_at IS NULL ORDER BY seq LIMIT :limit
    """).param("limit", limit).query { row, _ ->
        PendingVerdictEvent(row.getLong("seq"), row.getObject("event_id", UUID::class.java), VerdictEvent(
            row.getString("type"), row.getObject("aggregate_id", UUID::class.java),
            row.getObject("created_at", OffsetDateTime::class.java).toInstant(),
            Json.decodeFromString<JsonObject>(row.getString("payload")),
        ))
    }.list()

    override fun markPublished(sequences: List<Long>) {
        check(db.sql("""
            UPDATE review_service.outbox SET published_at = clock_timestamp()
            WHERE published_at IS NULL AND seq IN (:sequences)
        """).param("sequences", sequences).update() == sequences.size)
    }
}
