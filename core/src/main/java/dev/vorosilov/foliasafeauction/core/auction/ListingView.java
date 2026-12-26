package dev.vorosilov.foliasafeauction.core.auction;

import java.util.UUID;

/** One active listing as shown in the chat list. */
public record ListingView(UUID id, UUID seller, byte[] item, long price, long secondsLeft) {
}
