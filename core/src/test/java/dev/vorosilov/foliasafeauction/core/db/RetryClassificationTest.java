package dev.vorosilov.foliasafeauction.core.db;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.SQLException;
import org.junit.jupiter.api.Test;

/** Which errors make {@link Database#inTransaction} run the body again. */
class RetryClassificationTest {

    @Test
    void deadlockAndLockWaitTimeoutAreRetried() {
        assertTrue(Database.isRetryable(new SQLException("deadlock", "40001", 1213)));
        assertTrue(Database.isRetryable(new SQLException("lock wait timeout", "HY000", 1205)));
        assertTrue(Database.isRetryable(new SQLException("wrapped", new SQLException("serialization", "40001", 0))));
    }

    @Test
    void everythingElseFailsFast() {
        assertFalse(Database.isRetryable(new SQLException("duplicate key", "23000", 1062)));
        assertFalse(Database.isRetryable(new SQLException("connection lost", "08S01", 1927)));
    }
}
