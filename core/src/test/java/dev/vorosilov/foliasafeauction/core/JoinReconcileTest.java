package dev.vorosilov.foliasafeauction.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.vorosilov.foliasafeauction.core.auction.AuctionService.Settlement;
import dev.vorosilov.foliasafeauction.core.inventory.PlayerReconciler.JoinOutcome;
import dev.vorosilov.foliasafeauction.core.support.FakeInventory;
import dev.vorosilov.foliasafeauction.core.support.Fixtures;
import java.time.Duration;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** What the join-time pass reports when the database is down. */
class JoinReconcileTest {

    private static final byte[] ITEM = FakeInventory.item("enchanted-pickaxe");

    private static void rename(Fixtures fx, String from, String to) {
        fx.db.withConnection("rename", c -> {
            try (var st = c.createStatement()) {
                st.execute("RENAME TABLE " + from + " TO " + to);
            }
            return null;
        });
    }

    @Test
    void sellerRejoiningWhileTheDatabaseIsDownIsToldTheLotIsUnresolved() {
        try (Fixtures fx = Fixtures.create(4)) {
            UUID seller = fx.player(0);
            fx.inventory.giveInHand(seller, ITEM);
            UUID lot = UUID.randomUUID();
            byte[] held = fx.inventory.holdForEscrow(seller, lot).orElseThrow();
            fx.auction.insertListing(lot, seller, held, 900, Duration.ofHours(1)); // ACTIVE, item still tagged
            fx.inventory.crash();
            rename(fx, "listings", "listings_away"); // the database is "down" for lot look-ups

            JoinOutcome outcome = fx.reconciler.reconcileOnJoin(seller);

            assertTrue(outcome.unresolvedEscrows().contains(lot),
                    "the join pass must hand the lot over for settling and keep the player frozen");
            assertEquals(1, fx.inventory.countTagged(seller), "nothing may be decided without the database");

            rename(fx, "listings_away", "listings");
            assertEquals(Settlement.ABANDONED, fx.auction.settleFailedListing(seller, lot, fx.inventory));
            assertEquals(1, fx.inventory.count(seller, ITEM));
            assertEquals(0, fx.inventory.countTagged(seller));
        }
    }

    @Test
    void databaseDownBeforeAnyItemWasHandedOutIsReportedAsPlainStorageFailure() {
        try (Fixtures fx = Fixtures.create(4)) {
            UUID seller = fx.player(0);
            UUID buyer = fx.player(5_000);
            fx.auction.buy(buyer, fx.listing(seller, 100, ITEM, Duration.ofHours(1)));
            rename(fx, "deliveries", "deliveries_away");

            JoinOutcome outcome = fx.reconciler.reconcileOnJoin(buyer);

            assertTrue(outcome.storageFailure());
            assertEquals(false, outcome.itemTakenBack(), "nothing was taken from the inventory, so no 'went back' message");
            assertEquals(0, fx.inventory.count(buyer, ITEM));
        }
    }

    @Test
    void anItemTakenBackIsReportedAsSuch() {
        try (Fixtures fx = Fixtures.create(4)) {
            UUID seller = fx.player(0);
            UUID buyer = fx.player(5_000);
            fx.auction.buy(buyer, fx.listing(seller, 100, ITEM, Duration.ofHours(1)));
            fx.db.setBeforeCommitHook((name, connection) -> {
                if (name.equals("markDelivered")) {
                    connection.abort(Runnable::run);
                }
            });

            JoinOutcome outcome = fx.reconciler.reconcileOnJoin(buyer);
            fx.db.setBeforeCommitHook(null);

            assertTrue(outcome.itemTakenBack());
            assertEquals(0, fx.inventory.count(buyer, ITEM));
            assertEquals(1, fx.reconciler.reconcileOnJoin(buyer).report().delivered(), "and it comes again from the queue");
        }
    }
}
