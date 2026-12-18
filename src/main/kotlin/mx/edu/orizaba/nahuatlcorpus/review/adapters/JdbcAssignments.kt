package mx.edu.orizaba.nahuatlcorpus.review.adapters

import java.sql.Types
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import mx.edu.orizaba.nahuatlcorpus.review.ports.AssignmentProjection
import org.springframework.jdbc.core.simple.JdbcClient

class JdbcAssignments(private val db: JdbcClient) : AssignmentProjection {
    override fun assign(contributor: UUID, specialist: UUID?, version: Int, updatedAt: Instant) {
        db.sql("""
            INSERT INTO review_service.assignments AS current_assignment (contributor_id, specialist_id, assignment_version, updated_at)
            VALUES (:contributor, :specialist, :version, :updatedAt)
            ON CONFLICT (contributor_id) DO UPDATE SET
                specialist_id = EXCLUDED.specialist_id,
                assignment_version = EXCLUDED.assignment_version,
                updated_at = EXCLUDED.updated_at
            WHERE current_assignment.assignment_version < EXCLUDED.assignment_version
        """).param("contributor", contributor).param("specialist", specialist, Types.OTHER)
            .param("version", version).param("updatedAt", updatedAt.atOffset(ZoneOffset.UTC)).update()
    }
}
