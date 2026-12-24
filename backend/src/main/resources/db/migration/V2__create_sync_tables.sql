CREATE TABLE sync_batch (
    batch_id       uuid PRIMARY KEY,
    user_id        bigint NOT NULL REFERENCES sys_user (id),
    payload_hash   text NOT NULL CHECK (payload_hash ~ '^[0-9a-f]{64}$'),
    status         text NOT NULL CHECK (status IN ('PROCESSING', 'SUCCESS', 'PARTIAL', 'FAILED')),
    inserted       integer NOT NULL DEFAULT 0 CHECK (inserted >= 0),
    updated        integer NOT NULL DEFAULT 0 CHECK (updated >= 0),
    deleted        integer NOT NULL DEFAULT 0 CHECK (deleted >= 0),
    skipped        integer NOT NULL DEFAULT 0 CHECK (skipped >= 0),
    -- 用原批次的结果答复重试，避免返回后续批次的新版本号。
    scope_results  jsonb NOT NULL DEFAULT '[]' CHECK (jsonb_typeof(scope_results) = 'array'),
    created_at     timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE INDEX idx_sync_batch_user_created ON sync_batch (user_id, created_at);

CREATE TABLE sync_window (
    user_id     bigint NOT NULL REFERENCES sys_user (id),
    date        date NOT NULL,
    -- 后两项为独立的明细记录范围，不属于日指标类型。
    metric      text NOT NULL CHECK (metric IN (
        'steps', 'distance', 'active_kcal', 'total_kcal', 'hr_avg', 'hr_max',
        'sleep_session', 'heart_rate_sample'
    )),
    source      text NOT NULL CHECK (btrim(source) <> ''),
    revision    bigint NOT NULL DEFAULT 0 CHECK (revision >= 0),
    data_until  timestamptz,
    updated_at  timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (user_id, date, metric, source)
);

CREATE FUNCTION set_sync_window_updated_at() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    NEW.updated_at := statement_timestamp();
    RETURN NEW;
END;
$$;

CREATE TRIGGER sync_window_updated_at
    BEFORE UPDATE ON sync_window
    FOR EACH ROW EXECUTE FUNCTION set_sync_window_updated_at();

-- 软删除保留原主键，同一条记录重新出现时可原位恢复。
CREATE TABLE health_daily_metric (
    user_id      bigint NOT NULL REFERENCES sys_user (id),
    date         date NOT NULL,
    metric_type  text NOT NULL,
    source       text NOT NULL CHECK (btrim(source) <> ''),
    value        numeric NOT NULL CHECK (value >= 0 AND value < 'Infinity'::numeric),
    unit         text NOT NULL,
    deleted_at   timestamptz,
    PRIMARY KEY (user_id, date, metric_type, source),
    CONSTRAINT daily_metric_type_unit CHECK (
        (metric_type = 'steps' AND unit = 'count' AND value = trunc(value)) OR
        (metric_type = 'distance' AND unit = 'm') OR
        (metric_type IN ('active_kcal', 'total_kcal') AND unit = 'kcal') OR
        (metric_type IN ('hr_avg', 'hr_max') AND unit = 'bpm')
    )
);

CREATE TABLE sleep_session (
    user_id        bigint NOT NULL REFERENCES sys_user (id),
    source         text NOT NULL CHECK (btrim(source) <> ''),
    record_key     text NOT NULL CHECK (btrim(record_key) <> ''),
    start_at       timestamptz NOT NULL,
    end_at         timestamptz NOT NULL,
    -- 阶段未上报时保留 NULL，显式的 0 秒仍然是有效观测。
    awake_seconds  integer CHECK (awake_seconds >= 0),
    light_seconds  integer CHECK (light_seconds >= 0),
    deep_seconds   integer CHECK (deep_seconds >= 0),
    rem_seconds    integer CHECK (rem_seconds >= 0),
    deleted_at     timestamptz,
    PRIMARY KEY (user_id, source, record_key),
    CHECK (end_at > start_at)
);

CREATE INDEX idx_sleep_session_active_end ON sleep_session (user_id, source, end_at)
    WHERE deleted_at IS NULL;

CREATE TABLE heart_rate_sample (
    user_id    bigint NOT NULL REFERENCES sys_user (id),
    source     text NOT NULL CHECK (btrim(source) <> ''),
    sample_at  timestamptz NOT NULL,
    bpm        integer NOT NULL CHECK (bpm > 0),
    PRIMARY KEY (user_id, source, sample_at)
);
