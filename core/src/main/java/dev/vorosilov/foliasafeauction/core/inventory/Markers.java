package dev.vorosilov.foliasafeauction.core.inventory;

import java.util.Set;
import java.util.UUID;

/** Crash-recovery markers found on items the player currently carries. */
public record Markers(Set<UUID> deliveryIds, Set<UUID> escrowIds) {

    public Markers {
        deliveryIds = Set.copyOf(deliveryIds);
        escrowIds = Set.copyOf(escrowIds);
    }

    public static Markers none() {
        return new Markers(Set.of(), Set.of());
    }
}
