package dev.vorosilov.foliasafeauction.core.db;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.locks.LockSupport;
import java.util.concurrent.TimeUnit;
import org.mariadb.jdbc.MariaDbDataSource;

/**
 * Connection pool plus the single place where transactions are run.
 *
 * <p>Every money or item operation goes through {@link #inTransaction}: READ COMMITTED, explicit COMMIT or
 * ROLLBACK, and a bounded retry with jitter when InnoDB picks the transaction as a deadlock victim or a lock
 * wait times out. Calls block, so they must never run on a Folia region thread.
 */
public final class Database implements AutoCloseable {

    static final int MAX_ATTEMPTS = 6;
    private static final int DEADLOCK = 1213;
    private static final int LOCK_WAIT_TIMEOUT = 1205;
    private static final String SQLSTATE_SERIALIZATION = "40001";

    private final HikariDataSource pool;
    private volatile BeforeCommitHook beforeCommitHook;

    private Database(HikariDataSource pool) {
        this.pool = pool;
    }

    public static Database open(DbConfig config) {
        try {
            MariaDbDataSource source = new MariaDbDataSource(config.jdbcUrl());
            source.setUser(config.user());
            source.setPassword(config.password());

            HikariConfig hikari = new HikariConfig();
            hikari.setPoolName("folia-safe-auction");
            hikari.setDataSource(source);
            hikari.setMaximumPoolSize(config.poolSize());
            hikari.setMinimumIdle(Math.min(2, config.poolSize()));
            hikari.setConnectionTimeout(10_000);
            hikari.setAutoCommit(true);
            hikari.setTransactionIsolation("TRANSACTION_READ_COMMITTED");
            return new Database(new HikariDataSource(hikari));
        } catch (SQLException e) {
            throw new StorageException("cannot open database pool", e);
        }
    }

    /** Test-only fault injection, see {@link BeforeCommitHook}. Pass {@code null} to remove. */
    public void setBeforeCommitHook(BeforeCommitHook hook) {
        this.beforeCommitHook = hook;
    }

    /** Runs {@code body} on a pooled connection in autocommit mode (reads, idempotent single statements). */
    public <T> T withConnection(String name, ConnectionBody<T> body) {
        try (Connection c = pool.getConnection()) {
            return body.run(c);
        } catch (SQLException e) {
            throw new StorageException("storage failure in " + name, e);
        }
    }

    @FunctionalInterface
    public interface ConnectionBody<T> {
        T run(Connection connection) throws SQLException;
    }

    /**
     * Runs {@code body} as one atomic transaction. The body decides between commit and rollback through
     * {@link Tx}; any exception rolls back. A deadlock or lock-wait timeout re-runs the whole body on a fresh
     * transaction, up to {@value #MAX_ATTEMPTS} attempts, so bodies must be free of side effects outside the DB.
     */
    public <T> T inTransaction(String name, TxBody<T> body) {
        SQLException last = null;
        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            try {
                return runOnce(name, body);
            } catch (SQLException e) {
                last = e;
                if (!isRetryable(e) || attempt == MAX_ATTEMPTS) {
                    break;
                }
                backoff(attempt);
            }
        }
        throw new StorageException("transaction '" + name + "' failed", last);
    }

    private <T> T runOnce(String name, TxBody<T> body) throws SQLException {
        try (Connection c = pool.getConnection()) {
            c.setAutoCommit(false);
            try {
                Tx<T> outcome = body.run(c);
                if (outcome.commit()) {
                    BeforeCommitHook hook = beforeCommitHook;
                    if (hook != null) {
                        hook.beforeCommit(name, c);
                    }
                    c.commit();
                } else {
                    c.rollback();
                }
                return outcome.value();
            } catch (SQLException | RuntimeException e) {
                rollbackQuietly(c, e);
                throw e;
            } finally {
                restoreAutoCommit(c);
            }
        }
    }

    private static void rollbackQuietly(Connection c, Exception original) {
        try {
            if (!c.isClosed()) {
                c.rollback();
            }
        } catch (SQLException suppressed) {
            original.addSuppressed(suppressed);
        }
    }

    private static void restoreAutoCommit(Connection c) {
        try {
            if (!c.isClosed()) {
                c.setAutoCommit(true);
            }
        } catch (SQLException ignored) {
            // The connection is broken; Hikari evicts it when it is returned to the pool.
        }
    }

    static boolean isRetryable(SQLException e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof SQLException s) {
                if (SQLSTATE_SERIALIZATION.equals(s.getSQLState())
                        || s.getErrorCode() == DEADLOCK
                        || s.getErrorCode() == LOCK_WAIT_TIMEOUT) {
                    return true;
                }
            }
        }
        return false;
    }

    private static void backoff(int attempt) {
        long maxMillis = Math.min(200, 10L << Math.min(attempt, 5));
        long millis = ThreadLocalRandom.current().nextLong(1, maxMillis + 1);
        LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(millis));
    }

    @Override
    public void close() {
        pool.close();
    }
}
