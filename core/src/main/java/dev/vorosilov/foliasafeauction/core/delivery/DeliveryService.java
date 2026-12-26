package dev.vorosilov.foliasafeauction.core.delivery;

import dev.vorosilov.foliasafeauction.core.db.Database;
import dev.vorosilov.foliasafeauction.core.db.StorageException;
import dev.vorosilov.foliasafeauction.core.db.Tx;
import dev.vorosilov.foliasafeauction.core.inventory.InventoryPort;
import dev.vorosilov.foliasafeauction.core.inventory.Markers;
import dev.vorosilov.foliasafeauction.core.inventory.PlaceResult;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Hands queued items to players exactly once, whatever happens to the process in between.
 *
 * <p>Per delivery: (1) place the item tagged with the delivery id and save the player file, (2) record
 * {@code delivered_at} (retried; if it cannot be recorded the item is taken back), (3) drop the tag. The tag is what makes a crash between (1) and (2) harmless: the next
 * pass finds the tagged item and only records it. A crash before the save leaves neither item nor tag, so the
 * next pass places it. Passes for one player are serialised inside the JVM; a player is online on one server
 * of a shared database at a time.
 *
 * <p>A delivery whose id is still in the requeue journal (or its in-memory fallback) is neither given nor
 * recorded nor stripped of its tag: its {@code delivered_at} is about to be reset, and acting on it before the
 * reset is replayed could leave a second copy.
 *
 * <p>Every attempt to record a delivery writes a fresh attempt token next to {@code delivered_at}. A replayed reset
 * clears the row only while it still holds the token of the failed attempt, so it can never undo a delivery that
 * was recorded afterwards, by this server or by another server of the same database.
 *
 * <p>Recovery reads tags from the player data of the server that runs it, so items must be handed out on one set of
 * player data: on a Velocity network, the server with the survival world. Servers built with
 * {@link #elsewhere(Database)} (a lobby) keep purchases and balances but never hand out items and never replay.
 */
public final class DeliveryService {

    private static final int RECORD_ATTEMPTS = 3;
    private static final Logger LOG = Logger.getLogger(DeliveryService.class.getName());

    private final Database database;
    private final RequeueJournal journal;
    private final RequeueJournal fallback = RequeueJournal.inMemory();
    private final ConcurrentHashMap<UUID, ReentrantLock> locks = new ConcurrentHashMap<>();
    /** Serialises replays: the timer, plugin start and every player pass. */
    private final ReentrantLock replayLock = new ReentrantLock();
    /** Noted deliveries whose pass is still taking the item back; a replay must not reset them yet. */
    private final Set<UUID> takingBack = ConcurrentHashMap.newKeySet();
    /**
     * Noted deliveries whose item could not be taken back and whose note could not be dropped: the row stays as the
     * database has it, and a replay only retries dropping the note. Memory only; see README Known limits.
     */
    private final Set<UUID> keepAsRecorded = ConcurrentHashMap.newKeySet();
    private final boolean handsOutHere;

    public DeliveryService(Database database) {
        this(database, RequeueJournal.inMemory());
    }

    public DeliveryService(Database database, RequeueJournal journal) {
        this(database, journal, true);
    }

    private DeliveryService(Database database, RequeueJournal journal, boolean handsOutHere) {
        this.database = database;
        this.journal = journal;
        this.handsOutHere = handsOutHere;
    }

    /**
     * For a server of the network whose player data is not where items are collected (a lobby): queued items are
     * only counted, never placed, recorded or taken back, and no journal is replayed here.
     */
    public static DeliveryService elsewhere(Database database) {
        return new DeliveryService(database, RequeueJournal.inMemory(), false);
    }

    /** False on a server built with {@link #elsewhere(Database)}. */
    public boolean handsOutHere() {
        return handsOutHere;
    }

    private record Pending(UUID id, byte[] item) {
    }

    public int pendingCount(UUID player) {
        return database.withConnection("pendingCount", c -> {
            try (PreparedStatement ps = c.prepareStatement(
                    "SELECT COUNT(*) FROM deliveries WHERE player = ? AND delivered_at IS NULL")) {
                ps.setString(1, player.toString());
                try (ResultSet rs = ps.executeQuery()) {
                    rs.next();
                    return rs.getInt(1);
                }
            }
        });
    }

    /** Join-time and {@code /ah claim} entry point. Must not run on a region thread. */
    public DeliveryReport reconcile(UUID player, InventoryPort inventory, Markers markers) {
        if (!handsOutHere) {
            return new DeliveryReport(0, 0, pendingCount(player), false);
        }
        ReentrantLock lock = locks.computeIfAbsent(player, p -> new ReentrantLock());
        lock.lock();
        try {
            return reconcileLocked(player, inventory, markers);
        } finally {
            lock.unlock();
        }
    }

    private DeliveryReport reconcileLocked(UUID player, InventoryPort inventory, Markers markers) {
        flushRequeue();
        List<Pending> pending = loadPending(player);
        Set<UUID> awaitingReset = noted().keySet();
        int delivered = 0;
        int alreadyPresent = 0;
        boolean full = false;
        int index = 0;
        for (; index < pending.size(); index++) {
            Pending next = pending.get(index);
            if (awaitingReset.contains(next.id())) {
                continue; // the replay of its reset has not gone through yet: giving it now could make a copy
            }
            if (markers.deliveryIds().contains(next.id())) {
                recordDelivered(player, inventory, next.id(), false);
                inventory.clearDeliveryMarker(player, next.id());
                alreadyPresent++;
                continue;
            }
            PlaceResult placed = inventory.placeDelivery(player, next.id(), next.item());
            if (placed != PlaceResult.PLACED) {
                full = placed == PlaceResult.INVENTORY_FULL;
                break;
            }
            recordDelivered(player, inventory, next.id(), true);
            inventory.clearDeliveryMarker(player, next.id());
            delivered++;
        }
        clearStaleMarkers(player, inventory, markers, pending, awaitingReset);
        return new DeliveryReport(delivered, alreadyPresent, pending.size() - delivered - alreadyPresent, full);
    }

    /**
     * A tag whose delivery is not pending any more belongs to an item the player already owns. Not so while the
     * delivery waits for its reset: once the reset is replayed the delivery is pending again, and the tag is what
     * tells the next pass that the player already has the item.
     */
    private static void clearStaleMarkers(UUID player, InventoryPort inventory, Markers markers, List<Pending> pending,
                                          Set<UUID> awaitingReset) {
        for (UUID tagged : markers.deliveryIds()) {
            if (!awaitingReset.contains(tagged) && pending.stream().noneMatch(p -> p.id().equals(tagged))) {
                inventory.clearDeliveryMarker(player, tagged);
            }
        }
    }

    private List<Pending> loadPending(UUID player) {
        return database.withConnection("loadPending", c -> {
            try (PreparedStatement ps = c.prepareStatement(
                    "SELECT id, item FROM deliveries WHERE player = ? AND delivered_at IS NULL "
                            + "ORDER BY created_at, id")) {
                ps.setString(1, player.toString());
                List<Pending> result = new ArrayList<>();
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        result.add(new Pending(UUID.fromString(rs.getString(1)), rs.getBytes(2)));
                    }
                }
                return result;
            }
        });
    }

    /**
     * Records {@code delivered_at}, retrying a few times (the statement is idempotent). If the database stays
     * unusable the item is taken back out of the inventory so that the next pass can give it exactly once:
     * leaving it would let the player move it where no scan finds the tag, and the next pass would give a
     * second copy. {@code justPlaced} is false when the item was found by its tag from an earlier pass; then
     * it is left alone (the tag still protects it) and the failure just propagates.
     */
    private void recordDelivered(UUID player, InventoryPort inventory, UUID deliveryId, boolean justPlaced) {
        UUID token = UUID.randomUUID(); // one token for all retries: any of them may have committed
        StorageException last = null;
        for (int attempt = 1; attempt <= RECORD_ATTEMPTS; attempt++) {
            try {
                markDelivered(deliveryId, token);
                return;
            } catch (StorageException e) {
                last = e;
                pause(50L * attempt);
            }
        }
        if (justPlaced) {
            LOG.log(Level.SEVERE, "cannot record delivery " + deliveryId + " for " + player + " after "
                    + RECORD_ATTEMPTS + " attempts; taking the item back", last);
            // Order matters: (1) durable note, (2) take the item back and save the player file,
            // (3) reset delivered_at, (4) drop the note. A crash between any two steps leaves exactly one copy
            // after the next start (see the README table). Until (2) has an answer the note is not replayed by
            // anyone else: if the item cannot be taken back, delivered_at must stay as the database has it.
            takingBack.add(deliveryId);
            try {
                note(deliveryId, token, last);
                boolean takenBack = false;
                try {
                    takenBack = inventory.removeDelivered(player, deliveryId);
                } catch (RuntimeException e) {
                    last.addSuppressed(e);
                }
                if (!takenBack) {
                    LOG.log(Level.SEVERE, "delivery " + deliveryId + " could not be recorded and its item could not "
                            + "be taken back from " + player + "; the record is left as the database has it", last);
                    // The item stays with the player, so the row must stay as the database has it.
                    if (!forget(deliveryId)) {
                        keepAsRecorded.add(deliveryId);
                    }
                    throw last;
                }
            } finally {
                takingBack.remove(deliveryId);
            }
            flushRequeue();
            throw new ItemTakenBackException(last);
        }
        throw last;
    }

    private void note(UUID deliveryId, UUID token, StorageException cause) {
        try {
            journal.append(deliveryId, token);
        } catch (java.io.UncheckedIOException e) {
            // The line may still have reached the file (a failed directory fsync after a durable write), so
            // forget() always clears both places.
            cause.addSuppressed(e);
            fallback.append(deliveryId, token); // memory only: better than not requeueing at all
            LOG.log(Level.SEVERE, "cannot write the requeue journal, delivery " + deliveryId
                    + " is requeued in memory only and is lost if the server stops before the database answers", e);
        }
    }

    /**
     * Drops a note from the journal and the fallback; false if the journal file could not be rewritten. Then the
     * note stays, and while it stays the delivery is held back (never given) until an operator fixes the file.
     * A reset replayed meanwhile clears only the failed attempt's own record, which is what the note is for;
     * a delivery whose item stayed with the player is kept out of the reset by {@code keepAsRecorded}.
     */
    private boolean forget(UUID deliveryId) {
        fallback.remove(deliveryId);
        try {
            journal.remove(deliveryId);
            return true;
        } catch (java.io.UncheckedIOException e) {
            LOG.log(Level.SEVERE, "cannot drop delivery " + deliveryId + " from the requeue journal; the delivery "
                    + "is held back until the journal file can be rewritten (disk full or read-only?)", e);
            return false;
        }
    }

    /** Delivery id to attempt token for every reset still waiting in the journal or its in-memory fallback. */
    private Map<UUID, UUID> noted() {
        Map<UUID, UUID> entries = new LinkedHashMap<>(fallback.pending());
        entries.putAll(journal.pending());
        return entries;
    }

    /**
     * Resets {@code delivered_at} for every noted delivery whose item was taken back, then drops the note in the
     * same pass. Called at plugin start before any player can join, before each player pass and on a timer.
     * Replays run one at a time, and each id is checked again right before its reset: another replay may have
     * dropped the note and the delivery may have been given since this one took its list. A note whose pass is
     * still taking the item back is skipped (that pass replays it itself once the item is out).
     */
    public void flushRequeue() {
        if (!handsOutHere) {
            return;
        }
        replayLock.lock();
        try {
            replayLocked();
        } finally {
            replayLock.unlock();
        }
    }

    private void replayLocked() {
        for (Map.Entry<UUID, UUID> entry : noted().entrySet()) {
            UUID id = entry.getKey();
            UUID token = entry.getValue();
            if (takingBack.contains(id)) {
                continue;
            }
            if (keepAsRecorded.contains(id)) {
                if (forget(id)) {
                    keepAsRecorded.remove(id);
                }
                continue;
            }
            if (!token.equals(noted().get(id))) {
                continue; // dropped (or written again) since this replay took its list
            }
            try {
                database.inTransaction("requeue", c -> {
                    try (PreparedStatement ps = c.prepareStatement("UPDATE deliveries SET delivered_at = NULL, "
                            + "delivered_attempt = NULL WHERE id = ? AND delivered_attempt = ?")) {
                        ps.setString(1, id.toString());
                        ps.setString(2, token.toString());
                        return Tx.commit(ps.executeUpdate());
                    }
                });
            } catch (StorageException e) {
                return;
            }
            forget(id);
        }
    }

    public int requeuePending() {
        return noted().size();
    }

    private static void pause(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void markDelivered(UUID deliveryId, UUID token) {
        database.inTransaction("markDelivered", c -> {
            try (PreparedStatement ps = c.prepareStatement("UPDATE deliveries SET delivered_at = NOW(3), "
                    + "delivered_attempt = ? WHERE id = ? AND delivered_at IS NULL")) {
                ps.setString(1, token.toString());
                ps.setString(2, deliveryId.toString());
                return Tx.commit(ps.executeUpdate());
            }
        });
    }
}
