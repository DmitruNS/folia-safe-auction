package dev.vorosilov.foliasafeauction.core.support;

import dev.vorosilov.foliasafeauction.core.inventory.InventoryPort;
import dev.vorosilov.foliasafeauction.core.inventory.Markers;
import dev.vorosilov.foliasafeauction.core.inventory.PlaceResult;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * In-memory inventories with a "live" state and a "saved" state, like a server with a player data file.
 * {@link InventoryPort} methods that change an inventory save it, as the real contract demands.
 * {@link #crash()} throws away everything that was not saved, which is exactly what a dead process does.
 */
public final class FakeInventory implements InventoryPort {

    public enum CrashPoint { NONE, PLACE_BEFORE_SAVE, PLACE_AFTER_SAVE, CLEAR_DELIVERY_MARKER }

    private record Stack(byte[] item, UUID deliveryTag, UUID escrowTag, boolean inHand) {
        Stack withDeliveryTag(UUID tag) {
            return new Stack(item, tag, escrowTag, inHand);
        }

        Stack withEscrowTag(UUID tag) {
            return new Stack(item, deliveryTag, tag, inHand);
        }
    }

    private final Map<UUID, List<Stack>> live = new HashMap<>();
    private final Map<UUID, List<Stack>> saved = new HashMap<>();
    private final Set<UUID> offline = new HashSet<>();
    private final int capacity;
    private CrashPoint crashPoint = CrashPoint.NONE;
    private boolean escrowItemMovesAway;
    private boolean removeEscrowTimesOut;
    private boolean goOfflineAfterHold;
    private boolean lagging;
    private final List<Runnable> staleTasks = new ArrayList<>();
    private Runnable afterPlace = () -> { };
    private Runnable beforeRemoveDelivered = () -> { };
    private final Map<UUID, List<Stack>> chests = new HashMap<>();

    public FakeInventory(int capacity) {
        this.capacity = capacity;
    }

    public static byte[] item(String name) {
        return name.getBytes(StandardCharsets.UTF_8);
    }

    // ---- test controls -----------------------------------------------------------------------------------

    public synchronized void giveInHand(UUID player, byte[] item) {
        stacks(live, player).add(new Stack(item, null, null, true));
        save(player);
    }

    public synchronized void fill(UUID player, int count) {
        for (int i = 0; i < count; i++) {
            stacks(live, player).add(new Stack(item("junk-" + i), null, null, false));
        }
        save(player);
    }

    public synchronized void clearJunk(UUID player) {
        stacks(live, player).removeIf(s -> new String(s.item, StandardCharsets.UTF_8).startsWith("junk-"));
        save(player);
    }

    public synchronized void setCrashPoint(CrashPoint point) {
        this.crashPoint = point;
    }

    /** The marked stack "moves away" (dropped, shift-clicked) before the plugin can take it. */
    public synchronized void setEscrowItemMovesAway(boolean moves) {
        this.escrowItemMovesAway = moves;
    }

    /** The next {@code removeEscrowed} fails the way a 15 second entity-scheduler timeout does. */
    public synchronized void setRemoveEscrowTimesOut(boolean timesOut) {
        this.removeEscrowTimesOut = timesOut;
    }

    /** The player disconnects right after the escrow tag was saved (quit, kick, crash of the client). */
    public synchronized void setGoOfflineAfterHold(boolean goOffline) {
        this.goOfflineAfterHold = goOffline;
    }

    /** Runs inside {@code placeDelivery}, after the item was placed and saved: a place to break something. */
    public synchronized void setAfterPlace(Runnable action) {
        this.afterPlace = action;
    }

    /** Runs inside {@code removeDelivered}, before the item is looked for: a place for a racing timer or a move. */
    public synchronized void setBeforeRemoveDelivered(Runnable action) {
        this.beforeRemoveDelivered = action;
    }

    /**
     * While lagging, every guarded call is queued on a region thread that does not get to run it in time: the
     * caller times out, and the task stays queued like a real entity-scheduler task would.
     */
    public synchronized void setLagging(boolean isLagging) {
        this.lagging = isLagging;
    }

    /** The lagging region finally gets around to the tasks that were queued while the callers had given up. */
    public synchronized void runStaleTasks() {
        List<Runnable> tasks = new ArrayList<>(staleTasks);
        staleTasks.clear();
        tasks.forEach(Runnable::run);
    }

    private <T> T guarded(T whenOffline, java.util.function.Supplier<T> work) {
        if (!lagging) {
            return work.get();
        }
        return dev.vorosilov.foliasafeauction.core.inventory.EntityHandoff.call((task, retired) -> {
            staleTasks.add(task);
            return true;
        }, work, whenOffline, java.time.Duration.ofMillis(150));
    }

    /** The player moves every delivery-tagged stack into a chest where no scan will ever look. */
    public synchronized void stashTagged(UUID player) {
        List<Stack> stacks = stacks(live, player);
        List<Stack> chest = stacks(chests, player);
        stacks.removeIf(s -> {
            if (s.deliveryTag != null) {
                chest.add(s);
                return true;
            }
            return false;
        });
        save(player);
    }

    public synchronized long chestCount(UUID player, byte[] item) {
        return stacks(chests, player).stream().filter(s -> java.util.Arrays.equals(s.item, item)).count();
    }

    public synchronized void setOffline(UUID player, boolean isOffline) {
        if (isOffline) {
            offline.add(player);
        } else {
            offline.remove(player);
        }
    }

    /** Server dies: every player's inventory returns to the last saved file. */
    public synchronized void crash() {
        live.clear();
        saved.forEach((player, stacks) -> live.put(player, new ArrayList<>(stacks)));
        crashPoint = CrashPoint.NONE;
    }

    /** Copies of {@code item} the player carries, tagged or not. */
    public synchronized long count(UUID player, byte[] item) {
        return stacks(live, player).stream().filter(s -> java.util.Arrays.equals(s.item, item)).count();
    }

    public synchronized long countTagged(UUID player) {
        return stacks(live, player).stream().filter(s -> s.deliveryTag != null || s.escrowTag != null).count();
    }

    // ---- InventoryPort -----------------------------------------------------------------------------------

    @Override
    public synchronized boolean isOnline(UUID player) {
        return !offline.contains(player);
    }

    @Override
    public synchronized Markers scanMarkers(UUID player) {
        Set<UUID> deliveries = new HashSet<>();
        Set<UUID> escrows = new HashSet<>();
        for (Stack s : stacks(live, player)) {
            if (s.deliveryTag != null) {
                deliveries.add(s.deliveryTag);
            }
            if (s.escrowTag != null) {
                escrows.add(s.escrowTag);
            }
        }
        return new Markers(deliveries, escrows);
    }

    @Override
    public synchronized PlaceResult placeDelivery(UUID player, UUID deliveryId, byte[] item) {
        return guarded(PlaceResult.OFFLINE, () -> placeDeliveryNow(player, deliveryId, item));
    }

    private PlaceResult placeDeliveryNow(UUID player, UUID deliveryId, byte[] item) {
        if (offline.contains(player)) {
            return PlaceResult.OFFLINE;
        }
        if (stacks(live, player).size() >= capacity) {
            return PlaceResult.INVENTORY_FULL;
        }
        stacks(live, player).add(new Stack(item, deliveryId, null, false));
        if (crashPoint == CrashPoint.PLACE_BEFORE_SAVE) {
            throw new SimulatedCrash("after placing, before saving the player file");
        }
        save(player);
        afterPlace.run();
        if (crashPoint == CrashPoint.PLACE_AFTER_SAVE) {
            throw new SimulatedCrash("after saving the player file, before recording delivered_at");
        }
        return PlaceResult.PLACED;
    }

    @Override
    public synchronized void clearDeliveryMarker(UUID player, UUID deliveryId) {
        guarded(Boolean.FALSE, () -> {
            clearDeliveryMarkerNow(player, deliveryId);
            return Boolean.TRUE;
        });
    }

    private void clearDeliveryMarkerNow(UUID player, UUID deliveryId) {
        if (crashPoint == CrashPoint.CLEAR_DELIVERY_MARKER) {
            throw new SimulatedCrash("after recording delivered_at, before dropping the marker");
        }
        List<Stack> stacks = stacks(live, player);
        for (int i = 0; i < stacks.size(); i++) {
            if (deliveryId.equals(stacks.get(i).deliveryTag)) {
                stacks.set(i, stacks.get(i).withDeliveryTag(null));
            }
        }
        save(player);
    }

    @Override
    public synchronized boolean removeDelivered(UUID player, UUID deliveryId) {
        return guarded(Boolean.FALSE, () -> removeDeliveredNow(player, deliveryId));
    }

    private boolean removeDeliveredNow(UUID player, UUID deliveryId) {
        beforeRemoveDelivered.run();
        boolean removed = stacks(live, player).removeIf(s -> deliveryId.equals(s.deliveryTag));
        if (removed) {
            save(player);
        }
        return removed;
    }

    @Override
    public synchronized Optional<byte[]> holdForEscrow(UUID player, UUID escrowId) {
        List<Stack> stacks = stacks(live, player);
        for (int i = 0; i < stacks.size(); i++) {
            if (stacks.get(i).inHand) {
                byte[] item = stacks.get(i).item;
                stacks.set(i, stacks.get(i).withEscrowTag(escrowId));
                save(player);
                if (goOfflineAfterHold) {
                    offline.add(player);
                }
                return Optional.of(item);
            }
        }
        return Optional.empty();
    }

    @Override
    public synchronized boolean removeEscrowed(UUID player, UUID escrowId) {
        return guarded(Boolean.FALSE, () -> removeEscrowedNow(player, escrowId));
    }

    private boolean removeEscrowedNow(UUID player, UUID escrowId) {
        if (removeEscrowTimesOut) {
            throw new IllegalStateException("simulated entity scheduler timeout");
        }
        if (offline.contains(player)) {
            return false;
        }
        List<Stack> stacks = stacks(live, player);
        if (escrowItemMovesAway) {
            stacks.removeIf(s -> escrowId.equals(s.escrowTag));
            save(player);
            return false;
        }
        boolean removed = stacks.removeIf(s -> escrowId.equals(s.escrowTag));
        if (removed) {
            save(player);
        }
        return removed;
    }

    @Override
    public synchronized void clearEscrowMarker(UUID player, UUID escrowId) {
        guarded(Boolean.FALSE, () -> {
            clearEscrowMarkerNow(player, escrowId);
            return Boolean.TRUE;
        });
    }

    private void clearEscrowMarkerNow(UUID player, UUID escrowId) {
        List<Stack> stacks = stacks(live, player);
        for (int i = 0; i < stacks.size(); i++) {
            if (escrowId.equals(stacks.get(i).escrowTag)) {
                stacks.set(i, stacks.get(i).withEscrowTag(null));
            }
        }
        save(player);
    }

    // ---- internals ---------------------------------------------------------------------------------------

    private static List<Stack> stacks(Map<UUID, List<Stack>> store, UUID player) {
        return store.computeIfAbsent(player, p -> new ArrayList<>());
    }

    private void save(UUID player) {
        saved.put(player, new ArrayList<>(stacks(live, player)));
    }
}
