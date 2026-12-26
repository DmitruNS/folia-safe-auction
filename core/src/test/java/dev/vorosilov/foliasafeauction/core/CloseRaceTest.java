package dev.vorosilov.foliasafeauction.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.vorosilov.foliasafeauction.core.auction.BuyResult;
import dev.vorosilov.foliasafeauction.core.auction.CloseResult;
import dev.vorosilov.foliasafeauction.core.support.Concurrent;
import dev.vorosilov.foliasafeauction.core.support.FakeInventory;
import dev.vorosilov.foliasafeauction.core.support.Fixtures;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ThreadLocalRandom;
import org.junit.jupiter.api.Test;

/** Test 7: a purchase racing a cancel or an expiry has exactly one winner and the item goes to exactly one side. */
class CloseRaceTest {

    private static final long PRICE = 700;
    private static final long START = 3_000;
    private static final int ROUNDS = 30;

    @Test
    void buyAgainstCancel() {
        try (Fixtures fx = Fixtures.create(16)) {
            UUID seller = fx.player(0);
            UUID buyer = fx.player(START * ROUNDS);
            int bought = 0;
            int cancelled = 0;
            for (int round = 0; round < ROUNDS; round++) {
                byte[] item = FakeInventory.item("round-" + round);
                UUID listing = fx.listing(seller, PRICE, item, Duration.ofHours(1));

                List<Object> outcome = Concurrent.runTogether(List.<Callable<Object>>of(
                        () -> fx.auction.buy(buyer, listing),
                        () -> fx.auction.cancel(seller, listing)));

                boolean buyWon = outcome.get(0) instanceof BuyResult.Bought;
                boolean cancelWon = outcome.get(1) instanceof CloseResult.Cancelled;
                assertTrue(buyWon ^ cancelWon, "exactly one side wins, got " + outcome);
                assertEquals(buyWon ? "SOLD" : "CANCELLED", fx.text("SELECT status FROM listings WHERE id = ?", listing));
                assertEquals(buyWon ? 1 : 0, fx.deliveryCount(listing, "PURCHASE"));
                assertEquals(buyWon ? 0 : 1, fx.deliveryCount(listing, "RETURN"));
                bought += buyWon ? 1 : 0;
                cancelled += cancelWon ? 1 : 0;

                fx.reconciler.reconcile(buyer);
                fx.reconciler.reconcile(seller);
                assertEquals(buyWon ? 1 : 0, fx.inventory.count(buyer, item), "item with the buyer only if sold");
                assertEquals(buyWon ? 0 : 1, fx.inventory.count(seller, item), "item back with the seller otherwise");
            }
            assertEquals(ROUNDS, bought + cancelled);
            assertEquals(PRICE * bought, fx.economy.balance(seller));
            fx.assertMoneyInvariants();
            fx.assertListingInvariants();
        }
    }

    @Test
    void buyAgainstExpiry() {
        try (Fixtures fx = Fixtures.create(16)) {
            UUID seller = fx.player(0);
            UUID buyer = fx.player(START * ROUNDS);
            int sold = 0;
            int expired = 0;
            for (int round = 0; round < ROUNDS; round++) {
                byte[] item = FakeInventory.item("expiring-" + round);
                UUID listing = fx.listing(seller, PRICE, item, Duration.ofMillis(120));
                long buyAfterMillis = 60 + ThreadLocalRandom.current().nextLong(120);

                List<Object> outcome = Concurrent.runTogether(List.<Callable<Object>>of(
                        () -> {
                            Thread.sleep(buyAfterMillis);
                            return fx.auction.buy(buyer, listing);
                        },
                        () -> {
                            // The timer: sweeps until this listing is closed by someone.
                            long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
                            while (fx.text("SELECT status FROM listings WHERE id = ?", listing).equals("ACTIVE")
                                    && System.nanoTime() < deadline) {
                                fx.auction.expireDue();
                                Thread.sleep(3);
                            }
                            return "swept";
                        }));

                boolean buyWon = outcome.get(0) instanceof BuyResult.Bought;
                String status = fx.text("SELECT status FROM listings WHERE id = ?", listing);
                assertEquals(buyWon ? "SOLD" : "EXPIRED", status);
                assertEquals(buyWon ? 1 : 0, fx.deliveryCount(listing, "PURCHASE"));
                assertEquals(buyWon ? 0 : 1, fx.deliveryCount(listing, "RETURN"));
                sold += buyWon ? 1 : 0;
                expired += buyWon ? 0 : 1;

                fx.reconciler.reconcile(buyer);
                fx.reconciler.reconcile(seller);
                assertEquals(buyWon ? 1 : 0, fx.inventory.count(buyer, item));
                assertEquals(buyWon ? 0 : 1, fx.inventory.count(seller, item));
            }
            assertEquals(ROUNDS, sold + expired);
            assertEquals(PRICE * sold, fx.economy.balance(seller));
            fx.assertMoneyInvariants();
            fx.assertListingInvariants();
        }
    }

    @Test
    void expirySweepQueuesOneReturnAndIsIdempotent() throws Exception {
        try (Fixtures fx = Fixtures.create(8)) {
            UUID seller = fx.player(0);
            byte[] item = FakeInventory.item("old-boots");
            UUID listing = fx.listing(seller, 100, item, Duration.ofMillis(80));
            Thread.sleep(250);

            // Two servers sweeping at once: one close, one delivery.
            List<java.util.Set<UUID>> sweeps = Concurrent.runTogether(List.<Callable<java.util.Set<UUID>>>of(
                    fx.auction::expireDue, fx.auction::expireDue, fx.auction::expireDue));

            assertEquals(1, sweeps.stream().filter(s -> s.contains(seller)).count());
            assertEquals("EXPIRED", fx.text("SELECT status FROM listings WHERE id = ?", listing));
            assertEquals(1, fx.deliveryCount(listing, "RETURN"));
            assertTrue(fx.auction.expireDue().isEmpty());
            fx.reconciler.reconcile(seller);
            assertEquals(1, fx.inventory.count(seller, item));
        }
    }
}
