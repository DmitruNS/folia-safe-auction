package dev.vorosilov.foliasafeauction.core.inventory;

/** Outcome of putting a delivered item into a player's inventory. */
public enum PlaceResult {
    /** Item is in the inventory and the player's data file was saved. */
    PLACED,
    /** No free slot; nothing was changed. */
    INVENTORY_FULL,
    /** The player is not online (or left mid-operation); nothing was changed. */
    OFFLINE
}
