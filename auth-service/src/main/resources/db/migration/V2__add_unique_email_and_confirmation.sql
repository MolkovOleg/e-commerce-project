-- Очистка возможных локальных дубликатов email перед добавлением UNIQUE
DELETE
FROM users a USING users b
WHERE a.created_at > b.created_at
  AND a.email = b.email;

DELETE
FROM users a USING users b
WHERE a.id > b.id
  AND a.email = b.email;

DROP INDEX IF EXISTS idx_users_email;

-- Настоящий UNIQUE constraint в базе данных
ALTER TABLE users
    ADD CONSTRAINT uk_users_email UNIQUE (email);

-- Поле для токена подтверждения email
ALTER TABLE users
    ADD COLUMN IF NOT EXISTS confirmation_token VARCHAR(128);

CREATE INDEX IF NOT EXISTS idx_users_confirmation_token
    ON users (confirmation_token)
    WHERE confirmation_token IS NOT NULL;

-- Меняем значение по умолчанию для новых пользователей со статуса ACTIVE на PENDING
ALTER TABLE users
    ALTER COLUMN status SET DEFAULT 'PENDING';