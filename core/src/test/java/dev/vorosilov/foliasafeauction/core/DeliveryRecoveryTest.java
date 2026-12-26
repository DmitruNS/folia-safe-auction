package dev.vorosilov.foliasafeauction.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.vorosilov.foliasafeauction.core.auction.BuyResult;
import dev.vorosilov.foliasafeauction.core.delivery.DeliveryReport;
import dev.vorosilov.foliasafeauction.core.support.Concurrent;
import dev.vorosilov.foliasafeauction.core.support.FakeInventory;
import dev.vorosilov.foliasafeauction.core.support.FakeInventory.CrashPoint;
import dev.vorosilov.foliasafeauction.core.support.Fixtures;
import dev.vorosilov.foliasafeauction.core.support.SimulatedCrash;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import org.junit.jupiter.api.Test;

/** Tests 4 and 5 and the other windows of the delivery sequence. */
class DeliveryRecoveryTest {

    private static final byte[] PRIZE = FakeInventory.item("diamond-sword");

    private record Scene(Fixtures fx, UUID seller, UUID buyer, UUID listing) {
    }

    private static Scene sold() {
        Fixtures fx = Fixtures.create(6);
        UUID seller = fx.player(0);
        UUID buyer = fx.player(10_000);
        UUID listing = fx.listing(seller, 2_500, PRIZE, Duration.ofHours(1));
        assertTrue(fx.auction.buy(buyer, listing) instanceof BuyResult.Bought);
        return new Scene(fx, seller, buyer, listing);
    }

    @Test
    void committedPurchaseIsDeliveredExactlyOnce() {
        Scene s = sold();
        try (Fixtures fx = s.fx()) {
            // Server died right after COMMIT: the money moved, the item sits in the queue.
            assertEquals(1, fx.deliveries.pendingCount(s.buyer()));
            assertEquals(0, fx.inventory.count(s.buyer(), PRIZE));

            DeliveryReport first = fx.reconciler.reconcile(s.buyer());
            assertEquals(1, first.delivered());
            assertEquals(1, fx.inventory.count(s.buyer(), PRIZE));
            assertEquals(0, fx.inventory.countTagged(s.buyer()), "marker dropped after recording");
            assertEquals(0, fx.deliveries.pendingCount(s.buyer()));

            DeliveryReport second = fx.reconciler.reconcile(s.buyer());
            assertEquals(0, second.delivered());
            assertEquals(0, second.alreadyPresent());
            assertEquals(1, fx.inventory.count(s.buyer(), PRIZE), "second pass gave nothing");
            fx.assertMoneyInvariants();
        }
    }

    @Test
    void itemPlacedAndSavedButNotRecordedIsOnlyRecordedNeverGivenTwice() {
        Scene s = sold();
        try (Fixtures fx = s.fx()) {
            fx.inventory.setCrashPoint(CrashPoint.PLACE_AFTER_SAVE);
            assertThrows(SimulatedCrash.class, () -> fx.reconciler.reconcile(s.buyer()));
            fx.inventory.crash();
            assertEquals(1, fx.inventory.count(s.buyer(), PRIZE), "the saved file already holds the item");
            assertEquals(1, fx.deliveries.pendingCount(s.buyer()), "delivered_at was never written");

            DeliveryReport report = fx.reconciler.reconcile(s.buyer());

            assertEquals(0, report.delivered());
            assertEquals(1, report.alreadyPresent());
            assertEquals(1, fx.inventory.count(s.buyer(), PRIZE), "still exactly one copy");
            assertEquals(0, fx.inventory.countTagged(s.buyer()));
            assertEquals(0, fx.deliveries.pendingCount(s.buyer()));
        }
    }

    @Test
    void crashBeforeThePlayerFileWasSavedGivesTheItemOnNextPass() {
        Scene s = sold();
        try (Fixtures fx = s.fx()) {
            fx.inventory.setCrashPoint(CrashPoint.PLACE_BEFORE_SAVE);
            assertThrows(SimulatedCrash.class, () -> fx.reconciler.reconcile(s.buyer()));
            fx.inventory.crash();
            assertEquals(0, fx.inventory.count(s.buyer(), PRIZE), "the unsaved item died with the process");

            DeliveryReport report = fx.reconciler.reconcile(s.buyer());

            assertEquals(1, report.delivered());
            assertEquals(1, fx.inventory.count(s.buyer(), PRIZE));
        }
    }

