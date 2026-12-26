package dev.vorosilov.foliasafeauction.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.vorosilov.foliasafeauction.core.db.StorageException;
import dev.vorosilov.foliasafeauction.core.delivery.DeliveryReport;
import dev.vorosilov.foliasafeauction.core.delivery.DeliveryService;
import dev.vorosilov.foliasafeauction.core.inventory.PlayerReconciler;
import dev.vorosilov.foliasafeauction.core.support.FakeInventory;
import dev.vorosilov.foliasafeauction.core.support.Fixtures;
import java.time.Duration;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * {@code delivery.enabled: false}: a server of the network whose player data is not where items are collected
 * (a lobby) keeps the money and the queue but never touches an item, so a wrong server cannot make a copy.
 */
class DeliveryModeTest {

    private static final byte[] PRIZE = FakeInventory.item("elytra");

    @Test
    void aServerWithDeliveriesOffOnlyCountsTheQueueAndNeverHandsOutOrReplays() {
        try (Fixtures fx = Fixtures.create(6)) {
            UUID seller = fx.player(0);
            UUID buyer = fx.player(10_000);
            fx.auction.buy(buyer, fx.listing(seller, 2_500, PRIZE, Duration.ofHours(1)));

            // The survival server fails to record the delivery and takes the item back; its reset waits.
            fx.db.setBeforeCommitHook((name, connection) -> {
                if (name.equals("markDelivered") || name.equals("requeue")) {
                    connection.abort(Runnable::run);
                }
            });
            assertThrows(StorageException.class, () -> fx.reconciler.reconcile(buyer));
            fx.db.setBeforeCommitHook(null);
            assertEquals(1, fx.deliveries.requeuePending());

            // The player is on the lobby, which has deliveries switched off.
            FakeInventory lobbyInventory = new FakeInventory(36);
            DeliveryService lobby = DeliveryService.elsewhere(fx.db);
            PlayerReconciler lobbyReconciler = new PlayerReconciler(fx.auction, lobby, lobbyInventory);
            assertFalse(lobby.handsOutHere());

            DeliveryReport onLobby = lobbyReconciler.reconcile(buyer); // join and /ah claim on the lobby
            lobby.flushRequeue(); // the lobby's timer
            assertEquals(new DeliveryReport(0, 0, 1, false), onLobby, "counted, not handed out");
            assertEquals(0, lobbyInventory.count(buyer, PRIZE));
            assertEquals(0, lobbyInventory.countTagged(buyer));
            assertEquals(1, fx.deliveries.pendingCount(buyer), "the queue is left as it is");

            // Back on the survival server: the reset is replayed and the item arrives once.
            assertTrue(fx.deliveries.handsOutHere());
            fx.deliveries.flushRequeue();
            assertEquals(1, fx.reconciler.reconcile(buyer).delivered());
            assertEquals(1, fx.inventory.count(buyer, PRIZE) + lobbyInventory.count(buyer, PRIZE));
            assertEquals(0, fx.deliveries.pendingCount(buyer));
            fx.assertMoneyInvariants();
        }
    }
}
