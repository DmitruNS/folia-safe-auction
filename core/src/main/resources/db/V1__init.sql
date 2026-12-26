CREATE TABLE IF NOT EXISTS accounts (
    player  CHAR(36) NOT NULL,
    balance BIGINT   NOT NULL DEFAULT 0,
    PRIMARY KEY (player),
    CONSTRAINT chk_accounts_balance CHECK (balance >= 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE IF NOT EXISTS listings (
    id         CHAR(36)   NOT NULL,
    seller     CHAR(36)   NOT NULL,
    item       MEDIUMBLOB NOT NULL,
    price      BIGINT     NOT NULL,
    status     ENUM('ACTIVE','SOLD','CANCELLED','EXPIRED') NOT NULL DEFAULT 'ACTIVE',
    buyer      CHAR(36)   NULL,
    created_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    expires_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    closed_at  TIMESTAMP(3) NULL DEFAULT NULL,
    PRIMARY KEY (id),
    INDEX idx_listings_status_expires (status, expires_at),
    INDEX idx_listings_seller (seller),
    CONSTRAINT chk_listings_price CHECK (price > 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE IF NOT EXISTS ledger (
    id         BIGINT      NOT NULL AUTO_INCREMENT,
    tx_ref     CHAR(36)    NOT NULL,
    kind       VARCHAR(16) NOT NULL,
    payer      CHAR(36)    NULL,
    payee      CHAR(36)    NULL,
    amount     BIGINT      NOT NULL,
    listing_id CHAR(36)    NULL,
    created_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    INDEX idx_ledger_tx_ref (tx_ref),
    INDEX idx_ledger_listing (listing_id),
    CONSTRAINT chk_ledger_amount CHECK (amount > 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE IF NOT EXISTS deliveries (
    id           CHAR(36)   NOT NULL,
    player       CHAR(36)   NOT NULL,
    listing_id   CHAR(36)   NOT NULL,
    reason       ENUM('PURCHASE','RETURN') NOT NULL,
    item         MEDIUMBLOB NOT NULL,
    created_at   TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    delivered_at TIMESTAMP(3) NULL DEFAULT NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uq_deliveries_listing_reason (listing_id, reason),
    INDEX idx_deliveries_player_pending (player, delivered_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
