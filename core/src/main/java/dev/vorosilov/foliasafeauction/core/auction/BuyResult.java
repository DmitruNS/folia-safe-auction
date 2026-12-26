package dev.vorosilov.foliasafeauction.core.auction;

import java.util.UUID;

/** Outcome of a purchase attempt. Only {@link Bought} moved money. */
public sealed interface BuyResult {

    /** Money moved and a PURCHASE delivery is queued under {@code deliveryId}. */
    record Bought(UUID deliveryId, long price, long fee) implements BuyResult {
    }

    /** Someone else bought it first, the seller closed it, it expired, or it never existed. */
    record AlreadySoldOrGone() implements BuyResult {
    }

    record OwnListing() implements BuyResult {
    }

    /** The listing stays ACTIVE and both balances are untouched. */
    record InsufficientFunds(long balance, long required) implements BuyResult {
    }
}
