package dev.vorosilov.foliasafeauction.core.support;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.vorosilov.foliasafeauction.core.auction.AuctionService;
import dev.vorosilov.foliasafeauction.core.auction.AuctionSettings;
import dev.vorosilov.foliasafeauction.core.db.Database;
import dev.vorosilov.foliasafeauction.core.delivery.DeliveryService;
import dev.vorosilov.foliasafeauction.core.inventory.PlayerReconciler;
import dev.vorosilov.foliasafeauction.core.money.EconomyService;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** A wired-up system on a fresh real database, plus the assertions every money test shares. */
public final class Fixtures implements AutoCloseable {

    public final Database db;
    public final EconomyService economy;
    public final AuctionService auction;
    public final DeliveryService deliveries;
    public final FakeInventory inventory;
    public final PlayerReconciler reconciler;
    private long deposited;

    private Fixtures(Database db, AuctionSettings settings, int inventorySlots,
                      dev.vorosilov.foliasafeauction.core.delivery.RequeueJournal journal) {
        this.db = db;
        this.economy = new EconomyService(db);
        this.auction = new AuctionService(db, settings, millis -> { });
        this.deliveries = new DeliveryService(db, journal);
        this.inventory = new FakeInventory(inventorySlots);
        this.reconciler = new PlayerReconciler(auction, deliveries, inventory);
    }

    public static Fixtures create(int poolSize) {
        return create(poolSize, 0, 36);
    }

    public static Fixtures create(int poolSize, int commissionBasisPoints, int inventorySlots) {
        return create(poolSize, commissionBasisPoints, inventorySlots,
                dev.vorosilov.foliasafeauction.core.delivery.RequeueJournal.inMemory());
    }

    public static Fixtures create(int poolSize, int commissionBasisPoints, int inventorySlots,
                                  dev.vorosilov.foliasafeauction.core.delivery.RequeueJournal journal) {
        return new Fixtures(TestDatabase.migrated(poolSize),
                new AuctionSettings(Duration.ofHours(1), commissionBasisPoints), inventorySlots, journal);
    }

    /** The server process restarts: new services over the same database, the same inventories and the given journal. */
    public PlayerReconciler restart(dev.vorosilov.foliasafeauction.core.delivery.RequeueJournal journal) {
        DeliveryService fresh = new DeliveryService(db, journal);
        restarted = fresh;
        return new PlayerReconciler(auction, fresh, inventory);
    }

    public DeliveryService restarted;

    /** A new player with an account holding {@code balance}. */
    public UUID player(long balance) {
        UUID id = UUID.randomUUID();
        economy.ensureAccount(id);
        if (balance > 0) {
            economy.deposit(id, balance);
            deposited += balance;
        }
        return id;
    }

    public List<UUID> players(int count, long balance) {
        List<UUID> result = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            result.add(player(balance));
        }
        return result;
    }

    /** Puts a listing straight into the table (the item never touched an inventory). */
    public UUID listing(UUID seller, long price, byte[] item, Duration duration) {
        UUID id = UUID.randomUUID();
        auction.insertListing(id, seller, item, price, duration);
        return id;
    }

    public UUID listing(UUID seller, long price) {
        return listing(seller, price, FakeInventory.item("item-" + UUID.randomUUID()), Duration.ofHours(1));
    }

    public long scalar(String sql, Object... args) {
        return db.withConnection("scalar", c -> {
            try (PreparedStatement ps = c.prepareStatement(sql)) {
                for (int i = 0; i < args.length; i++) {
                    ps.setObject(i + 1, args[i] instanceof UUID u ? u.toString() : args[i]);
                }
                try (ResultSet rs = ps.executeQuery()) {
                    rs.next();
                    return rs.getLong(1);
                }
            }
        });
    }

    public String text(String sql, Object... args) {
        return db.withConnection("text", c -> {
            try (PreparedStatement ps = c.prepareStatement(sql)) {
                for (int i = 0; i < args.length; i++) {
                    ps.setObject(i + 1, args[i] instanceof UUID u ? u.toString() : args[i]);
                }
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next() ? rs.getString(1) : null;
                }
            }
        });
    }

    public long deliveryCount(UUID listing, String reason) {
        return scalar("SELECT COUNT(*) FROM deliveries WHERE listing_id = ? AND reason = ?", listing, reason);
    }

    public long totalBalances() {
        return scalar("SELECT COALESCE(SUM(balance), 0) FROM accounts");
    }

    /**
     * The invariants every money test must leave intact:
     * no negative balance; balances plus fees taken equal everything ever deposited; and replaying the ledger
     * (credits minus debits per player) reproduces every single balance, so no money moved without a journal row.
     */
    public void assertMoneyInvariants() {
        assertEquals(0, scalar("SELECT COUNT(*) FROM accounts WHERE balance < 0"), "negative balance");
        long fees = scalar("SELECT COALESCE(SUM(amount), 0) FROM ledger WHERE kind = 'FEE'");
        assertEquals(deposited, totalBalances() + fees, "sum of balances (plus fees) must equal total deposited");
        assertEquals(0, scalar("SELECT COUNT(*) FROM accounts a WHERE a.balance <> "
                + "COALESCE((SELECT SUM(amount) FROM ledger WHERE payee = a.player), 0) - "
                + "COALESCE((SELECT SUM(amount) FROM ledger WHERE payer = a.player), 0)"),
                "ledger replay disagrees with a balance");
    }

    /** Every listing is closed at most once and has at most one delivery per reason, never both reasons. */
    public void assertListingInvariants() {
        assertEquals(0, scalar("SELECT COUNT(*) FROM (SELECT listing_id FROM deliveries GROUP BY listing_id "
                + "HAVING COUNT(*) > 1) x"), "a listing produced more than one delivery");
        assertEquals(0, scalar("SELECT COUNT(*) FROM listings l WHERE l.status = 'ACTIVE' AND EXISTS "
                + "(SELECT 1 FROM deliveries d WHERE d.listing_id = l.id)"), "active listing with a delivery");
        assertEquals(0, scalar("SELECT COUNT(*) FROM listings l WHERE l.status <> 'ACTIVE' AND "
                + "(SELECT COUNT(*) FROM deliveries d WHERE d.listing_id = l.id) <> 1"),
                "closed listing without exactly one delivery");
        assertTrue(scalar("SELECT COUNT(*) FROM listings WHERE status = 'SOLD' AND buyer IS NULL") == 0);
    }

    @Override
    public void close() {
        db.close();
    }
}
