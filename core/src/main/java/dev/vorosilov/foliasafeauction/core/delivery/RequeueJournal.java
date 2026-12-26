package dev.vorosilov.foliasafeauction.core.delivery;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Durable list of deliveries whose item was taken back from a player and whose {@code delivered_at} must still be
 * reset. It lives outside the database on purpose: it is needed exactly when the database is not answering.
 *
 * <p>Each entry carries the attempt token the failed record was written with. The reset only clears a row that
 * still holds that token, so it can never undo a delivery recorded later, by this server or by another one.
 */
public interface RequeueJournal {

    /** Must not return before the entry is durable (fsync). */
    void append(UUID deliveryId, UUID attempt);

    void remove(UUID deliveryId);

    /** Delivery id to the attempt token of its failed record, in the order the entries were written. */
    Map<UUID, UUID> pending();

    /** Volatile variant for tests and for setups that accept the risk. */
    static RequeueJournal inMemory() {
        return new RequeueJournal() {
            private final Map<UUID, UUID> entries = new LinkedHashMap<>();

            @Override
            public synchronized void append(UUID deliveryId, UUID attempt) {
                entries.put(deliveryId, attempt);
            }

            @Override
            public synchronized void remove(UUID deliveryId) {
                entries.remove(deliveryId);
            }

            @Override
            public synchronized Map<UUID, UUID> pending() {
                return new LinkedHashMap<>(entries);
            }
        };
    }
}
