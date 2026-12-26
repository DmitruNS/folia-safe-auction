package dev.vorosilov.foliasafeauction.core.auction;

import dev.vorosilov.foliasafeauction.core.delivery.DeliveryService;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Level;
import java.util.logging.Logger;

/** One tick of the plugin timer. The journal replay and the expiry of listings fail independently of each other. */
public final class ExpirySweep {

    private static final Logger LOG = Logger.getLogger(ExpirySweep.class.getName());

    private ExpirySweep() {
    }

    /**
     * Replays the requeue journal, then closes every listing whose time ran out. A journal that cannot be read or a
     * database that refuses the reset is logged and retried on the next tick; it never stops listings from expiring.
     *
     * @return the sellers who now have an item waiting
     */
    public static Set<UUID> run(DeliveryService deliveries, AuctionService auction) {
        try {
            deliveries.flushRequeue();
        } catch (RuntimeException e) {
            LOG.log(Level.WARNING, "requeue journal could not be replayed, the next tick retries", e);
        }
        return auction.expireDue();
    }
}
