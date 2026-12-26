package dev.vorosilov.foliasafeauction.core.auction;

import java.util.UUID;

/** Outcome of cancelling a listing. */
public sealed interface CloseResult {

    /** Listing is CANCELLED and a RETURN delivery is queued under {@code deliveryId}. */
    record Cancelled(UUID deliveryId) implements CloseResult {
    }

    record NotYours() implements CloseResult {
    }

    /** Sold, expired, cancelled earlier, or unknown. */
    record NotActive() implements CloseResult {
    }
}
