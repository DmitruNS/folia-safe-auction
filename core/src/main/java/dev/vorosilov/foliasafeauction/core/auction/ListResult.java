package dev.vorosilov.foliasafeauction.core.auction;

import java.util.UUID;

/** Outcome of putting an item up for sale. */
public sealed interface ListResult {

    enum Reason {
        /** Storage was unavailable; the item stays with the player and any marker is resolved on next join. */
        STORAGE,
        /** The marked stack vanished before it could be taken; the listing was cancelled again. */
        ESCROW_LOST,
        /** The marked stack vanished and the listing was already sold: needs operator review. */
        ESCROW_LOST_AFTER_SALE
    }

    record Listed(UUID listingId) implements ListResult {
    }

    record NothingToSell() implements ListResult {
    }

    record Failed(Reason reason) implements ListResult {
    }

    /**
     * The listing could not be settled either way right now (storage unreachable). The lot is still ACTIVE and
     * the tagged item is still with the seller: the caller must keep the player frozen and retry
     * {@link AuctionService#settleFailedListing} until it resolves.
     */
    record Unresolved(UUID listingId) implements ListResult {
    }
}
