package dev.vorosilov.foliasafeauction.core.support;

import dev.vorosilov.foliasafeauction.core.db.Database;
import dev.vorosilov.foliasafeauction.core.db.DbConfig;
import dev.vorosilov.foliasafeauction.core.db.Migrator;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.concurrent.atomic.AtomicInteger;
import org.testcontainers.mariadb.MariaDBContainer;

/**
 * One real MariaDB 11.8 container per test JVM (started on first use, removed by Testcontainers' reaper at JVM
 * exit). Each test gets its own empty database inside it, so tests stay isolated without paying for a container
 * restart.
 */
public final class TestDatabase {

    private static final MariaDBContainer CONTAINER = new MariaDBContainer("mariadb:11.8");
    private static final AtomicInteger SEQUENCE = new AtomicInteger();

    static {
        CONTAINER.start();
    }

    private TestDatabase() {
    }

    /** An open pool on a brand-new database that is NOT migrated yet. */
    public static Database blank(int poolSize) {
        String name = "t" + SEQUENCE.incrementAndGet() + "_" + System.nanoTime();
        String adminUrl = "jdbc:mariadb://" + CONTAINER.getHost() + ":" + CONTAINER.getMappedPort(3306) + "/";
        try (Connection c = DriverManager.getConnection(adminUrl, "root", CONTAINER.getPassword());
             Statement st = c.createStatement()) {
            st.execute("CREATE DATABASE `" + name + "` CHARACTER SET utf8mb4 COLLATE utf8mb4_bin");
        } catch (SQLException e) {
            throw new IllegalStateException("cannot create test database", e);
        }
        return Database.open(DbConfig.of(CONTAINER.getHost(), CONTAINER.getMappedPort(3306), name,
                "root", CONTAINER.getPassword(), poolSize));
    }

    public static Database migrated(int poolSize) {
        Database database = blank(poolSize);
        new Migrator(database).migrate();
        return database;
    }
}
