package dev.vorosilov.foliasafeauction.core.delivery;

/**
 * What one reconciliation pass did for a player.
 *
 * @param delivered      items placed into the inventory in this pass
 * @param alreadyPresent items found already in the inventory (an earlier pass placed them and the process
 *                       died before recording it); only recorded, never given twice
 * @param stillPending   deliveries that remain queued
 * @param inventoryFull  true if the pass stopped because there was no free slot
 */
public record DeliveryReport(int delivered, int alreadyPresent, int stillPending, boolean inventoryFull) {
}
