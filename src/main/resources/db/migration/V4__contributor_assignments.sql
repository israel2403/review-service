-- Assignments can arrive before the contributor's first recording.
CREATE TABLE review_service.assignments (
    contributor_id UUID PRIMARY KEY,
    specialist_id UUID,
    assignment_version INT NOT NULL CHECK (assignment_version >= 0),
    updated_at TIMESTAMPTZ NOT NULL
);

CREATE INDEX assignments_specialist ON review_service.assignments(specialist_id, contributor_id)
    WHERE specialist_id IS NOT NULL;
