package mx.edu.orizaba.nahuatlcorpus.review.adapters

import java.sql.ResultSet
import java.sql.Types
import java.time.Instant
import java.time.OffsetDateTime
import java.util.UUID
import mx.edu.orizaba.nahuatlcorpus.review.domain.*
import mx.edu.orizaba.nahuatlcorpus.review.ports.ReviewRepository
import mx.edu.orizaba.nahuatlcorpus.review.ports.Transactions
import mx.edu.orizaba.nahuatlcorpus.shared.domain.ContributionKind
import mx.edu.orizaba.nahuatlcorpus.shared.domain.TakeStyle
import mx.edu.orizaba.nahuatlcorpus.shared.domain.TranslationState
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.jdbc.support.SqlArrayValue
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.TransactionTemplate

class JdbcTransactions(private val template: TransactionTemplate) : Transactions {
    private val reads = TransactionTemplate(requireNotNull(template.transactionManager)).apply {
        isReadOnly = true
        isolationLevel = TransactionDefinition.ISOLATION_REPEATABLE_READ
    }

    override fun <T : Any> run(block: () -> T): T = requireNotNull(template.execute { block() })
    override fun <T : Any> read(block: () -> T): T = requireNotNull(reads.execute { block() })
}

class JdbcReviews(private val db: JdbcClient) : ReviewRepository {
    override fun contributors(query: String?, assignedSpecialist: UUID?): List<Contributor> {
        val countColumns = ReviewResult.entries.joinToString(", ") {
            "count(*) FILTER (WHERE $RESULT = '${it.name}') AS ${it.name.lowercase()}"
        }
        val search = if (query == null) "" else " AND ${matchesText("u.name")}"
        val assignment = if (assignedSpecialist == null) "" else " AND $ASSIGNED"
        val sql = db.sql("""
            SELECT u.id, u.name, array_agg(DISTINCT c.variant_code ORDER BY c.variant_code) AS variants,
                   max(GREATEST(c.created_at, c.submitted_at, (
                       SELECT max(t.uploaded_at) FROM review_service.takes t WHERE t.contribution_id = c.id
                   ))) AS activity,
                   $countColumns
            $RECORDS WHERE $VISIBLE $search $assignment
            GROUP BY u.id, u.name
            ORDER BY count(*) FILTER (WHERE $RESULT IN ('PENDING', 'IN_REVIEW')) DESC,
                     ${fold("u.name")} NULLS LAST, u.id
        """)
        if (query != null) sql.param("query", query)
        if (assignedSpecialist != null) sql.param("assignedSpecialist", assignedSpecialist)
        return sql.query { row, _ ->
            Contributor(row.uuid("id"), row.getString("name"), row.strings("variants"),
                ReviewResult.entries.associateWith { row.getLong(it.name.lowercase()) }, row.instant("activity"))
        }.list()
    }

    override fun list(filter: ItemFilter, assignedSpecialist: UUID?): List<ReviewItem> {
        val (where, parameters) = filter.where(assignedSpecialist)
        val items = db.sql("""
            $ITEM_COLUMNS $RECORDS WHERE $where
            ORDER BY ${filter.order()} LIMIT 500
        """).params(parameters).query { row, _ -> row.item() }.list()
        return withTakes(items)
    }

    override fun page(filter: ItemFilter, page: PageRequest, assignedSpecialist: UUID?): ItemPage {
        val (where, parameters) = filter.where(assignedSpecialist)
        val total = db.sql("SELECT count(*) $RECORDS WHERE $where")
            .params(parameters).query(Long::class.java).single()
        val items = if (page.offset >= total) emptyList() else db.sql("""
            $ITEM_COLUMNS $RECORDS WHERE $where
            ORDER BY ${filter.order()} LIMIT :limit OFFSET :offset
        """).params(parameters).param("limit", page.size).param("offset", page.offset)
            .query { row, _ -> row.item() }.list()
        return ItemPage(withTakes(items), total, page)
    }

    private fun ItemFilter.where(assignedSpecialist: UUID?): Pair<String, Map<String, Any>> {
        val parameters = linkedMapOf<String, Any>()
        val clauses = buildList<String> {
            add(VISIBLE)
            assignedSpecialist?.let { add(ASSIGNED); parameters["assignedSpecialist"] = it }
            contributor?.let { add("c.contributor_id = :owner"); parameters["owner"] = it }
            category?.let { add("c.category_code = :category"); parameters["category"] = it }
            kind?.let { add("c.kind = :kind"); parameters["kind"] = it.name }
            if (results.isNotEmpty()) {
                add("$RESULT IN (:results)")
                parameters["results"] = results.map { it.name }
            }
            query?.let {
                add(matchesText("concat_ws(' ', c.nahuatl_text, c.spanish_text, ${code("c.public_code")}, u.name)"))
                parameters["query"] = it
            }
        }
        return clauses.joinToString(" AND ") to parameters
    }

