package com.healthapp.sync;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.healthapp.sync.SyncBatch.Scope;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.UUID;

@Service
class SyncService {

    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final SyncRecords records;

    SyncService(JdbcTemplate jdbc, ObjectMapper json, SyncRecords records) {
        this.jdbc = jdbc;
        this.json = json;
        this.records = records;
    }

    record Result(String status, boolean duplicate, int inserted, int updated, int deleted,
                  int skipped, JsonNode scopeResults, Instant serverTime) {}
    static class BatchConflict extends RuntimeException {}

    private record Window(long revision, Instant until) {}

    @Transactional
    public Result upload(long user, UUID id, String hash, JsonNode body) {
        // 同一批次的并发请求等待首个事务提交或回滚，PROCESSING 不会单独提交。
        if (jdbc.update("""
                INSERT INTO sync_batch (batch_id, user_id, payload_hash, status)
                VALUES (?, ?, ?, 'PROCESSING') ON CONFLICT (batch_id) DO NOTHING
                """, id, user, hash) == 0) {
            return replay(user, id, hash);
        }

        SyncBatch batch = SyncBatch.parse(body);
        // 同一用户的上传串行执行，覆盖尚无窗口行的首次写入，也避免多范围逆序加锁。
        jdbc.queryForObject("SELECT id FROM sys_user WHERE id = ? FOR NO KEY UPDATE", Long.class, user);
        var results = json.createArrayNode();
        var applied = new ArrayList<Scope>();
        int inserted = 0, updated = 0, skipped = 0;
        for (Scope scope : batch.scopes()) {
            Window window = currentWindow(user, batch.source(), scope);
            var result = results.addObject().put("date", scope.date().toString()).put("metric", scope.metric());
            boolean complete = scope.readStatus().equals("SUCCESS");
            if (complete && scope.baseRevision() == window.revision()) {
                int existing = records.upsert(user, batch.source(), scope);
                inserted += scope.records().size() - existing;
                updated += existing;
                window = advanceWindow(user, batch.source(), scope);
                result.put("status", "APPLIED");
                applied.add(scope);
            } else {
                result.put("status", "SKIPPED").put("code", complete ? "REVISION_CONFLICT" : scope.readStatus());
                skipped += scope.records().size();
            }
            result.put("revision", window.revision());
            result.put("dataUntil", window.until() == null ? null :
                    DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(window.until().atZone(SyncBatch.ZONE)));
        }

        // 先完成所有 UPSERT，睡眠结束时间跨日修正时，旧日期的差集不会把迁移的记录计作删除。
        int deleted = 0;
        for (Scope scope : applied) {
            deleted += records.softDeleteMissing(user, batch.source(), scope);
        }
        String status = applied.size() == results.size() ? "SUCCESS" : applied.isEmpty() ? "FAILED" : "PARTIAL";
        jdbc.update("""
                UPDATE sync_batch SET status = ?, inserted = ?, updated = ?, deleted = ?, skipped = ?, scope_results = ?::jsonb
                WHERE batch_id = ? AND user_id = ?
                """, status, inserted, updated, deleted, skipped, results.toString(), id, user);
        return new Result(status, false, inserted, updated, deleted, skipped, results, Instant.now());
    }

    private Result replay(long user, UUID id, String hash) {
        var previous = jdbc.query("""
                SELECT status, inserted, updated, deleted, skipped, scope_results
                FROM sync_batch WHERE batch_id = ? AND user_id = ? AND payload_hash = ?
                """, (rs, row) -> {
            try {
                return new Result(rs.getString("status"), true, rs.getInt("inserted"), rs.getInt("updated"),
                        rs.getInt("deleted"), rs.getInt("skipped"), json.readTree(rs.getString("scope_results")),
                        Instant.now());
            } catch (JsonProcessingException invalidStoredResult) {
                throw new IllegalStateException(invalidStoredResult);
            }
        }, id, user, hash);
        if (previous.isEmpty()) {
            throw new BatchConflict();
        }
        return previous.getFirst();
    }

    private Window currentWindow(long user, String source, Scope scope) {
        var windows = jdbc.query("""
                SELECT revision, data_until FROM sync_window
                WHERE user_id = ? AND date = ? AND metric = ? AND source = ?
                """, (rs, row) -> {
            OffsetDateTime until = rs.getObject("data_until", OffsetDateTime.class);
            return new Window(rs.getLong("revision"), until == null ? null : until.toInstant());
        }, user, scope.date(), scope.metric(), source);
        return windows.isEmpty() ? new Window(0, null) : windows.getFirst();
    }

    private Window advanceWindow(long user, String source, Scope scope) {
        long revision = jdbc.queryForObject("""
                INSERT INTO sync_window (user_id, date, metric, source, revision, data_until)
                VALUES (?, ?, ?, ?, 1, ?)
                ON CONFLICT (user_id, date, metric, source) DO UPDATE
                SET revision = sync_window.revision + 1, data_until = EXCLUDED.data_until
                RETURNING revision
                """, Long.class, user, scope.date(), scope.metric(), source, scope.dataUntil().atOffset(ZoneOffset.UTC));
        return new Window(revision, scope.dataUntil());
    }
}
