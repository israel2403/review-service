-- Freeze the source rows while taking the baseline. Flyway applies this once,
-- and live writes commit the review change and its outbox row together. If V2
-- has already served traffic, keep those events (even published ones) and only
-- fill missing verdicts/corrections by take and closures by result.
LOCK TABLE review_service.take_verdicts, review_service.correction_requests,
    review_service.review_results, review_service.contributions IN SHARE MODE;
LOCK TABLE review_service.outbox IN SHARE ROW EXCLUSIVE MODE;

WITH history AS (
    SELECT v.contribution_id, v.number AS take_number, 1 AS event_order,
        'TakeVerdictGiven' AS type, v.decided_at AS created_at, 'decidedAt' AS timestamp_key,
        jsonb_build_object('takeNumber', v.number, 'verdict', v.verdict, 'specialistId', v.specialist_id)
            || CASE WHEN v.reason_category IS NULL THEN '{}'::jsonb
                    ELSE jsonb_build_object('reasonCode', v.reason_category) END
            || CASE WHEN v.reason IS NULL THEN '{}'::jsonb
                    ELSE jsonb_build_object('note', v.reason) END AS fields
    FROM review_service.take_verdicts v

    UNION ALL

    -- A recorded correction remains current for an active contribution: the
    -- application allows one request per incorrect take and never clears it.
    SELECT r.contribution_id, r.number, 2,
        'CorrectionRequested', r.requested_at, 'requestedAt',
        jsonb_build_object('takeNumber', r.number, 'specialistId', r.specialist_id, 'reason',
            jsonb_build_object('checks', r.checks)
                || CASE WHEN r.observations IS NULL THEN '{}'::jsonb
                        ELSE jsonb_build_object('observations', r.observations) END)
    FROM review_service.correction_requests r
    JOIN review_service.contributions c ON c.id = r.contribution_id
    WHERE c.sent_state = 'SENT'

    UNION ALL

    SELECT r.contribution_id, 0, 3, 'ReviewClosed', r.completed_at, 'closedAt',
        jsonb_build_object('result', r.result, 'correctTakes', r.correct_takes,
            'incorrectTakes', r.reviewed_takes - r.correct_takes)
    FROM review_service.review_results r
    WHERE r.completed_at IS NOT NULL AND r.reviewed_takes = 3
), missing AS (
    SELECT h.*, c.contributor_id, h.created_at AT TIME ZONE 'UTC' AS utc_time
    FROM history h
    JOIN review_service.contributions c ON c.id = h.contribution_id
    WHERE NOT EXISTS (
        SELECT 1 FROM review_service.outbox o
        WHERE o.aggregate_id = h.contribution_id AND o.type = h.type
            AND CASE WHEN h.type = 'ReviewClosed' THEN o.payload->>'result' = h.fields->>'result'
                     ELSE o.payload->>'takeNumber' = h.take_number::text END
    )
)
INSERT INTO review_service.outbox (event_id, type, aggregate_id, payload, created_at)
SELECT gen_random_uuid(), type, contribution_id,
    jsonb_build_object('contributionId', contribution_id, 'contributorId', contributor_id)
        || fields
        -- Instant.toString() emits UTC and zero, three or six fractional digits
        -- for PostgreSQL's microsecond precision.
        || jsonb_build_object(timestamp_key, to_char(utc_time, 'YYYY-MM-DD"T"HH24:MI:SS')
            || CASE
                WHEN to_char(utc_time, 'US') = '000000' THEN ''
                WHEN right(to_char(utc_time, 'US'), 3) = '000' THEN '.' || to_char(utc_time, 'MS')
                ELSE '.' || to_char(utc_time, 'US')
            END || 'Z'),
    created_at
FROM missing
-- The relay reads by sequence. At the same instant, publish decisions before
-- corrections and closures, with stable ordering across contributions and takes.
ORDER BY created_at, event_order, contribution_id, take_number;
