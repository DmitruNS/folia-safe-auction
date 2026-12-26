package dev.vorosilov.foliasafeauction.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import dev.vorosilov.foliasafeauction.core.db.StorageException;
import dev.vorosilov.foliasafeauction.core.delivery.DeliveryService;
import dev.vorosilov.foliasafeauction.core.delivery.RequeueJournal;
import dev.vorosilov.foliasafeauction.core.inventory.PlayerReconciler;
import dev.vorosilov.foliasafeauction.core.support.FakeInventory;
import dev.vorosilov.foliasafeauction.core.support.Fixtures;
import java.time.Duration;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** Regression (gate probe, regate 4): two servers share one database, each has its own requeue journal and its own player data. */
class MultiServerReplayTest {

    private static final byte[] PRIZE = FakeInventory.item("netherite-pickaxe");

    @Test
    void serverAReplaysItsJournalAfterServerBDeliveredTheItem() {
        RequeueJournal journalA = RequeueJournal.inMemory();
        try (Fixtures fx = Fixtures.create(6, 0, 36, journalA)) {
            UUID seller = fx.player(0);
            UUID buyer = fx.player(10_000);
            fx.auction.buy(buyer, fx.listing(seller, 2_500, PRIZE, Duration.ofHours(1)));

            // Server A: the database stops answering right while the delivery is recorded and while it is reset.
            fx.db.setBeforeCommitHook((name, connection) -> {
                if (name.equals("markDelivered") || name.equals("requeue")) {
                    connection.abort(Runnable::run);
                }
            });
            assertThrows(StorageException.class, () -> fx.reconciler.reconcile(buyer));
            fx.db.setBeforeCommitHook(null);
            assertEquals(0, fx.inventory.count(buyer, PRIZE), "A took the item back");
            assertEquals(1, journalA.pending().size(), "A still has to replay the reset");

            // The player switches to server B of the same network (own player data, own journal).
            FakeInventory inventoryB = new FakeInventory(36);
            DeliveryService deliveriesB = new DeliveryService(fx.db, RequeueJournal.inMemory());
            PlayerReconciler reconcilerB = new PlayerReconciler(fx.auction, deliveriesB, inventoryB);
            reconcilerB.reconcile(buyer); // join on B after the database came back
            assertEquals(1, inventoryB.count(buyer, PRIZE), "B gave the item");

            fx.deliveries.flushRequeue(); // A's 10 s timer replays its journal
            reconcilerB.reconcile(buyer); // /ah claim on B

            long copies = fx.inventory.count(buyer, PRIZE) + inventoryB.count(buyer, PRIZE);
            assertEquals(1, copies, "the buyer paid once, so exactly one copy may exist across servers");
        }
    }
}
