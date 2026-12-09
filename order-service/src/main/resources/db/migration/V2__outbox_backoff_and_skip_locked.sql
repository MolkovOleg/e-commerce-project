-- После времени следующей попытки отправки для экспоненциального бэкоффа
ALTER TABLE outbox_messages
    ADD COLUMN IF NOT EXISTS next_retry_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP;

-- Перестраиваем частичный индекс под выборку с учетом next_retry_at
DROP INDEX IF EXISTS idx_outbox_pending_created_at;
CREATE INDEX idx_outbox_pending_retry
    ON outbox_messages (next_retry_at ASC, created_at ASC)
    WHERE status = 'PENDING';