    /** Ends with unique columns so pages never overlap or skip rows. */
    private fun ItemFilter.order(): String = when (sort) {
        ItemSort.CREATED -> "c.created_at ASC"
        ItemSort.SUBMITTED -> "c.submitted_at ASC NULLS LAST"
        ItemSort.SUBMITTED_DESC -> "c.submitted_at DESC NULLS LAST"
        ItemSort.COMPLETED_DESC -> "r.completed_at DESC NULLS LAST"
    } + ", c.public_code, c.id"

    override fun find(id: UUID, lock: Boolean): ReviewItem? {
        if (lock && db.sql("SELECT c.id FROM review_service.contributions c WHERE $VISIBLE AND c.id = :id FOR UPDATE")
                .param("id", id).query(UUID::class.java).optional().isEmpty
        ) return null
        val item = db.sql("$ITEM_COLUMNS $RECORDS WHERE $VISIBLE AND c.id = :id")
            .param("id", id).query { row, _ -> row.item() }.optional().orElse(null) ?: return null
        return withTakes(listOf(item)).single()
    }

    private fun withTakes(items: List<ReviewItem>): List<ReviewItem> {
        if (items.isEmpty()) return items
        val takes = db.sql("""
            SELECT t.*, v.verdict, v.reason_category, v.reason, v.specialist_id AS decided_by,
                   v.specialist_name AS decision_name, v.decided_at,
                   q.checks, q.observations, q.specialist_id AS requested_by,
                   q.specialist_name AS request_name, q.requested_at
            FROM review_service.takes t
            LEFT JOIN review_service.take_verdicts v USING (contribution_id, number)
            LEFT JOIN review_service.correction_requests q USING (contribution_id, number)
            WHERE t.contribution_id IN (:ids) ORDER BY t.number
        """).param("ids", items.map { it.contribution.id })
            .query { row, _ -> row.uuid("contribution_id") to row.reviewedTake() }.list()
            .groupBy({ it.first }, { it.second })
        return items.map { it.copy(takes = takes[it.contribution.id].orEmpty()) }
    }

    override fun assignedTo(contributor: UUID, specialist: UUID, lock: Boolean): Boolean {
        // Hold the assignment row until a review mutation and its outbox commit together.
        val locking = if (lock) " FOR SHARE" else ""
        return db.sql("""
            SELECT contributor_id FROM review_service.assignments
            WHERE contributor_id = :contributor AND specialist_id = :specialist
        """ + locking).param("contributor", contributor).param("specialist", specialist)
            .query(UUID::class.java).optional().isPresent
    }

    override fun recordVerdict(id: UUID, number: Int, decision: Decision) {
        db.sql("""
            INSERT INTO review_service.take_verdicts (
                contribution_id, number, verdict, reason_category, reason, specialist_id, specialist_name, decided_at
            ) VALUES (:id, :number, :verdict, :category, :reason, :specialist, :name, :at)
        """).param("id", id).param("number", number).param("verdict", decision.verdict.name)
            .param("category", decision.reasonCategory?.name).param("reason", decision.reason)
            .param("specialist", decision.specialist.id).param("name", decision.specialist.name)
            .param("at", decision.decidedAt.utc()).update()
    }

    override fun recordCorrection(id: UUID, number: Int, correction: Correction) {
        db.sql("""
            INSERT INTO review_service.correction_requests (
                contribution_id, number, checks, observations, specialist_id, specialist_name, requested_at
            ) VALUES (:id, :number, :checks, :notes, :specialist, :name, :at)
        """).param("id", id).param("number", number)
            .param("checks", SqlArrayValue("text", *correction.checks.map { it.name }.toTypedArray()))
            .param("notes", correction.observations)
            .param("specialist", correction.specialist.id).param("name", correction.specialist.name)
            .param("at", correction.requestedAt.utc()).update()
    }

    override fun updateSummary(id: UUID, summary: Summary) {
        db.sql("""
            INSERT INTO review_service.review_results (
                contribution_id, result, reviewed_takes, correct_takes, completed_at, completed_by
            ) VALUES (:id, :result, :reviewed, :correct, :completed, :by)
            ON CONFLICT (contribution_id) DO UPDATE SET result = EXCLUDED.result,
                reviewed_takes = EXCLUDED.reviewed_takes, correct_takes = EXCLUDED.correct_takes,
                completed_at = EXCLUDED.completed_at, completed_by = EXCLUDED.completed_by
        """).param("id", id).param("result", summary.result.name).param("reviewed", summary.reviewedTakes)
            .param("correct", summary.correctTakes)
            .param("completed", summary.completedAt?.utc(), Types.TIMESTAMP_WITH_TIMEZONE)
            .param("by", summary.completedBy, Types.OTHER).update()
        check(db.sql("UPDATE review_service.contributions SET version = version + 1 WHERE id = :id")
            .param("id", id).update() == 1)
    }

    override fun counts(): Map<ReviewResult, Long> = db.sql("""
        SELECT $RESULT AS result, count(*) AS n $RECORDS WHERE $VISIBLE GROUP BY $RESULT
    """).query { row, _ -> ReviewResult.valueOf(row.getString("result")) to row.getLong("n") }.list().toMap()

