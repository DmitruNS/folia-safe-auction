package dev.vorosilov.foliasafeauction.core;

import static org.junit.jupiter.api.Assertions.assertEquals;

import dev.vorosilov.foliasafeauction.core.db.Database;
import dev.vorosilov.foliasafeauction.core.db.Migrator;
import dev.vorosilov.foliasafeauction.core.support.Concurrent;
import dev.vorosilov.foliasafeauction.core.support.TestDatabase;
import java.sql.ResultSet;
import java.util.List;
import java.util.concurrent.Callable;
import org.junit.jupiter.api.Test;

class MigratorTest {

    @Test
    void migrationIsVersionedAndIdempotent() {
        try (Database db = TestDatabase.blank(4)) {
            Migrator migrator = new Migrator(db);
            assertEquals(2, migrator.migrate());
            assertEquals(2, migrator.migrate());
            long rows = db.withConnection("count", c -> {
                try (var st = c.createStatement(); ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM schema_version")) {
                    rs.next();
                    return rs.getLong(1);
                }
            });
            assertEquals(2, rows);
            long attemptColumn = db.withConnection("column", c -> {
                try (var st = c.createStatement(); ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM "
                        + "information_schema.columns WHERE table_schema = DATABASE() AND table_name = 'deliveries' "
                        + "AND column_name = 'delivered_attempt' AND is_nullable = 'YES'")) {
                    rs.next();
                    return rs.getLong(1);
                }
            });
            assertEquals(1, attemptColumn, "V2 adds the attempt token next to delivered_at");
        }
    }

    @Test
    void severalServersStartingTogetherMigrateOnce() {
        try (Database db = TestDatabase.blank(8)) {
            List<Callable<Integer>> starts = List.of(
                    () -> new Migrator(db).migrate(), () -> new Migrator(db).migrate(),
                    () -> new Migrator(db).migrate(), () -> new Migrator(db).migrate());
            assertEquals(List.of(2, 2, 2, 2), Concurrent.runTogether(starts));
        }
    }

    @Test
    void schemaIsInnoDbUtf8mb4WithTheDeclaredConstraints() {
        try (Database db = TestDatabase.migrated(2)) {
            String sql = "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema = DATABASE() "
                    + "AND engine = 'InnoDB' AND table_collation LIKE 'utf8mb4%' "
                    + "AND table_name IN ('accounts','listings','ledger','deliveries','schema_version')";
            long tables = db.withConnection("tables", c -> {
                try (var st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
                    rs.next();
                    return rs.getLong(1);
                }
            });
            assertEquals(5, tables);
            long checks = db.withConnection("checks", c -> {
                try (var st = c.createStatement(); ResultSet rs = st.executeQuery(
                        "SELECT COUNT(*) FROM information_schema.check_constraints WHERE constraint_schema = DATABASE()")) {
                    rs.next();
                    return rs.getLong(1);
                }
            });
            assertEquals(3, checks, "balance >= 0, price > 0, ledger amount > 0");
        }
    }
}
