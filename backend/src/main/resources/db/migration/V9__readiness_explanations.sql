CREATE TABLE explanation_cache (
    snapshot_id bigint PRIMARY KEY REFERENCES readiness_snapshot(id) ON DELETE CASCADE,
    -- 先占位，调用失败或者进程中断时使用快照中的规则原文。
    summary varchar(100)
);

CREATE TABLE explanation_usage (
    date date PRIMARY KEY,
    calls integer NOT NULL CHECK (calls > 0)
);