    @Test
    void crashAfterRecordingButBeforeDroppingTheMarkerKeepsOneCopy() {
        Scene s = sold();
        try (Fixtures fx = s.fx()) {
            fx.inventory.setCrashPoint(CrashPoint.CLEAR_DELIVERY_MARKER);
            assertThrows(SimulatedCrash.class, () -> fx.reconciler.reconcile(s.buyer()));
            fx.inventory.crash();
            assertEquals(0, fx.deliveries.pendingCount(s.buyer()));
            assertEquals(1, fx.inventory.countTagged(s.buyer()));

            DeliveryReport report = fx.reconciler.reconcile(s.buyer());

            assertEquals(0, report.delivered());
            assertEquals(1, fx.inventory.count(s.buyer(), PRIZE));
            assertEquals(0, fx.inventory.countTagged(s.buyer()), "stale marker removed on join");
        }
    }

    @Test
    void fullInventoryKeepsTheItemQueuedUntilThereIsRoom() {
        try (Fixtures fx = Fixtures.create(4, 0, 3)) {
            UUID seller = fx.player(0);
            UUID buyer = fx.player(10_000);
            UUID listing = fx.listing(seller, 100, PRIZE, Duration.ofHours(1));
            fx.auction.buy(buyer, listing);
            fx.inventory.fill(buyer, 3);

            DeliveryReport blocked = fx.reconciler.reconcile(buyer);
            assertTrue(blocked.inventoryFull());
            assertEquals(0, blocked.delivered());
            assertEquals(1, blocked.stillPending());
            assertEquals(1, fx.deliveries.pendingCount(buyer));

            fx.inventory.clearJunk(buyer);
            DeliveryReport freed = fx.reconciler.reconcile(buyer); // what /ah claim does
            assertEquals(1, freed.delivered());
            assertEquals(1, fx.inventory.count(buyer, PRIZE));
        }
    }

    @Test
    void offlinePlayerKeepsTheDeliveryQueued() {
        Scene s = sold();
        try (Fixtures fx = s.fx()) {
            fx.inventory.setOffline(s.buyer(), true);
            DeliveryReport report = fx.reconciler.reconcile(s.buyer());
            assertEquals(0, report.delivered());
            assertEquals(1, fx.deliveries.pendingCount(s.buyer()));
        }
    }

    @Test
    void simultaneousJoinAndClaimGiveTheItemOnce() {
        Scene s = sold();
        try (Fixtures fx = s.fx()) {
            List<Callable<DeliveryReport>> tasks = new ArrayList<>();
            for (int i = 0; i < 8; i++) {
                tasks.add(() -> fx.reconciler.reconcile(s.buyer()));
            }
            List<DeliveryReport> reports = Concurrent.runTogether(tasks);

            assertEquals(1, reports.stream().mapToInt(DeliveryReport::delivered).sum());
            assertEquals(1, fx.inventory.count(s.buyer(), PRIZE));
            assertEquals(0, fx.deliveries.pendingCount(s.buyer()));
        }
    }

    @Test
    void failureToRecordDeliveryWhileTheProcessLivesNeverEndsInTwoCopies() {
        Scene s = sold();
        try (Fixtures fx = s.fx()) {
            // The database becomes unusable right after the item was placed and the player file saved.
            fx.inventory.setAfterPlace(() -> fx.db.withConnection("sabotage", c -> {
                try (var st = c.createStatement()) {
                    st.execute("RENAME TABLE deliveries TO deliveries_away");
                }
                return null;
            }));
            assertThrows(dev.vorosilov.foliasafeauction.core.db.StorageException.class,
                    () -> fx.reconciler.reconcile(s.buyer()));
            fx.inventory.setAfterPlace(() -> { });
            fx.db.withConnection("repair", c -> {
                try (var st = c.createStatement()) {
                    st.execute("RENAME TABLE deliveries_away TO deliveries");
                }
                return null;
            });

            fx.inventory.stashTagged(s.buyer()); // the player moves a tagged item into a chest
            fx.reconciler.reconcile(s.buyer());

            long copies = fx.inventory.count(s.buyer(), PRIZE) + fx.inventory.chestCount(s.buyer(), PRIZE);
            assertEquals(1, copies, "exactly one copy of the purchased item may exist");
            assertEquals(0, fx.deliveries.pendingCount(s.buyer()));
        }
    }

