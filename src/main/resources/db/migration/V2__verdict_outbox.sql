CREATE TABLE review_service.outbox (
    seq BIGSERIAL PRIMARY KEY,
    event_id UUID NOT NULL UNIQUE,
    type TEXT NOT NULL,
    aggregate_id UUID NOT NULL,
    payload JSONB NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    published_at TIMESTAMPTZ
);

CREATE INDEX outbox_unpublished_seq ON review_service.outbox (seq) WHERE published_at IS NULL;
CREATE UNIQUE INDEX outbox_review_closed_once
    ON review_service.outbox (aggregate_id, (payload->>'result')) WHERE type = 'ReviewClosed';
