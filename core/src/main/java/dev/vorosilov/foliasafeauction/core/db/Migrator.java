package dev.vorosilov.foliasafeauction.core.db;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

/**
 * Versioned schema migration. Applied versions are recorded in {@code schema_version}. A MariaDB named lock
 * serialises concurrent starts of several servers sharing one database.
 */
public final class Migrator {

    /** Migration scripts shipped in the jar, in order. Version = position + 1. */
    private static final List<String> SCRIPTS = List.of("db/V1__init.sql", "db/V2__delivery_attempt.sql");
    private static final String LOCK_NAME = "folia_safe_auction_migrate";

    private final Database database;

    public Migrator(Database database) {
        this.database = database;
    }

    /** Applies every pending migration and returns the schema version afterwards. */
    public int migrate() {
        return database.withConnection("migrate", c -> {
            try (PreparedStatement ps = c.prepareStatement("SELECT GET_LOCK(?, 60)")) {
                ps.setString(1, LOCK_NAME);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next() || rs.getInt(1) != 1) {
                        throw new SQLException("could not obtain migration lock");
                    }
                }
            }
            try {
                return applyPending(c);
            } finally {
                try (PreparedStatement ps = c.prepareStatement("SELECT RELEASE_LOCK(?)")) {
                    ps.setString(1, LOCK_NAME);
                    ps.executeQuery().close();
                }
            }
        });
    }

    private static int applyPending(Connection c) throws SQLException {
        try (Statement st = c.createStatement()) {
            st.execute("CREATE TABLE IF NOT EXISTS schema_version ("
                    + "version INT NOT NULL, applied_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3), "
                    + "PRIMARY KEY (version)) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4");
        }
        int current = currentVersion(c);
        for (int version = current + 1; version <= SCRIPTS.size(); version++) {
            for (String statement : statements(SCRIPTS.get(version - 1))) {
                try (Statement st = c.createStatement()) {
                    st.execute(statement);
                }
            }
            try (PreparedStatement ps = c.prepareStatement("INSERT INTO schema_version (version) VALUES (?)")) {
                ps.setInt(1, version);
                ps.executeUpdate();
            }
            current = version;
        }
        return current;
    }

    private static int currentVersion(Connection c) throws SQLException {
        try (Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT COALESCE(MAX(version), 0) FROM schema_version")) {
            rs.next();
            return rs.getInt(1);
        }
    }

    static List<String> statements(String resource) {
        try (InputStream in = Migrator.class.getClassLoader().getResourceAsStream(resource)) {
            if (in == null) {
                throw new IllegalStateException("missing migration resource " + resource);
            }
            String sql = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            List<String> result = new ArrayList<>();
            for (String part : sql.split(";\\s*\\R")) {
                String trimmed = part.strip();
                if (trimmed.endsWith(";")) {
                    trimmed = trimmed.substring(0, trimmed.length() - 1);
                }
                if (!trimmed.isEmpty()) {
                    result.add(trimmed);
                }
            }
            return result;
        } catch (IOException e) {
            throw new IllegalStateException("cannot read migration " + resource, e);
        }
    }
}
