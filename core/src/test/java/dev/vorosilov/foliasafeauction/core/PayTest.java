package dev.vorosilov.foliasafeauction.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.vorosilov.foliasafeauction.core.money.PayResult;
import dev.vorosilov.foliasafeauction.core.support.Concurrent;
import dev.vorosilov.foliasafeauction.core.support.Fixtures;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.Callable;
import org.junit.jupiter.api.Test;

/** Test 9: /pay. */
class PayTest {

    @Test
    void paymentMovesMoneyAndWritesTheJournal() {
        try (Fixtures fx = Fixtures.create(4)) {
            UUID alice = fx.player(1_000);
            UUID bob = fx.player(0);

            assertEquals(new PayResult.Paid(250), fx.economy.pay(alice, bob, 250));

            assertEquals(750, fx.economy.balance(alice));
            assertEquals(250, fx.economy.balance(bob));
            assertEquals(1, fx.scalar("SELECT COUNT(*) FROM ledger WHERE kind = 'PAY' AND amount = 250"));
            fx.assertMoneyInvariants();
        }
    }

    @Test
    void zeroNegativeAndSelfPaymentsAreRefusedWithoutAnyChange() {
        try (Fixtures fx = Fixtures.create(4)) {
            UUID alice = fx.player(1_000);
            UUID bob = fx.player(1_000);
            long journalBefore = fx.scalar("SELECT COUNT(*) FROM ledger");

            assertInstanceOf(PayResult.InvalidAmount.class, fx.economy.pay(alice, bob, 0));
            assertInstanceOf(PayResult.InvalidAmount.class, fx.economy.pay(alice, bob, -1));
            assertInstanceOf(PayResult.InvalidAmount.class, fx.economy.pay(alice, bob, Long.MIN_VALUE));
            assertInstanceOf(PayResult.SelfPayment.class, fx.economy.pay(alice, alice, 10));

            assertEquals(1_000, fx.economy.balance(alice));
            assertEquals(1_000, fx.economy.balance(bob));
            assertEquals(journalBefore, fx.scalar("SELECT COUNT(*) FROM ledger"));
            fx.assertMoneyInvariants();
        }
    }

    @Test
    void overdraftIsRefusedAndBalanceNeverGoesNegative() {
        try (Fixtures fx = Fixtures.create(4)) {
            UUID alice = fx.player(100);
            UUID bob = fx.player(0);

            PayResult.InsufficientFunds refused =
                    assertInstanceOf(PayResult.InsufficientFunds.class, fx.economy.pay(alice, bob, 101));

            assertEquals(100, refused.balance());
            assertEquals(100, fx.economy.balance(alice));
            assertEquals(0, fx.economy.balance(bob));
            fx.assertMoneyInvariants();
        }
    }

    @Test
    void theDatabaseItselfRejectsANegativeBalance() {
        try (Fixtures fx = Fixtures.create(4)) {
            UUID alice = fx.player(100);
            Throwable failure = assertThrows(RuntimeException.class, () -> fx.db.withConnection("direct", c -> {
                try (var ps = c.prepareStatement("UPDATE accounts SET balance = -1 WHERE player = ?")) {
                    ps.setString(1, alice.toString());
                    return ps.executeUpdate();
                }
            }));
            assertInstanceOf(SQLException.class, failure.getCause());
            assertEquals(100, fx.economy.balance(alice));
        }
    }

    @Test
    void parallelDrainSpendsTheBalanceExactlyOnce() {
        try (Fixtures fx = Fixtures.create(24)) {
            UUID payer = fx.player(1_000);
            UUID sink = fx.player(0);
            List<Callable<PayResult>> tasks = new ArrayList<>();
            for (int i = 0; i < 20; i++) {
                tasks.add(() -> fx.economy.pay(payer, sink, 100));
            }

            List<PayResult> results = Concurrent.runTogether(tasks);

            assertEquals(10, results.stream().filter(PayResult.Paid.class::isInstance).count());
            assertEquals(10, results.stream().filter(PayResult.InsufficientFunds.class::isInstance).count());
            assertEquals(0, fx.economy.balance(payer));
            assertEquals(1_000, fx.economy.balance(sink));
            fx.assertMoneyInvariants();
        }
    }

    @Test
    void randomParallelTransfersConserveMoney() {
        try (Fixtures fx = Fixtures.create(48)) {
            List<UUID> players = fx.players(8, 5_000);
            Random random = new Random(26122026L);
            List<Callable<PayResult>> tasks = new ArrayList<>();
            for (int i = 0; i < 160; i++) {
                UUID from = players.get(random.nextInt(players.size()));
                UUID to = players.get(random.nextInt(players.size()));
                long amount = 1 + random.nextInt(2_500);
                tasks.add(() -> fx.economy.pay(from, to, amount));
            }

            List<PayResult> results = Concurrent.runTogether(tasks);

            assertTrue(results.stream().anyMatch(PayResult.Paid.class::isInstance));
            assertEquals(40_000, fx.totalBalances());
            fx.assertMoneyInvariants();
        }
    }
}
