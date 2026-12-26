package dev.vorosilov.foliasafeauction.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.vorosilov.foliasafeauction.core.auction.ListResult;
import dev.vorosilov.foliasafeauction.core.support.FakeInventory;
import dev.vorosilov.foliasafeauction.core.support.Fixtures;
import java.time.Duration;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** Test 8: every window of the put-up-for-sale sequence, in both directions of the join-time check. */
class EscrowCrashTest {

    private static final byte[] ITEM = FakeInventory.item("enchanted-pickaxe");

    @Test
    void successfulListingMovesTheItemIntoTheLot() {
        try (Fixtures fx = Fixtures.create(4)) {
            UUID seller = fx.player(0);
            fx.inventory.giveInHand(seller, ITEM);

            ListResult result = fx.auction.list(seller, 900, fx.inventory);

            UUID id = assertInstanceOf(ListResult.Listed.class, result).listingId();
            assertEquals("ACTIVE", fx.text("SELECT status FROM listings WHERE id = ?", id));
            assertEquals(0, fx.inventory.count(seller, ITEM), "item left the inventory");
            assertEquals(0, fx.inventory.countTagged(seller));
            assertEquals(1, fx.scalar("SELECT COUNT(*) FROM listings WHERE item = ?", ITEM));
        }
    }

    @Test
    void emptyHandSellsNothing() {
        try (Fixtures fx = Fixtures.create(4)) {
            UUID seller = fx.player(0);
            assertInstanceOf(ListResult.NothingToSell.class, fx.auction.list(seller, 900, fx.inventory));
            assertEquals(0, fx.scalar("SELECT COUNT(*) FROM listings"));
        }
    }

    @Test
    void crashAfterMarkingBeforeTheInsertLeavesTheItemWithTheSeller() {
        try (Fixtures fx = Fixtures.create(4)) {
            UUID seller = fx.player(0);
            fx.inventory.giveInHand(seller, ITEM);
            UUID escrowId = UUID.randomUUID();
            assertTrue(fx.inventory.holdForEscrow(seller, escrowId).isPresent()); // step 1, then the process dies
            fx.inventory.crash();
            assertEquals(1, fx.inventory.countTagged(seller));
            assertEquals(0, fx.scalar("SELECT COUNT(*) FROM listings"));

            fx.reconciler.reconcile(seller);

            assertEquals(1, fx.inventory.count(seller, ITEM), "item stays with the seller");
            assertEquals(0, fx.inventory.countTagged(seller), "marker removed");
            assertEquals(0, fx.scalar("SELECT COUNT(*) FROM listings"));
        }
    }

    @Test
    void crashAfterTheInsertBeforeTakingTheItemRemovesTheLeftoverCopy() {
        try (Fixtures fx = Fixtures.create(4)) {
            UUID seller = fx.player(0);
            fx.inventory.giveInHand(seller, ITEM);
            UUID escrowId = UUID.randomUUID();
            byte[] held = fx.inventory.holdForEscrow(seller, escrowId).orElseThrow();       // step 1
            fx.auction.insertListing(escrowId, seller, held, 900, Duration.ofHours(1));     // step 2, then the process dies
            fx.inventory.crash();
            assertEquals(1, fx.inventory.count(seller, ITEM), "both the lot and the inventory hold the item right now");

            fx.reconciler.reconcile(seller);

            assertEquals(0, fx.inventory.count(seller, ITEM), "the copy in the inventory is removed");
            assertEquals("ACTIVE", fx.text("SELECT status FROM listings WHERE id = ?", escrowId));
            assertEquals(1, fx.scalar("SELECT COUNT(*) FROM listings WHERE item = ?", ITEM), "the lot keeps the one copy");
        }
    }

    @Test
    void failedInsertAtCommitReleasesTheItem() {
        try (Fixtures fx = Fixtures.create(4)) {
            UUID seller = fx.player(0);
            fx.inventory.giveInHand(seller, ITEM);
            fx.db.setBeforeCommitHook((name, connection) -> {
                if (name.equals("insertListing")) {
                    connection.abort(Runnable::run);
                }
            });

            ListResult result = fx.auction.list(seller, 900, fx.inventory);
            fx.db.setBeforeCommitHook(null);

            assertEquals(ListResult.Reason.STORAGE, assertInstanceOf(ListResult.Failed.class, result).reason());
            assertEquals(1, fx.inventory.count(seller, ITEM));
            assertEquals(0, fx.inventory.countTagged(seller));
            assertEquals(0, fx.scalar("SELECT COUNT(*) FROM listings"));
        }
    }

