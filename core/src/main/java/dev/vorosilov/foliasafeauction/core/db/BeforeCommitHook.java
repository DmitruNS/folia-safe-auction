package dev.vorosilov.foliasafeauction.core.db;

import java.sql.Connection;
import java.sql.SQLException;

/**
 * Fault-injection point invoked right before COMMIT. It exists so tests can kill the connection at the exact
 * moment a server crash would hit. Production code never installs one.
 */
@FunctionalInterface
public interface BeforeCommitHook {
    void beforeCommit(String transactionName, Connection connection) throws SQLException;
}
