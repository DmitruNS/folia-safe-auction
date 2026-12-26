package dev.vorosilov.foliasafeauction.core.auction;

import java.time.Duration;

/** Tunables of the auction. Commission is in basis points (100 = 1%), 0 by default. */
public record AuctionSettings(Duration listingDuration, int commissionBasisPoints) {

    public AuctionSettings {
        if (listingDuration.isNegative() || listingDuration.isZero()) {
            throw new IllegalArgumentException("listing duration must be positive");
        }
        if (commissionBasisPoints < 0 || commissionBasisPoints > 10_000) {
            throw new IllegalArgumentException("commission must be within 0..10000 basis points");
        }
    }

    public static AuctionSettings defaults() {
        return new AuctionSettings(Duration.ofHours(24), 0);
    }
}