    @Test
    void itemMovingAwayDuringTheWindowCancelsTheListing() {
        try (Fixtures fx = Fixtures.create(4)) {
            UUID seller = fx.player(0);
            fx.inventory.giveInHand(seller, ITEM);
            fx.inventory.setEscrowItemMovesAway(true);

            ListResult result = fx.auction.list(seller, 900, fx.inventory);

            assertEquals(ListResult.Reason.ESCROW_LOST, assertInstanceOf(ListResult.Failed.class, result).reason());
            assertEquals(0, fx.scalar("SELECT COUNT(*) FROM listings WHERE status = 'ACTIVE'"),
                    "no active lot without an item behind it");
            assertEquals(0, fx.scalar("SELECT COUNT(*) FROM deliveries"), "nothing is returned: the item never left the player");
        }
    }

    @Test
    void playerLeavingInTheWindowKeepsTheItemAfterTheListingWasAbandoned() {
        try (Fixtures fx = Fixtures.create(4)) {
            UUID seller = fx.player(0);
            fx.inventory.giveInHand(seller, ITEM);
            fx.inventory.setGoOfflineAfterHold(true); // quits after the tag was saved, before the item is taken

            ListResult result = fx.auction.list(seller, 900, fx.inventory);
            assertEquals(ListResult.Reason.ESCROW_LOST, assertInstanceOf(ListResult.Failed.class, result).reason());
            assertEquals(1, fx.scalar("SELECT COUNT(*) FROM listings WHERE status = 'CANCELLED'"));
            assertEquals(0, fx.scalar("SELECT COUNT(*) FROM deliveries"), "abandoned lot has no return delivery");

            fx.inventory.setGoOfflineAfterHold(false);
            fx.inventory.setOffline(seller, false);
            fx.reconciler.reconcile(seller); // the player logs in again

            assertEquals(1, fx.inventory.count(seller, ITEM), "the item must still be with the seller");
            assertEquals(0, fx.inventory.countTagged(seller));
        }
    }

    @Test
    void schedulerTimeoutWhileTakingTheItemNeverLeavesAnActiveLotBehindACopy() {
        try (Fixtures fx = Fixtures.create(4)) {
            UUID seller = fx.player(0);
            UUID buyer = fx.player(5_000);
            fx.inventory.giveInHand(seller, ITEM);
            fx.inventory.setRemoveEscrowTimesOut(true);

            ListResult result = org.junit.jupiter.api.Assertions.assertDoesNotThrow(
                    () -> fx.auction.list(seller, 900, fx.inventory));

            assertInstanceOf(ListResult.Failed.class, result);
            assertEquals(0, fx.scalar("SELECT COUNT(*) FROM listings WHERE status = 'ACTIVE'"),
                    "the seller still holds the item, so the lot must not be for sale");
            if (fx.scalar("SELECT COUNT(*) FROM listings") > 0) {
                UUID lot = UUID.fromString(fx.text("SELECT id FROM listings"));
                assertInstanceOf(dev.vorosilov.foliasafeauction.core.auction.BuyResult.AlreadySoldOrGone.class,
                        fx.auction.buy(buyer, lot));
            }
            assertEquals(5_000, fx.economy.balance(buyer));
            fx.inventory.setRemoveEscrowTimesOut(false);
            fx.reconciler.reconcile(seller);
            assertEquals(1, fx.inventory.count(seller, ITEM));
            assertEquals(0, fx.inventory.countTagged(seller));
        }
    }

