-- Сохраняем email владельца на самом заказе, чтобы менеджерские методы отправлялись тоже владельцу заказа
ALTER TABLE orders
    ADD COLUMN IF NOT EXISTS user_email VARCHAR(255) NOT NULL DEFAULT '';