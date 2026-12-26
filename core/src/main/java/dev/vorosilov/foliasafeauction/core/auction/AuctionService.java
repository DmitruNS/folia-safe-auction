package dev.vorosilov.foliasafeauction.core.auction;

import dev.vorosilov.foliasafeauction.core.db.Database;
import dev.vorosilov.foliasafeauction.core.db.StorageException;
import dev.vorosilov.foliasafeauction.core.db.Tx;
import dev.vorosilov.foliasafeauction.core.inventory.InventoryPort;
import dev.vorosilov.foliasafeauction.core.inventory.Markers;
import dev.vorosilov.foliasafeauction.core.money.AccountLocks;
import dev.vorosilov.foliasafeauction.core.money.Money;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.LongConsumer;

/**
 * Listings: put up, buy, cancel, expire. Each state change is one conditional {@code UPDATE ... WHERE
 * status = 'ACTIVE'} inside a transaction that also moves the money and queues the item delivery, so a
 * listing can only ever be closed once and every close has exactly one matching delivery.
 */
public final class AuctionService {

    private static final int EXPIRY_BATCH = 100;
    private static final int ABANDON_ATTEMPTS = 4;

    private final Database database;
    private final AuctionSettings settings;
    private final LongConsumer pause;

    public AuctionService(Database database, AuctionSettings settings) {
        this(database, settings, AuctionService::sleepQuietly);
    }

    /** {@code pause} receives milliseconds to wait between storage retries; tests pass a no-op. */
    public AuctionService(Database database, AuctionSettings settings, LongConsumer pause) {
        this.database = database;
        this.settings = settings;
        this.pause = pause;
    }

    private static void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    public AuctionSettings settings() {
        return settings;
    }

    // ---- selling -----------------------------------------------------------------------------------------

    public ListResult list(UUID seller, long price, InventoryPort inventory) {
        return list(seller, price, settings.listingDuration(), inventory);
    }

    /**
     * Escrow sequence: mark the item and save the player file, insert the listing, then take the item and
     * save again. A crash between any two steps is resolved by {@link #reconcileEscrow} on next join.
     */
    public ListResult list(UUID seller, long price, Duration duration, InventoryPort inventory) {
        if (price <= 0 || price > Money.MAX_AMOUNT) {
            throw new IllegalArgumentException("price out of range: " + price);
        }
        UUID listingId = UUID.randomUUID();
        Optional<byte[]> held = inventory.holdForEscrow(seller, listingId);
        if (held.isEmpty()) {
            return new ListResult.NothingToSell();
        }
        try {
            insertListing(listingId, seller, held.get(), price, duration);
        } catch (StorageException e) {
            // The commit may or may not have reached the server. Ask; if even that fails, leave the marker
            // in place for the join-time reconciliation, which decides by the same question.
            Boolean exists = probeExists(listingId);
            if (exists == null) {
                return new ListResult.Unresolved(listingId);
            }
            if (!exists) {
                inventory.clearEscrowMarker(seller, listingId);
                return new ListResult.Failed(ListResult.Reason.STORAGE);
            }
        }
        boolean taken;
        try {
            taken = inventory.removeEscrowed(seller, listingId);
        } catch (RuntimeException e) {
            taken = false; // timeout or retired scheduler: the item may still be in the inventory
        }
        if (!taken) {
            return switch (settleFailedListing(seller, listingId, inventory)) {
                case ABANDONED -> new ListResult.Failed(ListResult.Reason.ESCROW_LOST);
                case ITEM_REMOVED, LEFT_FOR_JOIN -> new ListResult.Listed(listingId);
                case DUPLICATED -> new ListResult.Failed(ListResult.Reason.ESCROW_LOST_AFTER_SALE);
                case UNRESOLVED -> new ListResult.Unresolved(listingId);
            };
        }
        return new ListResult.Listed(listingId);
    }

    /** Inserts an ACTIVE listing under a client-generated id. Also makes sure the seller has an account. */
    public void insertListing(UUID listingId, UUID seller, byte[] item, long price, Duration duration) {
        database.inTransaction("insertListing", c -> {
            try (PreparedStatement ps = c.prepareStatement("INSERT IGNORE INTO accounts (player, balance) VALUES (?, 0)")) {
                ps.setString(1, seller.toString());
                ps.executeUpdate();
            }
            try (PreparedStatement ps = c.prepareStatement(
                    "INSERT INTO listings (id, seller, item, price, status, expires_at) "
                            + "VALUES (?, ?, ?, ?, 'ACTIVE', NOW(3) + INTERVAL ? MICROSECOND)")) {
                ps.setString(1, listingId.toString());
                ps.setString(2, seller.toString());
                ps.setBytes(3, item);
                ps.setLong(4, price);
                ps.setLong(5, duration.toNanos() / 1_000L);
                ps.executeUpdate();
            }
            return Tx.commit(null);
        });
    }