    @Test
    void storageDownWhileSettlingLeavesTheLotUnresolvedUntilTheDatabaseAnswers() {
        try (Fixtures fx = Fixtures.create(4)) {
            UUID seller = fx.player(0);
            fx.inventory.giveInHand(seller, ITEM);
            fx.inventory.setRemoveEscrowTimesOut(true);
            fx.db.setBeforeCommitHook((name, connection) -> {
                if (name.equals("abandon")) {
                    connection.abort(Runnable::run);
                }
            });

            ListResult result = fx.auction.list(seller, 900, fx.inventory);

            UUID lot = assertInstanceOf(ListResult.Unresolved.class, result).listingId();
            assertEquals("ACTIVE", fx.text("SELECT status FROM listings WHERE id = ?", lot));

            fx.db.setBeforeCommitHook(null);
            fx.inventory.setRemoveEscrowTimesOut(false);
            assertEquals(dev.vorosilov.foliasafeauction.core.auction.AuctionService.Settlement.ABANDONED,
                    fx.auction.settleFailedListing(seller, lot, fx.inventory));

            assertEquals("CANCELLED", fx.text("SELECT status FROM listings WHERE id = ?", lot));
            assertEquals(1, fx.inventory.count(seller, ITEM));
            assertEquals(0, fx.inventory.countTagged(seller));
        }
    }

    @Test
    void lotSoldWhileTheSellerCopyIsStillThereGetsTheCopyRemovedOnSettle() {
        try (Fixtures fx = Fixtures.create(4)) {
            UUID seller = fx.player(0);
            UUID buyer = fx.player(5_000);
            fx.inventory.giveInHand(seller, ITEM);
            UUID escrowId = UUID.randomUUID();
            byte[] held = fx.inventory.holdForEscrow(seller, escrowId).orElseThrow();
            fx.auction.insertListing(escrowId, seller, held, 900, Duration.ofHours(1));
            assertInstanceOf(dev.vorosilov.foliasafeauction.core.auction.BuyResult.Bought.class,
                    fx.auction.buy(buyer, escrowId));

            assertEquals(dev.vorosilov.foliasafeauction.core.auction.AuctionService.Settlement.ITEM_REMOVED,
                    fx.auction.settleFailedListing(seller, escrowId, fx.inventory));

            assertEquals(0, fx.inventory.count(seller, ITEM), "the seller no longer keeps a copy of the sold item");
        }
    }

    @Test
    void laggingRegionNeverDeletesTheItemOfAnAbandonedListingAfterTheTimeout() {
        try (Fixtures fx = Fixtures.create(4)) {
            UUID seller = fx.player(0);
            fx.inventory.giveInHand(seller, ITEM);
            fx.inventory.setLagging(true); // the entity scheduler queues the removal but does not run it in time

            ListResult result = fx.auction.list(seller, 900, fx.inventory);
            assertEquals(ListResult.Reason.ESCROW_LOST, assertInstanceOf(ListResult.Failed.class, result).reason());
            assertEquals(1, fx.scalar("SELECT COUNT(*) FROM listings WHERE status = 'CANCELLED'"));

            fx.inventory.setLagging(false);
            fx.inventory.runStaleTasks(); // the region finally runs what was queued
            fx.reconciler.reconcile(seller);

            assertEquals(1, fx.inventory.count(seller, ITEM), "the item must not vanish with the lot cancelled");
            assertEquals(0, fx.inventory.countTagged(seller));
        }
    }

    @Test
    void settlingKeepsTryingForLongerThanAMinuteWhileTheDatabaseIsDown() {
        try (Fixtures fx = Fixtures.create(4)) {
            UUID seller = fx.player(0);
            fx.inventory.giveInHand(seller, ITEM);
            UUID escrowId = UUID.randomUUID();
            byte[] held = fx.inventory.holdForEscrow(seller, escrowId).orElseThrow();
            fx.auction.insertListing(escrowId, seller, held, 900, Duration.ofHours(1));
            java.util.concurrent.atomic.AtomicInteger rounds = new java.util.concurrent.atomic.AtomicInteger();
            fx.db.setBeforeCommitHook((name, connection) -> {
                if (name.equals("abandon") && rounds.get() < 25) {
                    connection.abort(Runnable::run);
                }
            });

            var outcome = fx.auction.settleUntilResolved(seller, escrowId, fx.inventory,
                    () -> rounds.incrementAndGet() > 0, millis -> { });

            assertEquals(dev.vorosilov.foliasafeauction.core.auction.AuctionService.Settlement.ABANDONED, outcome,
                    "the lot must be settled as soon as the database answers, however long that takes");
            assertEquals("CANCELLED", fx.text("SELECT status FROM listings WHERE id = ?", escrowId));
        }
    }
}
