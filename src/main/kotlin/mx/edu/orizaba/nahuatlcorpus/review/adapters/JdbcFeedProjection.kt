package mx.edu.orizaba.nahuatlcorpus.review.adapters

import java.sql.Types
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import mx.edu.orizaba.nahuatlcorpus.review.domain.Contribution
import mx.edu.orizaba.nahuatlcorpus.review.domain.Take
import mx.edu.orizaba.nahuatlcorpus.review.ports.FeedProjection
import org.springframework.jdbc.core.simple.JdbcClient

class JdbcFeedProjection(private val db: JdbcClient) : FeedProjection {
    override fun cursor(lock: Boolean): Long = db.sql(
        "SELECT last_seq FROM review_service.feed_cursor WHERE source = 'recording'" + if (lock) " FOR UPDATE" else "",
    ).query(Long::class.javaObjectType).single()

    override fun advance(seq: Long) {
        db.sql("UPDATE review_service.feed_cursor SET last_seq = :seq WHERE source = 'recording'")
            .param("seq", seq).update()
    }

    override fun markProcessed(event: UUID): Boolean = db.sql("""
        INSERT INTO review_service.processed_events(event_id) VALUES (:id) ON CONFLICT DO NOTHING
    """).param("id", event).update() == 1

    override fun announce(contribution: Contribution, occurredAt: Instant) {
        db.sql("""
            INSERT INTO review_service.contributors AS u (id, name, updated_at)
            VALUES (:id, :name, :at)
            ON CONFLICT (id) DO UPDATE SET name = COALESCE(EXCLUDED.name, u.name),
                updated_at = GREATEST(EXCLUDED.updated_at, u.updated_at)
        """).param("id", contribution.contributorId).param("name", contribution.contributorName)
            .param("at", occurredAt.utc()).update()

        // A deleted receiving draft may be recreated with the same client-generated ID.
        db.sql("""
            DELETE FROM review_service.takes t USING review_service.contributions c
            WHERE c.id = :id AND c.id = t.contribution_id AND c.sent_state = 'DELETED'
        """).param("id", contribution.id).update()
        db.sql("""
            INSERT INTO review_service.contributions AS c (
                id, public_code, contributor_id, kind, nahuatl_text, spanish_text, translation_state,
                known_word, known_word_meaning, category_code, variant_code, notes, recorded_at, created_at, sent_state
            ) VALUES (
                :id, :code, :owner, :kind, :nahuatl, :spanish, :translation, :word, :meaning,
                :category, :variant, :notes, :recorded, :created, 'NOT_SENT'
            ) ON CONFLICT (id) DO UPDATE SET public_code = EXCLUDED.public_code,
                contributor_id = EXCLUDED.contributor_id, kind = EXCLUDED.kind, nahuatl_text = EXCLUDED.nahuatl_text,
                spanish_text = EXCLUDED.spanish_text, translation_state = EXCLUDED.translation_state,
                known_word = EXCLUDED.known_word, known_word_meaning = EXCLUDED.known_word_meaning,
                category_code = EXCLUDED.category_code, variant_code = EXCLUDED.variant_code,
                notes = EXCLUDED.notes, recorded_at = EXCLUDED.recorded_at, created_at = EXCLUDED.created_at,
                sent_state = CASE WHEN c.sent_state = 'DELETED' THEN 'NOT_SENT' ELSE c.sent_state END
        """).param("id", contribution.id).param("code", contribution.publicCode).param("owner", contribution.contributorId)
            .param("kind", contribution.kind.name).param("nahuatl", contribution.nahuatlText)
            .param("spanish", contribution.spanishText).param("translation", contribution.translationState.name)
            .param("word", contribution.knownWord).param("meaning", contribution.knownWordMeaning)
            .param("category", contribution.categoryCode).param("variant", contribution.variantCode)
            .param("notes", contribution.notes)
            .param("recorded", contribution.recordedAt?.utc(), Types.TIMESTAMP_WITH_TIMEZONE)
            .param("created", contribution.createdAt.utc()).update()
    }

    override fun storeTake(id: UUID, take: Take) {
        db.sql("""
            INSERT INTO review_service.takes (contribution_id, number, style, duration_ms, peak_dbfs, clipped, uploaded_at)
            VALUES (:id, :number, :style, :duration, :peak, :clipped, :uploaded)
            ON CONFLICT (contribution_id, number) DO UPDATE SET style = EXCLUDED.style,
                duration_ms = EXCLUDED.duration_ms, peak_dbfs = EXCLUDED.peak_dbfs,
                clipped = EXCLUDED.clipped, uploaded_at = EXCLUDED.uploaded_at
        """).param("id", id).param("number", take.number).param("style", take.style.name).param("duration", take.durationMs)
            .param("peak", take.peakDbfs).param("clipped", take.clipped).param("uploaded", take.uploadedAt.utc()).update()
    }

    override fun submit(id: UUID, at: Instant) {
        db.sql("""
            UPDATE review_service.contributions SET sent_state = 'SENT', submitted_at = :at
            WHERE id = :id AND sent_state = 'NOT_SENT'
        """).param("id", id).param("at", at.utc()).update()
    }

    override fun delete(id: UUID) {
        db.sql("UPDATE review_service.contributions SET sent_state = 'DELETED' WHERE id = :id")
            .param("id", id).update()
    }
}

internal fun Instant.utc() = atOffset(ZoneOffset.UTC)
