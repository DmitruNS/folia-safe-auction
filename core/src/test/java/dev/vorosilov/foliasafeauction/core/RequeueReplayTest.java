package dev.vorosilov.foliasafeauction.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.vorosilov.foliasafeauction.core.db.StorageException;
import dev.vorosilov.foliasafeauction.core.delivery.DeliveryReport;
import dev.vorosilov.foliasafeauction.core.delivery.DeliveryService;
import dev.vorosilov.foliasafeauction.core.delivery.FileRequeueJournal;
import dev.vorosilov.foliasafeauction.core.delivery.RequeueJournal;
import dev.vorosilov.foliasafeauction.core.inventory.PlayerReconciler;
import dev.vorosilov.foliasafeauction.core.support.ControlledJournal;
import dev.vorosilov.foliasafeauction.core.support.FakeInventory;
import dev.vorosilov.foliasafeauction.core.support.FakeInventory.CrashPoint;
import dev.vorosilov.foliasafeauction.core.support.Fixtures;
import dev.vorosilov.foliasafeauction.core.support.SimulatedCrash;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Replaying the requeue journal must never reset {@code delivered_at} of a delivery the player holds: not from a
 * stale timer snapshot, not from a note that cannot be dropped, not while the pass that wrote the note is still
 * taking the item back, and not after a tag was dropped while the note was still waiting.
 */
class RequeueReplayTest {

    private static final byte[] PRIZE = FakeInventory.item("netherite-pickaxe");

    private record Scene(Fixtures fx, UUID buyer) {
    }

    private static Scene bought(RequeueJournal journal) {
        Fixtures fx = Fixtures.create(6, 0, 36, journal);
        UUID seller = fx.player(0);
        UUID buyer = fx.player(10_000);
        fx.auction.buy(buyer, fx.listing(seller, 2_500, PRIZE, Duration.ofHours(1)));
        return new Scene(fx, buyer);
    }

    /** COMMIT of the delivery record reaches the server, the acknowledgement is lost: the row says delivered. */
    private static void ambiguousDeliveryRecord(Fixtures fx, boolean resetFailsToo) {
        fx.db.setBeforeCommitHook((name, connection) -> {
            if (name.equals("markDelivered")) {
                connection.commit();
                throw new java.sql.SQLException("connection lost after commit");
            }
            if (resetFailsToo && name.equals("requeue")) {
                connection.abort(Runnable::run);
            }
        });
    }

    private static long copies(Fixtures fx, UUID buyer) {
        return fx.inventory.count(buyer, PRIZE) + fx.inventory.chestCount(buyer, PRIZE);
    }

    @Test
    void aTimerFlushWithAStaleSnapshotAfterRedeliveryNeverResetsDeliveredAt() throws Exception {
        ControlledJournal journal = new ControlledJournal();
        Scene s = bought(journal);
        try (Fixtures fx = s.fx()) {
            ambiguousDeliveryRecord(fx, true);
            assertThrows(StorageException.class, () -> fx.reconciler.reconcile(s.buyer()));
            fx.db.setBeforeCommitHook(null);
            assertEquals(1, journal.pending().size(), "item taken back, the reset still waits in the journal");

            ExecutorService pool = Executors.newFixedThreadPool(2);
            try {
                // The timer takes its snapshot {D} and stalls on the database that has only just come back.
                Future<?> timer = pool.submit(() -> {
                    journal.freezeNextSnapshotOfThisThread();
                    fx.deliveries.flushRequeue();
                });
                assertTrue(journal.awaitFrozen(Duration.ofSeconds(10)));
                // Meanwhile the player joins: the pass replays D itself, gives the item and records delivered_at.
                Future<DeliveryReport> pass = pool.submit(() -> fx.reconciler.reconcile(s.buyer()));
                try {
                    pass.get(2, TimeUnit.SECONDS);
                } catch (TimeoutException waitsForTheTimer) {
                    // a serialised flush makes the pass wait for the stalled timer: also fine
                }
                journal.release(); // the timer runs its UPDATE now
                timer.get(20, TimeUnit.SECONDS);
                pass.get(20, TimeUnit.SECONDS);
            } finally {
                pool.shutdownNow();
            }

            assertEquals(1, fx.inventory.count(s.buyer(), PRIZE));
            assertEquals(0, fx.deliveries.pendingCount(s.buyer()), "the stale flush must not reset delivered_at");
            fx.reconciler.reconcile(s.buyer()); // the next /ah claim
            assertEquals(1, fx.inventory.count(s.buyer(), PRIZE), "no second copy");
        }
    }

