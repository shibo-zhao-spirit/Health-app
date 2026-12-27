CREATE TABLE daily_checkin (
    user_id       bigint NOT NULL REFERENCES sys_user (id),
    date          date NOT NULL,
    fatigue       smallint NOT NULL CHECK (fatigue BETWEEN 1 AND 5),
    sore_parts    text[] NOT NULL CHECK (
        cardinality(sore_parts) > 0 AND sore_parts <@ ARRAY['push','pull','legs','abs','none']
        AND (NOT ('none' = ANY(sore_parts)) OR cardinality(sore_parts) = 1)
    ),
    soreness      smallint NOT NULL CHECK (soreness BETWEEN 1 AND 5),
    sleep_quality smallint NOT NULL CHECK (sleep_quality BETWEEN 1 AND 5),
    notes         text CHECK (length(notes) <= 1000),
    PRIMARY KEY (user_id, date)
);

CREATE TABLE readiness_snapshot (
    id             bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    user_id        bigint NOT NULL REFERENCES sys_user (id),
    date           date NOT NULL,
    score          smallint CHECK (score BETWEEN 0 AND 100),
    tier           text NOT NULL CHECK (tier IN ('NORMAL','REDUCE','REST','UNKNOWN')),
    confidence     text NOT NULL CHECK (confidence IN ('HIGH','MEDIUM','LOW')),
    dimensions     jsonb NOT NULL CHECK (jsonb_typeof(dimensions) = 'object'),
    missing        jsonb NOT NULL CHECK (jsonb_typeof(missing) = 'array'),
    hard_rules     jsonb NOT NULL CHECK (jsonb_typeof(hard_rules) = 'array'),
    suggestion     text,
    rule_version   text NOT NULL,
    input_until    timestamptz NOT NULL,
    generated_at   timestamptz NOT NULL DEFAULT clock_timestamp(),
    CHECK ((tier = 'UNKNOWN') = (score IS NULL))
);

CREATE INDEX idx_readiness_history ON readiness_snapshot (user_id, date DESC, id DESC);
