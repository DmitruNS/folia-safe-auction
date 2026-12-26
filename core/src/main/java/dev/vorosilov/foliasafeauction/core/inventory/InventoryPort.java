package dev.vorosilov.foliasafeauction.core.inventory;

import java.util.Optional;
import java.util.UUID;

/**
 * Everything core needs from a game inventory, without any server API.
 *
 * <p>Contract shared by all implementations:
 * <ul>
 *   <li>Methods block until the inventory work is done, so callers must not be on a region thread.</li>
 *   <li>Every method that changes an inventory persists the player's data file before it returns.</li>
 *   <li>Markers are invisible tags stored on the item stack itself. They survive a crash together with the
 *       item, which is what makes recovery decidable: the marker is in the saved file or it is not.</li>
 * </ul>
 */
public interface InventoryPort {

    /** Whether the player is online right now (an offline player is not "item not found"). */
    boolean isOnline(UUID player);

    /** Markers on the items this player carries right now. Empty when the player is offline. */
    Markers scanMarkers(UUID player);

    /** Puts the item into the inventory tagged with {@code deliveryId}, then saves the player data. */
    PlaceResult placeDelivery(UUID player, UUID deliveryId, byte[] item);

    /** Removes the delivery tag from the matching stack; the item stays with the player. */
    void clearDeliveryMarker(UUID player, UUID deliveryId);

    /** Removes the stack tagged {@code deliveryId} and saves the player data. False when no such stack exists. */
    boolean removeDelivered(UUID player, UUID deliveryId);

    /**
     * Tags the stack in the main hand with {@code escrowId}, saves the player data and returns the serialized
     * stack without the tag. Empty when the hand is empty or the player is offline.
     */
    Optional<byte[]> holdForEscrow(UUID player, UUID escrowId);

    /** Removes the stack tagged {@code escrowId} and saves the player data. False when no such stack exists. */
    boolean removeEscrowed(UUID player, UUID escrowId);

    /** Removes the escrow tag, the item stays with the player. */
    void clearEscrowMarker(UUID player, UUID escrowId);
}
