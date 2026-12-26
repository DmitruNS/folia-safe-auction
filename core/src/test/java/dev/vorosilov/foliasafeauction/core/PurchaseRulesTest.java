package dev.vorosilov.foliasafeauction.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

import dev.vorosilov.foliasafeauction.core.auction.BuyResult;
import dev.vorosilov.foliasafeauction.core.db.StorageException;
import dev.vorosilov.foliasafeauction.core.support.FakeInventory;
import dev.vorosilov.foliasafeauction.core.support.Fixtures;
import java.time.Duration;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** Tests 2 and 3, plus the other refusals of a purchase. */
class PurchaseRulesTest {

    @Test
    void insufficientFundsLeavesListingActiveAndBalancesUntouched() {
        try (Fixtures fx = Fixtures.create(4)) {
            UUID seller = fx.player(100);
            UUID buyer = fx.player(999);
            UUID listing = fx.listing(seller, 1_000);

            BuyResult result = fx.auction.buy(buyer, listing);

            BuyResult.InsufficientFunds poor = assertInstanceOf(BuyResult.InsufficientFunds.class, result);
            assertEquals(999, poor.balance());
            assertEquals(1_000, poor.required());
            assertEquals("ACTIVE", fx.text("SELECT status FROM listings WHERE id = ?", listing));
            assertEquals(0, fx.scalar("SELECT COUNT(*) FROM deliveries"));
            assertEquals(999, fx.economy.balance(buyer));
            assertEquals(100, fx.economy.balance(seller));
            fx.assertMoneyInvariants();
        }
    }

    @Test
    void connectionDyingBeforeCommitChangesNothing() {
        try (Fixtures fx = Fixtures.create(4)) {
            UUID seller = fx.player(0);
            UUID buyer = fx.player(5_000);
            UUID listing = fx.listing(seller, 1_000);

            // The "crash": the socket is cut after every statement ran but before COMMIT is sent.
            fx.db.setBeforeCommitHook((name, connection) -> {
                if (name.equals("buy")) {
                    connection.abort(Runnable::run);
                }
            });
            assertThrows(StorageException.class, () -> fx.auction.buy(buyer, listing));
            fx.db.setBeforeCommitHook(null);

            assertEquals("ACTIVE", fx.text("SELECT status FROM listings WHERE id = ?", listing));
            assertEquals(null, fx.text("SELECT buyer FROM listings WHERE id = ?", listing));
            assertEquals(5_000, fx.economy.balance(buyer));
            assertEquals(0, fx.economy.balance(seller));
            assertEquals(0, fx.scalar("SELECT COUNT(*) FROM deliveries"));
            assertEquals(0, fx.scalar("SELECT COUNT(*) FROM ledger WHERE kind = 'PURCHASE'"));
            fx.assertMoneyInvariants();

            // Nothing is stuck: the same purchase works afterwards.
            assertInstanceOf(BuyResult.Bought.class, fx.auction.buy(buyer, listing));
            fx.assertMoneyInvariants();
            fx.assertListingInvariants();
        }
    }

    @Test
    void ownListingCannotBeBought() {
        try (Fixtures fx = Fixtures.create(4)) {
            UUID seller = fx.player(5_000);
            UUID listing = fx.listing(seller, 1_000);

            assertInstanceOf(BuyResult.OwnListing.class, fx.auction.buy(seller, listing));

            assertEquals("ACTIVE", fx.text("SELECT status FROM listings WHERE id = ?", listing));
            assertEquals(5_000, fx.economy.balance(seller));
        }
    }

    @Test
    void expiredOrUnknownListingIsGone() throws Exception {
        try (Fixtures fx = Fixtures.create(4)) {
            UUID seller = fx.player(0);
            UUID buyer = fx.player(5_000);
            UUID shortLived = fx.listing(seller, 1_000, FakeInventory.item("x"), Duration.ofMillis(100));
            Thread.sleep(300);

            assertInstanceOf(BuyResult.AlreadySoldOrGone.class, fx.auction.buy(buyer, shortLived),
                    "past expires_at, even before the sweeper ran");
            assertInstanceOf(BuyResult.AlreadySoldOrGone.class, fx.auction.buy(buyer, UUID.randomUUID()));
            assertEquals(5_000, fx.economy.balance(buyer));
            fx.assertMoneyInvariants();
        }
    }

    @Test
    void commissionIsTakenOnceAndJournalled() {
        try (Fixtures fx = Fixtures.create(4, 250, 36)) { // 2.5%
            UUID seller = fx.player(0);
            UUID buyer = fx.player(5_000);
            UUID listing = fx.listing(seller, 1_999);

            BuyResult.Bought bought = assertInstanceOf(BuyResult.Bought.class, fx.auction.buy(buyer, listing));

            assertEquals(49, bought.fee());
            assertEquals(5_000 - 1_999, fx.economy.balance(buyer));
            assertEquals(1_999 - 49, fx.economy.balance(seller));
            assertEquals(49, fx.scalar("SELECT SUM(amount) FROM ledger WHERE kind = 'FEE'"));
            fx.assertMoneyInvariants();
        }
    }
}