    @Test
    void aJournalThatCannotDropANoteNeverHandsOutASecondCopy() {
        ControlledJournal journal = new ControlledJournal();
        List<LogRecord> severe = new CopyOnWriteArrayList<>();
        Logger logger = Logger.getLogger(DeliveryService.class.getName());
        Handler capture = new Handler() {
            @Override
            public void publish(LogRecord r) {
                if (r.getLevel() == Level.SEVERE) {
                    severe.add(r);
                }
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };
        logger.addHandler(capture);
        Scene s = bought(journal);
        try (Fixtures fx = s.fx()) {
            journal.setRemoveFails(true); // the disk is full from now on: the note cannot be dropped
            ambiguousDeliveryRecord(fx, false);
            assertThrows(StorageException.class, () -> fx.reconciler.reconcile(s.buyer()));
            fx.db.setBeforeCommitHook(null);

            for (int i = 0; i < 4; i++) {
                fx.reconciler.reconcile(s.buyer()); // the player spams /ah claim while the disk stays full
                assertTrue(copies(fx, s.buyer()) <= 1, "pass " + i + " handed out a second copy");
            }
            assertTrue(severe.stream().anyMatch(r -> String.valueOf(r.getMessage()).contains("requeue journal")),
                    "a note that cannot be dropped is reported as SEVERE");

            journal.setRemoveFails(false); // the operator frees the disk
            fx.reconciler.reconcile(s.buyer());
            fx.reconciler.reconcile(s.buyer());

            assertEquals(1, copies(fx, s.buyer()), "the buyer paid, so exactly one copy arrives");
            assertEquals(0, fx.deliveries.pendingCount(s.buyer()));
            assertEquals(0, journal.pending().size());
        } finally {
            logger.removeHandler(capture);
        }
    }

    @Test
    void aTimerFlushWhileThePassStillTakesTheItemBackNeverResetsADeliveryThatStayedWithThePlayer() {
        Scene s = bought(RequeueJournal.inMemory());
        try (Fixtures fx = s.fx()) {
            ambiguousDeliveryRecord(fx, false);
            fx.inventory.setBeforeRemoveDelivered(() -> {
                fx.inventory.stashTagged(s.buyer()); // the item is out of reach: it cannot be taken back
                Thread timer = new Thread(fx.deliveries::flushRequeue, "timer"); // the timer fires right now
                timer.start();
                try {
                    timer.join(20_000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            assertThrows(StorageException.class, () -> fx.reconciler.reconcile(s.buyer()));
            fx.inventory.setBeforeRemoveDelivered(() -> { });
            fx.db.setBeforeCommitHook(null);

            fx.reconciler.reconcile(s.buyer());

            assertEquals(1, copies(fx, s.buyer()), "the row said delivered and the player kept the item: one copy");
            assertEquals(0, fx.deliveries.pendingCount(s.buyer()));
        }
    }

    @Test
    void aNoteThatCouldNeitherBeActedOnNorDroppedNeverResetsADeliveryThatStayedWithThePlayer() {
        ControlledJournal journal = new ControlledJournal();
        Scene s = bought(journal);
        try (Fixtures fx = s.fx();
             var severe = new dev.vorosilov.foliasafeauction.core.support.LogCapture(DeliveryService.class, Level.SEVERE)) {
            ambiguousDeliveryRecord(fx, false);
            fx.inventory.setBeforeRemoveDelivered(() -> {
                fx.inventory.stashTagged(s.buyer()); // the item cannot be taken back ...
                journal.setRemoveFails(true); // ... and the note of it cannot be dropped either (disk full)
            });
            assertThrows(StorageException.class, () -> fx.reconciler.reconcile(s.buyer()));
            fx.inventory.setBeforeRemoveDelivered(() -> { });
            fx.db.setBeforeCommitHook(null);

            fx.deliveries.flushRequeue(); // the timer replays the stuck note
            assertEquals(0, fx.deliveries.pendingCount(s.buyer()), "the row said delivered and the player kept the item");
            assertTrue(severe.has("cannot record delivery"), "failure 1 of 3 is SEVERE");
            assertTrue(severe.has("could not be taken back"), "failure 2 of 3 is SEVERE");
            assertTrue(severe.has("cannot drop delivery"), "failure 3 of 3 is SEVERE");

            journal.setRemoveFails(false); // the operator frees the disk
            fx.deliveries.flushRequeue();
            fx.reconciler.reconcile(s.buyer());

            assertEquals(0, journal.pending().size(), "the stuck note is dropped once the file can be rewritten");
            assertEquals(1, copies(fx, s.buyer()));
            assertEquals(0, fx.deliveries.pendingCount(s.buyer()));
        }
    }

    @Test
    void aNoteLeftByACrashBeforeTheTakeBackKeepsTheTagUntilTheResetIsReplayed(@TempDir Path dir) {
        Path file = dir.resolve("requeue.journal");
        Scene s = bought(new FileRequeueJournal(file));
        try (Fixtures fx = s.fx()) {
            // delivered_at written, tagged item in the saved player file, then the process died ...
            fx.inventory.setCrashPoint(CrashPoint.CLEAR_DELIVERY_MARKER);
            assertThrows(SimulatedCrash.class, () -> fx.reconciler.reconcile(s.buyer()));
            fx.inventory.crash();
            // ... right after the note of a failed record was made durable and before the take-back ran.
            UUID delivery = UUID.fromString(fx.text("SELECT id FROM deliveries WHERE player = ?", s.buyer()));
            UUID attempt = UUID.fromString(fx.text("SELECT delivered_attempt FROM deliveries WHERE id = ?", delivery));
            new FileRequeueJournal(file).append(delivery, attempt);

            PlayerReconciler afterRestart = fx.restart(new FileRequeueJournal(file));
            fx.db.setBeforeCommitHook((name, connection) -> {
                if (name.equals("requeue")) {
                    connection.abort(Runnable::run); // the reset cannot be written yet
                }
            });
            afterRestart.reconcile(s.buyer()); // the player joins
            fx.db.setBeforeCommitHook(null);
            afterRestart.reconcile(s.buyer()); // the reset is replayed, then /ah claim

            assertEquals(1, fx.inventory.count(s.buyer(), PRIZE), "the tagged copy is recognised, none is added");
            assertEquals(0, fx.inventory.countTagged(s.buyer()));
            assertEquals(0, fx.deliveries.pendingCount(s.buyer()));
        }
    }
}
