-- The attempt token written with delivered_at. A replayed reset clears only the row that still holds the token of
-- its own failed attempt, never a delivery recorded later by this or another server.
ALTER TABLE deliveries ADD COLUMN IF NOT EXISTS delivered_attempt CHAR(36) NULL DEFAULT NULL AFTER delivered_at;
