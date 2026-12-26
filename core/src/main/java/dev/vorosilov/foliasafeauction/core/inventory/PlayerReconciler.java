package dev.vorosilov.foliasafeauction.core.inventory;

import dev.vorosilov.foliasafeauction.core.auction.AuctionService;
import dev.vorosilov.foliasafeauction.core.db.StorageException;
import dev.vorosilov.foliasafeauction.core.delivery.DeliveryReport;
import dev.vorosilov.foliasafeauction.core.delivery.DeliveryService;
import dev.vorosilov.foliasafeauction.core.delivery.ItemTakenBackException;
import java.util.Set;
import java.util.UUID;

/** Everything that must be settled for a player on join and on {@code /ah claim}, in the right order. */
public final class PlayerReconciler {

    /**
     * Result of a pass that never throws on storage failure.
     *
     * @param report            what was delivered, or null if the delivery part failed
     * @param unresolvedEscrows tagged items whose listing could not be looked up: the caller must keep the player
     *                          frozen and settle them (see {@link AuctionService#settleUntilResolved})
     * @param storageFailure    true if the database failed during the delivery part
     * @param itemTakenBack     true if an item was taken out of the inventory again and waits in the queue
     */
    public record JoinOutcome(DeliveryReport report, Set<UUID> unresolvedEscrows, boolean storageFailure,
                              boolean itemTakenBack) {
    }

    private final AuctionService auction;
    private final DeliveryService deliveries;
    private final InventoryPort inventory;

    public PlayerReconciler(AuctionService auction, DeliveryService deliveries, InventoryPort inventory) {
        this.auction = auction;
        this.deliveries = deliveries;
        this.inventory = inventory;
    }

    /** Escrow markers first (they decide which items leave), then queued deliveries. Blocking; throws on storage failure. */
    public DeliveryReport reconcile(UUID player) {
        Markers markers = inventory.scanMarkers(player);
        auction.reconcileEscrow(player, inventory, markers);
        return deliveries.reconcile(player, inventory, markers);
    }

    /** The same pass for callers that must act on a database failure instead of catching it. */
    public JoinOutcome reconcileOnJoin(UUID player) {
        Markers markers = inventory.scanMarkers(player);
        Set<UUID> unresolved = auction.reconcileEscrow(player, inventory, markers);
        try {
            return new JoinOutcome(deliveries.reconcile(player, inventory, markers), unresolved, false, false);
        } catch (ItemTakenBackException e) {
            return new JoinOutcome(null, unresolved, true, true);
        } catch (StorageException e) {
            return new JoinOutcome(null, unresolved, true, false);
        }
    }
}