    @Test
    void aTransientFailureWhileRecordingIsRetriedAndTheItemIsDeliveredOnce() {
        Scene s = sold();
        try (Fixtures fx = s.fx()) {
            java.util.concurrent.atomic.AtomicInteger failures = new java.util.concurrent.atomic.AtomicInteger();
            fx.db.setBeforeCommitHook((name, connection) -> {
                if (name.equals("markDelivered") && failures.getAndIncrement() < 2) {
                    connection.abort(Runnable::run);
                }
            });

            DeliveryReport report = fx.reconciler.reconcile(s.buyer());
            fx.db.setBeforeCommitHook(null);

            assertEquals(1, report.delivered());
            assertEquals(3, failures.get(), "hook saw two aborted attempts and the third that succeeded");
            assertEquals(1, fx.inventory.count(s.buyer(), PRIZE));
            assertEquals(0, fx.inventory.countTagged(s.buyer()));
            assertEquals(0, fx.deliveries.pendingCount(s.buyer()));
            assertEquals(0, fx.reconciler.reconcile(s.buyer()).delivered());
        }
    }

    @Test
    void laggingRegionPlacementThatTimedOutNeverAppearsLater() {
        Scene s = sold();
        try (Fixtures fx = s.fx()) {
            fx.inventory.setLagging(true);
            assertThrows(IllegalStateException.class, () -> fx.reconciler.reconcile(s.buyer()));
            fx.inventory.setLagging(false);
            fx.inventory.runStaleTasks(); // the region finally runs the placement the caller gave up on

            fx.inventory.stashTagged(s.buyer()); // the player moves a tagged item into a chest
            fx.reconciler.reconcile(s.buyer());

            long copies = fx.inventory.count(s.buyer(), PRIZE) + fx.inventory.chestCount(s.buyer(), PRIZE);
            assertEquals(1, copies, "exactly one copy may exist");
        }
    }

    @Test
    void ambiguousCommitOfTheDeliveryRecordNeverLosesThePaidItem() {
        Scene s = sold();
        try (Fixtures fx = s.fx()) {
            // COMMIT reaches the server, the acknowledgement is lost: the caller sees a failure, the row says delivered.
            fx.db.setBeforeCommitHook((name, connection) -> {
                if (name.equals("markDelivered")) {
                    connection.commit();
                    throw new java.sql.SQLException("connection lost after commit");
                }
            });
            assertThrows(dev.vorosilov.foliasafeauction.core.db.StorageException.class,
                    () -> fx.reconciler.reconcile(s.buyer()));
            fx.db.setBeforeCommitHook(null);

            fx.reconciler.reconcile(s.buyer()); // the database is back; the player joins or runs /ah claim

            assertEquals(1, fx.inventory.count(s.buyer(), PRIZE), "the buyer paid, so the item must arrive");
            assertEquals(0, fx.deliveries.pendingCount(s.buyer()));
        }
    }

    @Test
    void restartWhileTheDatabaseIsDownNeverLosesTheTakenBackItem(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) {
        java.nio.file.Path journalFile = dir.resolve("requeue.journal");
        try (Fixtures fx = Fixtures.create(6, 0, 36,
                new dev.vorosilov.foliasafeauction.core.delivery.FileRequeueJournal(journalFile))) {
            UUID seller = fx.player(0);
            UUID buyer = fx.player(10_000);
            UUID listing = fx.listing(seller, 2_500, PRIZE, Duration.ofHours(1));
            fx.auction.buy(buyer, listing);
            // Ambiguous commit of the delivery record, and the database stays unreachable for the reset as well.
            fx.db.setBeforeCommitHook((name, connection) -> {
                if (name.equals("markDelivered")) {
                    connection.commit();
                    throw new java.sql.SQLException("connection lost after commit");
                }
                if (name.equals("requeue")) {
                    connection.abort(Runnable::run);
                }
            });
            assertThrows(dev.vorosilov.foliasafeauction.core.db.StorageException.class,
                    () -> fx.reconciler.reconcile(buyer));
            assertEquals(0, fx.inventory.count(buyer, PRIZE), "the item was taken back");

            // The Minecraft server is restarted while the database is still down: a new process, a new service.
            var afterRestart = fx.restart(new dev.vorosilov.foliasafeauction.core.delivery.FileRequeueJournal(journalFile));
            fx.db.setBeforeCommitHook(null); // the database is back
            fx.restarted.flushRequeue(); // what onEnable does before any player can join
            afterRestart.reconcile(buyer);

            assertEquals(1, fx.inventory.count(buyer, PRIZE), "the buyer paid, so the item must still arrive");
            assertEquals(0, fx.deliveries.pendingCount(buyer));
        }
    }
}
