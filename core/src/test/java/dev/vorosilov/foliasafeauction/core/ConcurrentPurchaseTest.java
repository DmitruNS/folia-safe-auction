package dev.vorosilov.foliasafeauction.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

import dev.vorosilov.foliasafeauction.core.auction.BuyResult;
import dev.vorosilov.foliasafeauction.core.support.Concurrent;
import dev.vorosilov.foliasafeauction.core.support.FakeInventory;
import dev.vorosilov.foliasafeauction.core.support.Fixtures;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Test 1: N buyers, one listing, same instant. */
class ConcurrentPurchaseTest {

    private static final long PRICE = 1_500;
    private static final long START_BALANCE = 5_000;

    @ParameterizedTest(name = "{0} simultaneous buyers")
    @ValueSource(ints = {2, 8, 32})
    void exactlyOneBuyerWins(int buyerCount) {
        try (Fixtures fx = Fixtures.create(buyerCount + 4)) {
            UUID seller = fx.player(0);
            List<UUID> buyers = fx.players(buyerCount, START_BALANCE);
            byte[] prize = FakeInventory.item("prize");
            UUID listing = fx.listing(seller, PRICE, prize, Duration.ofHours(1));
            long moneyBefore = fx.totalBalances();

            List<Callable<BuyResult>> tasks = new ArrayList<>();
            buyers.forEach(b -> tasks.add(() -> fx.auction.buy(b, listing)));
            List<BuyResult> results = Concurrent.runTogether(tasks);

            List<BuyResult.Bought> wins = results.stream()
                    .filter(BuyResult.Bought.class::isInstance).map(BuyResult.Bought.class::cast).toList();
            assertEquals(1, wins.size(), "exactly one purchase succeeds");
            results.stream().filter(r -> !(r instanceof BuyResult.Bought))
                    .forEach(r -> assertInstanceOf(BuyResult.AlreadySoldOrGone.class, r));

            UUID winner = UUID.fromString(fx.text("SELECT buyer FROM listings WHERE id = ?", listing));
            assertEquals("SOLD", fx.text("SELECT status FROM listings WHERE id = ?", listing));
            assertEquals(1, fx.deliveryCount(listing, "PURCHASE"), "one PURCHASE delivery");
            assertEquals(0, fx.deliveryCount(listing, "RETURN"));
            assertEquals(winner.toString(), fx.text("SELECT player FROM deliveries WHERE listing_id = ?", listing));
            assertEquals(1, fx.scalar("SELECT COUNT(*) FROM ledger WHERE listing_id = ? AND kind = 'PURCHASE'", listing));

            long debited = buyers.stream().filter(b -> fx.economy.balance(b) == START_BALANCE - PRICE).count();
            assertEquals(1, debited, "exactly one buyer was charged");
            assertEquals(START_BALANCE - PRICE, fx.economy.balance(winner));
            assertEquals(PRICE, fx.economy.balance(seller), "seller credited once");
            assertEquals(moneyBefore, fx.totalBalances(), "sum of balances unchanged");

            fx.assertMoneyInvariants();
            fx.assertListingInvariants();

            // The single delivery reaches the winner exactly once.
            fx.reconciler.reconcile(winner);
            assertEquals(1, fx.scalar("SELECT COUNT(*) FROM deliveries WHERE delivered_at IS NOT NULL"));
            assertEquals(0, fx.inventory.countTagged(winner));
            assertEquals(1, fx.inventory.count(winner, prize));
        }
    }
}
