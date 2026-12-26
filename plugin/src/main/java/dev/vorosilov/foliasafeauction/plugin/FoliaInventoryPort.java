package dev.vorosilov.foliasafeauction.plugin;

import dev.vorosilov.foliasafeauction.core.inventory.EntityHandoff;
import dev.vorosilov.foliasafeauction.core.inventory.InventoryPort;
import dev.vorosilov.foliasafeauction.core.inventory.Markers;
import dev.vorosilov.foliasafeauction.core.inventory.PlaceResult;
import java.util.HashSet;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiConsumer;
import org.bukkit.Bukkit;
import org.bukkit.NamespacedKey;
import org.bukkit.entity.Player;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.Plugin;

/**
 * {@link InventoryPort} on Folia. Every method hops onto the player's entity scheduler, does its inventory
 * work and {@code saveData()} there, and blocks the calling async thread until done. Never call it from a
 * region thread.
 */
final class FoliaInventoryPort implements InventoryPort {

    private static final java.time.Duration TIMEOUT = java.time.Duration.ofSeconds(15);

    private final Scheduling scheduling;
    private final NamespacedKey deliveryKey;
    private final NamespacedKey escrowKey;

    FoliaInventoryPort(Plugin plugin, Scheduling scheduling) {
        this.scheduling = scheduling;
        this.deliveryKey = new NamespacedKey(plugin, "delivery");
        this.escrowKey = new NamespacedKey(plugin, "escrow");
    }

    @Override
    public boolean isOnline(UUID player) {
        return Bukkit.getPlayer(player) != null;
    }

    @Override
    public Markers scanMarkers(UUID player) {
        return onPlayer(player, Markers.none(), p -> {
            Set<UUID> deliveries = new HashSet<>();
            Set<UUID> escrows = new HashSet<>();
            forEachStack(p, (inventory, slot) -> {
                ItemStack stack = inventory.getItem(slot);
                tagOf(stack, deliveryKey).ifPresent(deliveries::add);
                tagOf(stack, escrowKey).ifPresent(escrows::add);
            });
            return new Markers(deliveries, escrows);
        });
    }

    @Override
    public PlaceResult placeDelivery(UUID player, UUID deliveryId, byte[] item) {
        return onPlayer(player, PlaceResult.OFFLINE, p -> {
            PlayerInventory inventory = p.getInventory();
            if (inventory.firstEmpty() == -1) {
                return PlaceResult.INVENTORY_FULL;
            }
            ItemStack stack = ItemStack.deserializeBytes(item);
            tag(stack, deliveryKey, deliveryId);
            if (!inventory.addItem(stack).isEmpty()) {
                return PlaceResult.INVENTORY_FULL;
            }
            p.saveData();
            return PlaceResult.PLACED;
        });
    }

    @Override
    public void clearDeliveryMarker(UUID player, UUID deliveryId) {
        clearMarker(player, deliveryKey, deliveryId);
    }

    @Override
    public Optional<byte[]> holdForEscrow(UUID player, UUID escrowId) {
        return onPlayer(player, Optional.<byte[]>empty(), p -> {
            PlayerInventory inventory = p.getInventory();
            ItemStack hand = inventory.getItemInMainHand();
            if (hand.isEmpty()) {
                return Optional.<byte[]>empty();
            }
            byte[] clean = hand.serializeAsBytes();
            ItemStack marked = hand.clone();
            tag(marked, escrowKey, escrowId);
            inventory.setItemInMainHand(marked);
            p.saveData();
            return Optional.of(clean);
        });
    }

    @Override
    public boolean removeEscrowed(UUID player, UUID escrowId) {
        return removeTagged(player, escrowKey, escrowId);
    }

    @Override
    public boolean removeDelivered(UUID player, UUID deliveryId) {
        return removeTagged(player, deliveryKey, deliveryId);
    }

    private boolean removeTagged(UUID player, NamespacedKey key, UUID id) {
        return onPlayer(player, Boolean.FALSE, p -> {
            boolean[] removed = {false};
            forEachStack(p, (inventory, slot) -> {
                if (!removed[0] && tagOf(inventory.getItem(slot), key).filter(id::equals).isPresent()) {
                    inventory.setItem(slot, null);
                    removed[0] = true;
                }
            });
            if (removed[0]) {
                p.saveData();
            }
            return removed[0];
        });
    }

    @Override
    public void clearEscrowMarker(UUID player, UUID escrowId) {
        clearMarker(player, escrowKey, escrowId);
    }

    private void clearMarker(UUID player, NamespacedKey key, UUID id) {
        onPlayer(player, Boolean.FALSE, p -> {
            boolean[] changed = {false};
            forEachStack(p, (inventory, slot) -> {
                ItemStack stack = inventory.getItem(slot);
                if (tagOf(stack, key).filter(id::equals).isPresent()) {
                    ItemStack clean = stack.clone();
                    clean.editMeta(meta -> meta.getPersistentDataContainer().remove(key));
                    inventory.setItem(slot, clean);
                    changed[0] = true;
                }
            });
            if (changed[0]) {
                p.saveData();
            }
            return changed[0];
        });
    }

    // ---- helpers -----------------------------------------------------------------------------------------

    private <T> T onPlayer(UUID uuid, T whenOffline, java.util.function.Function<Player, T> work) {
        Player player = Bukkit.getPlayer(uuid);
        if (player == null) {
            return whenOffline;
        }
        return EntityHandoff.call(
                (task, retired) -> scheduling.submitToPlayer(player, task, retired),
                () -> work.apply(player), whenOffline, TIMEOUT);
    }

    /** Visits every storage, armor and offhand slot, then every ender chest slot. */
    private static void forEachStack(Player player, BiConsumer<Inventory, Integer> visitor) {
        Inventory main = player.getInventory();
        for (int slot = 0; slot < main.getSize(); slot++) {
            visitor.accept(main, slot);
        }
        Inventory ender = player.getEnderChest();
        for (int slot = 0; slot < ender.getSize(); slot++) {
            visitor.accept(ender, slot);
        }
    }

    private static Optional<UUID> tagOf(ItemStack stack, NamespacedKey key) {
        if (stack == null || stack.isEmpty()) {
            return Optional.empty();
        }
        String raw = stack.getPersistentDataContainer().get(key, PersistentDataType.STRING);
        if (raw == null) {
            return Optional.empty();
        }
        try {
            return Optional.of(UUID.fromString(raw));
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
    }

    private static void tag(ItemStack stack, NamespacedKey key, UUID id) {
        stack.editMeta(meta -> meta.getPersistentDataContainer().set(key, PersistentDataType.STRING, id.toString()));
    }
}
