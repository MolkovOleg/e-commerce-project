ALTER TABLE outbox_messages
    ADD COLUMN IF NOT EXISTS traceparent VARCHAR(128);