    override fun goalProgress(specialist: UUID, from: Instant, to: Instant): Map<ContributionKind, GoalProgress> = db.sql("""
        SELECT g.kind, g.daily_target, COALESCE(done.n, 0) AS n
        FROM review_service.goal_settings g
        LEFT JOIN (
            SELECT c.kind, count(*) AS n
            FROM review_service.review_results r JOIN review_service.contributions c ON c.id = r.contribution_id
            WHERE $VISIBLE AND r.completed_by = :owner AND r.completed_at >= :start AND r.completed_at < :end
            GROUP BY c.kind
        ) done USING (kind)
    """).param("owner", specialist).param("start", from.utc()).param("end", to.utc())
        .query { row, _ ->
            ContributionKind.valueOf(row.getString("kind")) to GoalProgress(row.getLong("n"), row.getInt("daily_target"))
        }.list().toMap()

    override fun recent(): List<RecentVerdict> = db.sql("""
        SELECT c.id, c.public_code, c.nahuatl_text, c.spanish_text, c.variant_code, v.number,
               v.verdict, $RESULT AS result, v.decided_at, v.specialist_name
        $RECORDS JOIN review_service.take_verdicts v ON v.contribution_id = c.id
        WHERE $VISIBLE ORDER BY v.decided_at DESC, c.public_code DESC, v.number DESC LIMIT 5
    """).query { row, _ ->
        RecentVerdict(row.uuid("id"), row.getLong("public_code"), row.getString("nahuatl_text"),
            row.getString("spanish_text"), row.getString("variant_code"), row.getInt("number"),
            Verdict.valueOf(row.getString("verdict")), ReviewResult.valueOf(row.getString("result")),
            row.instant("decided_at"), row.getString("specialist_name"))
    }.list()

    private fun ResultSet.item() = ReviewItem(
        Contribution(
            uuid("id"), getLong("public_code"), uuid("contributor_id"), getString("contributor_name"),
            ContributionKind.valueOf(getString("kind")), getString("nahuatl_text"), getString("spanish_text"),
            TranslationState.valueOf(getString("translation_state")), getString("known_word"), getString("known_word_meaning"),
            getString("category_code"), getString("variant_code"), getString("notes"), optionalInstant("recorded_at"),
            instant("created_at"), SentState.valueOf(getString("sent_state")), optionalInstant("submitted_at"), getInt("version"),
        ),
        Summary(ReviewResult.valueOf(getString("result")), getInt("reviewed_takes"), getInt("correct_takes"),
            optionalInstant("completed_at"), getObject("completed_by", UUID::class.java)),
        emptyList(),
    )

    private fun ResultSet.reviewedTake(): ReviewedTake {
        val decision = getString("verdict")?.let {
            Decision(Verdict.valueOf(it), getString("reason_category")?.let(ReasonCategory::valueOf),
                getString("reason"), Specialist(uuid("decided_by"), getString("decision_name")), instant("decided_at"))
        }
        val correction = optionalInstant("requested_at")?.let {
            Correction(strings("checks").map(CorrectionCheck::valueOf), getString("observations"),
                Specialist(uuid("requested_by"), getString("request_name")), it)
        }
        return ReviewedTake(Take(getInt("number"), TakeStyle.valueOf(getString("style")), getLong("duration_ms"),
            getDouble("peak_dbfs"), getBoolean("clipped"), instant("uploaded_at")), decision, correction)
    }

    private fun ResultSet.uuid(column: String): UUID = requireNotNull(getObject(column, UUID::class.java))
    private fun ResultSet.optionalInstant(column: String) = getObject(column, OffsetDateTime::class.java)?.toInstant()
    private fun ResultSet.instant(column: String) = requireNotNull(optionalInstant(column))
    private fun ResultSet.strings(column: String): List<String> {
        val array = requireNotNull(getArray(column))
        return try { (array.array as Array<*>).map { it.toString() } } finally { array.free() }
    }

    private companion object {
        const val ASSIGNED = """EXISTS (SELECT 1 FROM review_service.assignments a
            WHERE a.contributor_id = c.contributor_id AND a.specialist_id = :assignedSpecialist)"""
        const val VISIBLE = "c.sent_state <> 'DELETED'"
        const val RESULT = "COALESCE(r.result, CASE WHEN c.sent_state = 'SENT' THEN 'PENDING' ELSE 'NOT_SENT' END)"
        const val RECORDS = """
            FROM review_service.contributions c
            JOIN review_service.contributors u ON u.id = c.contributor_id
            LEFT JOIN review_service.review_results r ON r.contribution_id = c.id
        """
        const val ITEM_COLUMNS = """
            SELECT c.*, u.name AS contributor_name, $RESULT AS result,
                   r.reviewed_takes, r.correct_takes, r.completed_at, r.completed_by
        """

        fun fold(expression: String) = """regexp_replace(lower(normalize($expression, NFD)), U&'[\0300-\036f]', '', 'g')"""
        fun matchesText(expression: String) = "strpos(${fold(expression)}, ${fold("CAST(:query AS text)")}) > 0"
        fun code(expression: String) = "'REG-' || lpad($expression::text, greatest(6, length($expression::text)), '0')"
    }
}