    public boolean exists(UUID listingId) {
        return database.withConnection("exists", c -> {
            try (PreparedStatement ps = c.prepareStatement("SELECT 1 FROM listings WHERE id = ?")) {
                ps.setString(1, listingId.toString());
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next();
                }
            }
        });
    }

    private Boolean probeExists(UUID listingId) {
        try {
            return exists(listingId);
        } catch (StorageException e) {
            return null;
        }
    }

    /** Outcome of {@link #settleFailedListing}. */
    public enum Settlement {
        /** The lot was cancelled without a return; the item is, and stays, with the seller. */
        ABANDONED,
        /** The lot is closed (sold, expired, cancelled with a return) and the seller's extra copy was removed. */
        ITEM_REMOVED,
        /** The lot is closed and the seller's copy could not be found: an operator must look. */
        DUPLICATED,
        /** The seller is offline: the copy sits in the saved player file and the join-time check removes it. */
        LEFT_FOR_JOIN,
        /** Storage or the inventory is unreachable; nothing was decided, call again. */
        UNRESOLVED
    }

    /**
     * Brings a listing whose item could not be taken back to a consistent state: either the lot is cancelled
     * (the seller keeps the item) or, if somebody already closed it, the seller's copy is removed.
     */
    public Settlement settleFailedListing(UUID seller, UUID listingId, InventoryPort inventory) {
        Boolean abandoned = abandonWithRetry(listingId);
        if (abandoned == null) {
            return Settlement.UNRESOLVED;
        }
        if (abandoned) {
            try {
                inventory.clearEscrowMarker(seller, listingId);
            } catch (RuntimeException e) {
                // Harmless: the lot is abandoned, so the join-time check only untags the item.
            }
            return Settlement.ABANDONED;
        }
        try {
            if (!lotHoldsItem(listingId)) { // never inserted, or already abandoned: the item is the seller's
                inventory.clearEscrowMarker(seller, listingId);
                return Settlement.ABANDONED;
            }
            if (!inventory.isOnline(seller)) {
                return Settlement.LEFT_FOR_JOIN;
            }
            return inventory.removeEscrowed(seller, listingId) ? Settlement.ITEM_REMOVED : Settlement.DUPLICATED;
        } catch (RuntimeException e) {
            return Settlement.UNRESOLVED;
        }
    }

    /**
     * Repeats {@link #settleFailedListing} with a growing pause (3 s up to 30 s) until it is decided. It gives up
     * only when {@code keepTrying} says so (the player left; the join-time check settles the rest), never because
     * of elapsed time: while the lot may still be ACTIVE next to a copy held by the seller, the caller keeps
     * the player frozen.
     */
    public Settlement settleUntilResolved(UUID seller, UUID listingId, InventoryPort inventory,
                                          BooleanSupplier keepTrying, LongConsumer pauseBetween) {
        for (int attempt = 1; ; attempt++) {
            Settlement outcome = settleFailedListing(seller, listingId, inventory);
            if (outcome != Settlement.UNRESOLVED || !keepTrying.getAsBoolean()) {
                return outcome;
            }
            pauseBetween.accept(Math.min(30_000L, 3_000L * attempt));
        }
    }

    /** True = cancelled by us, false = it was no longer ACTIVE, null = storage kept failing. */
    private Boolean abandonWithRetry(UUID listingId) {
        for (int attempt = 1; attempt <= ABANDON_ATTEMPTS; attempt++) {
            try {
                return abandon(listingId);
            } catch (StorageException e) {
                pause.accept(100L * attempt);
            }
        }
        return null;
    }

    /** Cancels an ACTIVE listing without queueing a return: only for a lot whose item never left the player. */
    private boolean abandon(UUID listingId) {
        return database.inTransaction("abandon", c -> {
            try (PreparedStatement ps = c.prepareStatement(
                    "UPDATE listings SET status = 'CANCELLED', closed_at = NOW(3) WHERE id = ? AND status = 'ACTIVE'")) {
                ps.setString(1, listingId.toString());
                return Tx.commit(ps.executeUpdate() == 1);
            }
        });
    }

    /**
     * Join-time resolution of escrow markers. A tagged item is removed only when the lot really holds a copy
     * of it (any status except a CANCELLED lot with no return delivery, which is what an abandoned listing
     * looks like: that item never left the player and only loses its tag). No lot at all means the process
     * died before the insert: untag.
     */
    public Set<UUID> reconcileEscrow(UUID player, InventoryPort inventory, Markers markers) {
        Set<UUID> unresolved = new LinkedHashSet<>();
        for (UUID escrowId : markers.escrowIds()) {
            boolean holds;
            try {
                holds = lotHoldsItem(escrowId);
            } catch (StorageException e) {
                unresolved.add(escrowId); // cannot tell: decide nothing, the caller keeps the player frozen
                continue;
            }
            if (holds) {
                inventory.removeEscrowed(player, escrowId);
            } else {
                inventory.clearEscrowMarker(player, escrowId);
            }
        }
        return unresolved;
    }

    private boolean lotHoldsItem(UUID listingId) {
        return database.withConnection("lotHoldsItem", c -> {
            try (PreparedStatement ps = c.prepareStatement(
                    "SELECT status, (SELECT COUNT(*) FROM deliveries d WHERE d.listing_id = l.id) "
                            + "FROM listings l WHERE l.id = ?")) {
                ps.setString(1, listingId.toString());
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        return false;
                    }
                    return !("CANCELLED".equals(rs.getString(1)) && rs.getLong(2) == 0);
                }
            }
        });
    }

    // ---- buying ------------------------------------------------------------------------------------------

    /**
     * One transaction: close the listing with a conditional UPDATE, lock both accounts in UUID order, debit
     * the buyer conditionally, credit the seller, write the ledger, queue the delivery, commit. The item is
     * never handed over inside the transaction.
     */
    public BuyResult buy(UUID buyer, UUID listingId) {
        UUID deliveryId = UUID.randomUUID();
        UUID txRef = UUID.randomUUID();
        return database.inTransaction("buy", c -> {
            if (!closeForSale(c, listingId, buyer)) {
                return Tx.rollback(classifyFailedPurchase(c, listingId, buyer));
            }
            UUID seller;
            long price;
            try (PreparedStatement ps = c.prepareStatement("SELECT seller, price FROM listings WHERE id = ?")) {
                ps.setString(1, listingId.toString());
                try (ResultSet rs = ps.executeQuery()) {
                    rs.next();
                    seller = UUID.fromString(rs.getString(1));
                    price = rs.getLong(2);
                }
            }
            AccountLocks.lockInOrder(c, buyer, seller);
            if (!AccountLocks.debit(c, buyer, price)) {
                return Tx.rollback(new BuyResult.InsufficientFunds(AccountLocks.balance(c, buyer), price));
            }
            long fee = Money.commission(price, settings.commissionBasisPoints());
            AccountLocks.credit(c, seller, price - fee);
            if (price - fee > 0) {
                AccountLocks.ledger(c, txRef, "PURCHASE", buyer, seller, price - fee, listingId);
            }
            if (fee > 0) {
                AccountLocks.ledger(c, txRef, "FEE", buyer, null, fee, listingId);
            }
            queueDelivery(c, deliveryId, buyer, listingId, "PURCHASE");
            return Tx.commit(new BuyResult.Bought(deliveryId, price, fee));
        });
    }

    private static boolean closeForSale(Connection c, UUID listingId, UUID buyer) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "UPDATE listings SET status = 'SOLD', buyer = ?, closed_at = NOW(3) "
                        + "WHERE id = ? AND status = 'ACTIVE' AND expires_at > NOW(3) AND seller <> ?")) {
            ps.setString(1, buyer.toString());
            ps.setString(2, listingId.toString());
            ps.setString(3, buyer.toString());
            return ps.executeUpdate() == 1;
        }
    }

    private static BuyResult classifyFailedPurchase(Connection c, UUID listingId, UUID buyer) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT seller, status FROM listings WHERE id = ?")) {
            ps.setString(1, listingId.toString());
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next() && buyer.toString().equals(rs.getString(1)) && "ACTIVE".equals(rs.getString(2))) {
                    return new BuyResult.OwnListing();
                }
            }
        }
        return new BuyResult.AlreadySoldOrGone();
    }

    private static void queueDelivery(Connection c, UUID deliveryId, UUID player, UUID listingId, String reason)
            throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO deliveries (id, player, listing_id, reason, item) "
                        + "SELECT ?, ?, id, ?, item FROM listings WHERE id = ?")) {
            ps.setString(1, deliveryId.toString());
            ps.setString(2, player.toString());
            ps.setString(3, reason);
            ps.setString(4, listingId.toString());
            ps.executeUpdate();
        }
    }

    // ---- cancelling and expiring -------------------------------------------------------------------------

    public CloseResult cancel(UUID seller, UUID listingId) {
        UUID deliveryId = UUID.randomUUID();
        return database.inTransaction("cancel", c -> {
            try (PreparedStatement ps = c.prepareStatement(
                    "UPDATE listings SET status = 'CANCELLED', closed_at = NOW(3) "
                            + "WHERE id = ? AND seller = ? AND status = 'ACTIVE'")) {
                ps.setString(1, listingId.toString());
                ps.setString(2, seller.toString());
                if (ps.executeUpdate() == 0) {
                    return Tx.rollback(classifyFailedCancel(c, listingId, seller));
                }
            }
            queueDelivery(c, deliveryId, seller, listingId, "RETURN");
            return Tx.commit(new CloseResult.Cancelled(deliveryId));
        });
    }

    private static CloseResult classifyFailedCancel(Connection c, UUID listingId, UUID seller) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT seller FROM listings WHERE id = ?")) {
            ps.setString(1, listingId.toString());
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next() && !seller.toString().equals(rs.getString(1))) {
                    return new CloseResult.NotYours();
                }
            }
        }
        return new CloseResult.NotActive();
    }

    /**
     * Closes every listing whose time ran out, each in its own transaction, and queues the RETURN delivery.
     * Safe to run on a timer from several servers at once: the conditional UPDATE lets exactly one win.
     *
     * @return the sellers who now have an item waiting, so the caller can deliver to those who are online
     */
    public Set<UUID> expireDue() {
        Set<UUID> sellers = new LinkedHashSet<>();
        List<UUID> due;
        do {
            due = findDue();
            for (UUID id : due) {
                expireOne(id).ifPresent(sellers::add);
            }
        } while (due.size() == EXPIRY_BATCH);
        return sellers;
    }

    private List<UUID> findDue() {
        return database.withConnection("findDue", c -> {
            try (PreparedStatement ps = c.prepareStatement(
                    "SELECT id FROM listings WHERE status = 'ACTIVE' AND expires_at <= NOW(3) "
                            + "ORDER BY expires_at LIMIT ?")) {
                ps.setInt(1, EXPIRY_BATCH);
                List<UUID> ids = new ArrayList<>();
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        ids.add(UUID.fromString(rs.getString(1)));
                    }
                }
                return ids;
            }
        });
    }

    private Optional<UUID> expireOne(UUID listingId) {
        UUID deliveryId = UUID.randomUUID();
        return database.inTransaction("expire", c -> {
            try (PreparedStatement ps = c.prepareStatement(
                    "UPDATE listings SET status = 'EXPIRED', closed_at = NOW(3) "
                            + "WHERE id = ? AND status = 'ACTIVE' AND expires_at <= NOW(3)")) {
                ps.setString(1, listingId.toString());
                if (ps.executeUpdate() == 0) {
                    return Tx.rollback(Optional.<UUID>empty());
                }
            }
            UUID seller;
            try (PreparedStatement ps = c.prepareStatement("SELECT seller FROM listings WHERE id = ?")) {
                ps.setString(1, listingId.toString());
                try (ResultSet rs = ps.executeQuery()) {
                    rs.next();
                    seller = UUID.fromString(rs.getString(1));
                }
            }
            queueDelivery(c, deliveryId, seller, listingId, "RETURN");
            return Tx.commit(Optional.of(seller));
        });
    }

    // ---- browsing ----------------------------------------------------------------------------------------

    public List<ListingView> active(int offset, int limit) {
        return database.withConnection("active", c -> {
            try (PreparedStatement ps = c.prepareStatement(
                    "SELECT id, seller, item, price, GREATEST(0, TIMESTAMPDIFF(SECOND, NOW(3), expires_at)) "
                            + "FROM listings WHERE status = 'ACTIVE' AND expires_at > NOW(3) "
                            + "ORDER BY created_at, id LIMIT ? OFFSET ?")) {
                ps.setInt(1, limit);
                ps.setInt(2, offset);
                List<ListingView> views = new ArrayList<>();
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        views.add(new ListingView(UUID.fromString(rs.getString(1)),
                                UUID.fromString(rs.getString(2)), rs.getBytes(3), rs.getLong(4), rs.getLong(5)));
                    }
                }
                return views;
            }
        });
    }

    public long countActive() {
        return database.withConnection("countActive", c -> {
            try (PreparedStatement ps = c.prepareStatement(
                    "SELECT COUNT(*) FROM listings WHERE status = 'ACTIVE' AND expires_at > NOW(3)");
                 ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getLong(1);
            }
        });
    }
}
