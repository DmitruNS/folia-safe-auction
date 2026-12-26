package dev.vorosilov.foliasafeauction.core.selftest;

import dev.vorosilov.foliasafeauction.core.auction.AuctionService;
import dev.vorosilov.foliasafeauction.core.auction.BuyResult;
import dev.vorosilov.foliasafeauction.core.db.Database;
import dev.vorosilov.foliasafeauction.core.db.Tx;
import dev.vorosilov.foliasafeauction.core.money.EconomyService;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;

/**
 * Live-server proof of the purchase guarantee: {@code n} virtual buyers race for one listing through the
 * real services and database, then the outcome is read back from the tables. Uses throwaway UUIDs and removes
 * every row it created.
 */
public final class SelfTest {

    private static final long PRICE = 1_000L;

    public record Report(int buyers, int bought, int gone, int other, long soldRows, long purchaseDeliveries,
                         long purchaseLedgerRows, long buyersDebited, long sellerCredit, long sumBefore,
                         long sumAfter, long elapsedMillis) {

        public boolean ok() {
            return bought == 1 && other == 0 && gone == buyers - 1 && soldRows == 1 && purchaseDeliveries == 1
                    && purchaseLedgerRows == 1 && buyersDebited == 1 && sellerCredit == PRICE
                    && sumBefore == sumAfter;
        }

        public String line() {
            return "selftest buyers=" + buyers + " bought=" + bought + " already_sold=" + gone + " other=" + other
                    + " listings_sold=" + soldRows + " purchase_deliveries=" + purchaseDeliveries
                    + " purchase_ledger_rows=" + purchaseLedgerRows + " buyers_debited=" + buyersDebited
                    + " seller_credit=" + sellerCredit + " sum_before=" + sumBefore + " sum_after=" + sumAfter
                    + " elapsed_ms=" + elapsedMillis + " result=" + (ok() ? "OK" : "FAILED");
        }
    }

    private final Database database;
    private final AuctionService auction;
    private final EconomyService economy;

    public SelfTest(Database database, AuctionService auction, EconomyService economy) {
        this.database = database;
        this.auction = auction;
        this.economy = economy;
    }

    /** Blocking; run it from an async thread and pass an executor backed by the server's async scheduler. */
    public Report run(int buyers, Executor executor) {
        if (buyers < 2 || buyers > 512) {
            throw new IllegalArgumentException("buyers must be within 2..512");
        }
        UUID seller = UUID.randomUUID();
        UUID listing = UUID.randomUUID();
        List<UUID> accounts = new ArrayList<>();
        accounts.add(seller);
        for (int i = 0; i < buyers; i++) {
            accounts.add(UUID.randomUUID());
        }
        try {
            economy.ensureAccount(seller);
            for (UUID buyer : accounts.subList(1, accounts.size())) {
                economy.deposit(buyer, PRICE);
            }
            auction.insertListing(listing, seller, new byte[] {0x53, 0x54}, PRICE, Duration.ofMinutes(5));
            long sumBefore = sum(accounts);

            long started = System.nanoTime();
            List<CompletableFuture<BuyResult>> races = new ArrayList<>();
            for (UUID buyer : accounts.subList(1, accounts.size())) {
                races.add(CompletableFuture.supplyAsync(() -> auction.buy(buyer, listing), executor));
            }
            int bought = 0;
            int gone = 0;
            int other = 0;
            for (CompletableFuture<BuyResult> race : races) {
                try {
                    switch (race.get(60, TimeUnit.SECONDS)) {
                        case BuyResult.Bought b -> bought++;
                        case BuyResult.AlreadySoldOrGone g -> gone++;
                        default -> other++;
                    }
                } catch (Exception e) {
                    other++;
                }
            }
            long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
            return readBack(buyers, bought, gone, other, listing, seller, accounts, sumBefore, elapsed);
        } finally {
            cleanup(listing, accounts);
        }
    }

    private Report readBack(int buyers, int bought, int gone, int other, UUID listing, UUID seller,
                            List<UUID> accounts, long sumBefore, long elapsed) {
        long sold = count("SELECT COUNT(*) FROM listings WHERE id = ? AND status = 'SOLD'", listing);
        long deliveries = count("SELECT COUNT(*) FROM deliveries WHERE listing_id = ? AND reason = 'PURCHASE'", listing);
        long ledger = count("SELECT COUNT(*) FROM ledger WHERE listing_id = ? AND kind = 'PURCHASE'", listing);
        long debited = accounts.subList(1, accounts.size()).stream().filter(a -> economy.balance(a) == 0).count();
        return new Report(buyers, bought, gone, other, sold, deliveries, ledger, debited, economy.balance(seller),
                sumBefore, sum(accounts), elapsed);
    }

    private long sum(List<UUID> accounts) {
        return accounts.stream().mapToLong(economy::balance).sum();
    }

    private long count(String sql, UUID id) {
        return database.withConnection("selftest-count", c -> {
            try (PreparedStatement ps = c.prepareStatement(sql)) {
                ps.setString(1, id.toString());
                try (ResultSet rs = ps.executeQuery()) {
                    rs.next();
                    return rs.getLong(1);
                }
            }
        });
    }

    private void cleanup(UUID listing, List<UUID> accounts) {
        String in = "(" + String.join(",", accounts.stream().map(a -> "?").toList()) + ")";
        database.inTransaction("selftest-cleanup", c -> {
            delete(c, "DELETE FROM deliveries WHERE listing_id = ?", listing, List.of());
            delete(c, "DELETE FROM ledger WHERE listing_id = ? OR payee IN " + in, listing, accounts);
            delete(c, "DELETE FROM listings WHERE id = ?", listing, List.of());
            delete(c, "DELETE FROM accounts WHERE player IN " + in, null, accounts);
            return Tx.commit(null);
        });
    }

    private static void delete(java.sql.Connection c, String sql, UUID first, List<UUID> rest) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            int index = 1;
            if (first != null) {
                ps.setString(index++, first.toString());
            }
            for (UUID id : rest) {
                ps.setString(index++, id.toString());
            }
            ps.executeUpdate();
        }
    }
}
