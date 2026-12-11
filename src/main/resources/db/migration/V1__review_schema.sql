CREATE TABLE review_service.contributors (
  id UUID PRIMARY KEY,
  name TEXT,
  updated_at TIMESTAMPTZ NOT NULL
);

CREATE TABLE review_service.contributions (
  id UUID PRIMARY KEY,
  public_code BIGINT NOT NULL,
  contributor_id UUID NOT NULL REFERENCES review_service.contributors(id),
  kind TEXT NOT NULL CHECK (kind IN ('WORD', 'PHRASE')),
  nahuatl_text TEXT NOT NULL,
  spanish_text TEXT,
  translation_state TEXT NOT NULL CHECK (translation_state IN ('COMPLETE', 'PARTIAL', 'PENDING')),
  known_word TEXT,
  known_word_meaning TEXT,
  category_code TEXT NOT NULL,
  variant_code TEXT NOT NULL,
  notes TEXT,
  recorded_at TIMESTAMPTZ,
  created_at TIMESTAMPTZ NOT NULL,
  sent_state TEXT NOT NULL CHECK (sent_state IN ('NOT_SENT', 'SENT', 'DELETED')),
  submitted_at TIMESTAMPTZ,
  version INT NOT NULL DEFAULT 0 CHECK (version >= 0)
);

CREATE TABLE review_service.takes (
  contribution_id UUID NOT NULL REFERENCES review_service.contributions(id),
  number SMALLINT NOT NULL CHECK (number BETWEEN 1 AND 3),
  style TEXT NOT NULL CHECK (style IN ('NORMAL', 'SLOWER', 'EXPRESSIVE')),
  duration_ms BIGINT NOT NULL,
  peak_dbfs DOUBLE PRECISION NOT NULL,
  clipped BOOLEAN NOT NULL,
  uploaded_at TIMESTAMPTZ NOT NULL,
  PRIMARY KEY (contribution_id, number)
);

CREATE TABLE review_service.take_verdicts (
  contribution_id UUID NOT NULL,
  number SMALLINT NOT NULL,
  verdict TEXT NOT NULL CHECK (verdict IN ('CORRECT', 'INCORRECT')),
  reason_category TEXT CHECK (reason_category IN ('AUDIO_NOT_VERIFIABLE', 'LINGUISTIC_INCONSISTENCY', 'DUPLICATE', 'OTHER')),
  reason TEXT,
  specialist_id UUID NOT NULL,
  specialist_name TEXT,
  decided_at TIMESTAMPTZ NOT NULL,
  PRIMARY KEY (contribution_id, number),
  FOREIGN KEY (contribution_id, number) REFERENCES review_service.takes(contribution_id, number),
  CHECK ((verdict = 'INCORRECT' AND reason_category IS NOT NULL) OR
         (verdict = 'CORRECT' AND reason_category IS NULL AND reason IS NULL))
);

CREATE TABLE review_service.correction_requests (
  contribution_id UUID NOT NULL,
  number SMALLINT NOT NULL,
  checks TEXT[] NOT NULL,
  observations TEXT,
  specialist_id UUID NOT NULL,
  specialist_name TEXT,
  requested_at TIMESTAMPTZ NOT NULL,
  PRIMARY KEY (contribution_id, number),
  FOREIGN KEY (contribution_id, number) REFERENCES review_service.take_verdicts(contribution_id, number)
);

CREATE TABLE review_service.review_results (
  contribution_id UUID PRIMARY KEY REFERENCES review_service.contributions(id),
  result TEXT NOT NULL CHECK (result IN ('NOT_SENT', 'PENDING', 'IN_REVIEW', 'COMPLETE', 'PARTIAL', 'INCORRECT', 'CORRECTION_REQUESTED')),
  reviewed_takes SMALLINT NOT NULL CHECK (reviewed_takes BETWEEN 0 AND 3),
  correct_takes SMALLINT NOT NULL CHECK (correct_takes BETWEEN 0 AND reviewed_takes),
  completed_at TIMESTAMPTZ,
  completed_by UUID
);

CREATE TABLE review_service.processed_events (
  event_id UUID PRIMARY KEY,
  processed_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE review_service.feed_cursor (
  source TEXT PRIMARY KEY,
  last_seq BIGINT NOT NULL CHECK (last_seq >= 0)
);

INSERT INTO review_service.feed_cursor (source, last_seq) VALUES ('recording', 0);

CREATE TABLE review_service.goal_settings (
  kind TEXT PRIMARY KEY CHECK (kind IN ('WORD', 'PHRASE')),
  daily_target INT NOT NULL CHECK (daily_target > 0)
);

INSERT INTO review_service.goal_settings (kind, daily_target) VALUES ('WORD', 5), ('PHRASE', 3);

CREATE INDEX contributions_contributor ON review_service.contributions(contributor_id) WHERE sent_state <> 'DELETED';
CREATE INDEX review_results_completion ON review_service.review_results(completed_by, completed_at) WHERE completed_at IS NOT NULL;
CREATE INDEX take_verdicts_recent ON review_service.take_verdicts(decided_at DESC);
