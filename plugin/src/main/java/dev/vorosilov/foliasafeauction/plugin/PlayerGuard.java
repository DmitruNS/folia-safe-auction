package dev.vorosilov.foliasafeauction.plugin;

import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.player.PlayerDropItemEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerSwapHandItemsEvent;

/**
 * One in-flight auction operation per player, and a freeze on moving items while one runs. The escrow and
 * delivery sequences take a few milliseconds; during that window the marked stack must stay where it is.
 */
final class PlayerGuard implements Listener {

    private final ConcurrentHashMap<UUID, Object> busy = new ConcurrentHashMap<>();

    /**
     * Returns a ticket proving ownership, or null if an operation for this player is already running.
     * Only the ticket holder can release the guard, so a late background task cannot release a guard that a
     * newer operation (for example the join check after a re-login) holds.
     */
    Object tryEnter(UUID player) {
        Object ticket = new Object();
        return busy.putIfAbsent(player, ticket) == null ? ticket : null;
    }

    void leave(UUID player, Object ticket) {
        busy.remove(player, ticket);
    }

    boolean holds(UUID player, Object ticket) {
        return busy.get(player) == ticket;
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onDrop(PlayerDropItemEvent event) {
        if (busy.containsKey(event.getPlayer().getUniqueId())) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onSwap(PlayerSwapHandItemsEvent event) {
        if (busy.containsKey(event.getPlayer().getUniqueId())) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onClick(InventoryClickEvent event) {
        if (busy.containsKey(event.getWhoClicked().getUniqueId())) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onDrag(InventoryDragEvent event) {
        if (busy.containsKey(event.getWhoClicked().getUniqueId())) {
            event.setCancelled(true);
        }
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        // Never leave a stale entry behind; a running operation finishes against a retired scheduler.
        busy.remove(event.getPlayer().getUniqueId());
    }
}
