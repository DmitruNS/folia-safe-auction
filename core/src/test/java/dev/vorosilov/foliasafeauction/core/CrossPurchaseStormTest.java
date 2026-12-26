package dev.vorosilov.foliasafeauction.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

import dev.vorosilov.foliasafeauction.core.auction.BuyResult;
import dev.vorosilov.foliasafeauction.core.support.Concurrent;
import dev.vorosilov.foliasafeauction.core.support.Fixtures;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.Callable;
import org.junit.jupiter.api.Test;

/** Test 6: opposite purchases at once must queue on the account locks, not deadlock or fail. */
class CrossPurchaseStormTest {

    private static final long PRICE = 100;

    @Test
    void aBuysFromBWhileBBuysFromA() {
        try (Fixtures fx = Fixtures.create(48)) {
            UUID a = fx.player(100_000);
            UUID b = fx.player(100_000);
            List<Callable<BuyResult>> tasks = new ArrayList<>();
            for (int i = 0; i < 20; i++) {
                UUID fromA = fx.listing(a, PRICE);
                UUID fromB = fx.listing(b, PRICE);
                tasks.add(() -> fx.auction.buy(b, fromA));
                tasks.add(() -> fx.auction.buy(a, fromB));
            }

            List<BuyResult> results = Concurrent.runTogether(tasks);

            results.forEach(r -> assertInstanceOf(BuyResult.Bought.class, r));
            assertEquals(40, fx.scalar("SELECT COUNT(*) FROM listings WHERE status = 'SOLD'"));
            assertEquals(40, fx.scalar("SELECT COUNT(*) FROM deliveries WHERE reason = 'PURCHASE'"));
            assertEquals(100_000, fx.economy.balance(a), "equal purchases both ways net to zero");
            assertEquals(100_000, fx.economy.balance(b));
            fx.assertMoneyInvariants();
            fx.assertListingInvariants();
        }
    }

    @Test
    void sixPlayersBuyFromEachOtherAtRandom() {
        try (Fixtures fx = Fixtures.create(64)) {
            List<UUID> players = fx.players(6, 50_000);
            Random random = new Random(20261226L);
            List<Callable<BuyResult>> tasks = new ArrayList<>();
            for (UUID seller : players) {
                for (int i = 0; i < 12; i++) {
                    UUID listing = fx.listing(seller, PRICE + random.nextInt(50));
                    UUID buyer;
                    do {
                        buyer = players.get(random.nextInt(players.size()));
                    } while (buyer.equals(seller));
                    UUID chosen = buyer;
                    tasks.add(() -> fx.auction.buy(chosen, listing));
                }
            }

            List<BuyResult> results = Concurrent.runTogether(tasks);

            results.forEach(r -> assertInstanceOf(BuyResult.Bought.class, r));
            assertEquals(72, fx.scalar("SELECT COUNT(*) FROM listings WHERE status = 'SOLD'"));
            assertEquals(300_000, fx.totalBalances());
            fx.assertMoneyInvariants();
            fx.assertListingInvariants();
        }
    }
}
