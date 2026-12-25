-- 保留原主键，已有样本默认有效，重新上传时原位恢复。
ALTER TABLE heart_rate_sample ADD COLUMN deleted_at timestamptz;
