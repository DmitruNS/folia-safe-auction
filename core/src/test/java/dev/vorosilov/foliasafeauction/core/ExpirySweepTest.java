package dev.vorosilov.foliasafeauction.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.vorosilov.foliasafeauction.core.auction.ExpirySweep;
import dev.vorosilov.foliasafeauction.core.delivery.RequeueJournal;
import dev.vorosilov.foliasafeauction.core.support.FakeInventory;
import dev.vorosilov.foliasafeauction.core.support.Fixtures;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class ExpirySweepTest {

    /** A journal file that cannot be read at all (permissions, I/O error). */
    private static final RequeueJournal UNREADABLE = new RequeueJournal() {
        @Override
        public void append(UUID deliveryId, UUID attempt) {
            throw new UncheckedIOException(new IOException("Permission denied"));
        }

        @Override
        public void remove(UUID deliveryId) {
            throw new UncheckedIOException(new IOException("Permission denied"));
        }

        @Override
        public Map<UUID, UUID> pending() {
            throw new UncheckedIOException("cannot read the requeue journal (test)", new IOException("Permission denied"));
        }
    };

    @Test
    void anUnreadableJournalNeverStopsListingsFromExpiring() throws Exception {
        try (Fixtures fx = Fixtures.create(4, 0, 36, UNREADABLE)) {
            UUID seller = fx.player(0);
            UUID listing = fx.listing(seller, 100, FakeInventory.item("old-helmet"), Duration.ofMillis(80));
            Thread.sleep(250);

            assertTrue(ExpirySweep.run(fx.deliveries, fx.auction).contains(seller), "the timer tick still expires");
            assertEquals("EXPIRED", fx.text("SELECT status FROM listings WHERE id = ?", listing));
            assertEquals(1, fx.deliveryCount(listing, "RETURN"));
        }
    }
}
