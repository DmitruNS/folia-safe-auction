package dev.vorosilov.foliasafeauction.plugin;

import dev.vorosilov.foliasafeauction.core.auction.AuctionService;
import dev.vorosilov.foliasafeauction.core.db.Database;
import dev.vorosilov.foliasafeauction.core.db.StorageException;
import dev.vorosilov.foliasafeauction.core.delivery.DeliveryReport;
import dev.vorosilov.foliasafeauction.core.delivery.DeliveryService;
import dev.vorosilov.foliasafeauction.core.inventory.InventoryPort;
import dev.vorosilov.foliasafeauction.core.inventory.PlayerReconciler;
import dev.vorosilov.foliasafeauction.core.money.EconomyService;
import java.util.Map;
import java.util.UUID;
import java.util.logging.Level;
import net.kyori.adventure.text.Component;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;

/** Wiring shared by commands and listeners. */
final class AuctionContext {


    final JavaPlugin plugin;
    final Database database;
    final EconomyService economy;
    final AuctionService auction;
    final DeliveryService deliveries;
    final InventoryPort inventory;
    final PlayerReconciler reconciler;
    final Scheduling scheduling;
    final PlayerGuard guard;
    final Texts texts;

    AuctionContext(JavaPlugin plugin, Database database, EconomyService economy, AuctionService auction,
                   DeliveryService deliveries, InventoryPort inventory, Scheduling scheduling, PlayerGuard guard,
                   Texts texts) {
        this.plugin = plugin;
        this.database = database;
        this.economy = economy;
        this.auction = auction;
        this.deliveries = deliveries;
        this.inventory = inventory;
        this.reconciler = new PlayerReconciler(auction, deliveries, inventory);
        this.scheduling = scheduling;
        this.guard = guard;
        this.texts = texts;
    }

    void send(CommandSender to, Component message) {
        scheduling.reply(to, () -> to.sendMessage(message));
    }

    /** Runs blocking storage work off the region threads and reports failures to the sender. */
    void dbTask(CommandSender sender, Runnable work) {
        scheduling.async(() -> {
            try {
                work.run();
            } catch (StorageException e) {
                plugin.getLogger().log(Level.WARNING, "storage failure", e);
                send(sender, texts.render("error.storage"));
            } catch (RuntimeException e) {
                plugin.getLogger().log(Level.SEVERE, "unexpected failure", e);
                send(sender, texts.render("error.storage"));
            }
        });
    }

    /** Work done while the guard is held; returns true when the guard may be released. */
    @FunctionalInterface
    interface GuardedWork {
        boolean run(Object ticket);
    }

    /** Like {@link #dbTask} but serialised per player: one auction operation at a time. */
    void playerTask(Player player, Runnable work) {
        playerTask(player, ticket -> {
            work.run();
            return true;
        });
    }

    void playerTask(Player player, GuardedWork work) {
        UUID id = player.getUniqueId();
        Object ticket = guard.tryEnter(id);
        if (ticket == null) {
            send(player, texts.render("delivery.busy"));
            return;
        }
        dbTask(player, () -> {
            boolean release = true;
            try {
                release = work.run(ticket);
            } finally {
                if (release) {
                    guard.leave(id, ticket);
                }
            }
        });
    }

    /**
     * Listings whose lot could not be settled keep the player frozen and are settled in the background for as long
     * as it takes the database to answer. This runs both after a failed {@code /ah sell} and on join, when the
     * player left and came back while the database was down. It stops only if the player leaves again; the next
     * join pass starts it again. The guard is released after the outcome is known, and only by its owner.
     */
    void settleInBackground(Player player, java.util.Collection<UUID> listingIds, Object ticket) {
        UUID id = player.getUniqueId();
        scheduling.async(() -> {
            for (UUID listingId : listingIds) {
                AuctionService.Settlement outcome;
                try {
                    outcome = auction.settleUntilResolved(id, listingId, inventory,
                            () -> player.isOnline() && guard.holds(id, ticket),
                            millis -> {
                                send(player, texts.render("auction.sell-unresolved"));
                                sleep(millis);
                            });
                } catch (RuntimeException e) {
                    plugin.getLogger().log(Level.SEVERE, "settling listing " + listingId + " failed", e);
                    outcome = AuctionService.Settlement.UNRESOLVED;
                }
                if (outcome == AuctionService.Settlement.DUPLICATED) {
                    plugin.getLogger().severe("Listing " + listingId + " of " + id + " is closed but the seller's copy "
                            + "was not found; review the listing, the ledger and the seller's inventory.");
                }
                if (outcome != AuctionService.Settlement.UNRESOLVED) {
                    send(player, texts.render(outcome == AuctionService.Settlement.ABANDONED
                            ? "auction.sell-escrow-lost" : "auction.sell-failed"));
                }
            }
            guard.leave(id, ticket);
        });
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Settles escrow tags and queued items for an online player and tells them what happened. Blocking: async
     * threads only. Returns true if background settling took over the guard, so the caller must not release it.
     */
    boolean deliverAndReport(Player player, boolean reportNothing, Object ticket) {
        PlayerReconciler.JoinOutcome outcome = reconciler.reconcileOnJoin(player.getUniqueId());
        boolean keepGuard = !outcome.unresolvedEscrows().isEmpty();
        if (keepGuard) {
            send(player, texts.render("auction.sell-unresolved"));
            settleInBackground(player, outcome.unresolvedEscrows(), ticket);
        }
        if (outcome.report() == null) {
            plugin.getLogger().warning("delivery pass failed for " + player.getUniqueId()
                    + (outcome.itemTakenBack() ? " (an item went back to the queue)" : ""));
            if (outcome.itemTakenBack()) {
                send(player, texts.render("delivery.requeued"));
            } else if (!keepGuard) {
                send(player, texts.render("delivery.storage-down"));
            }
            return keepGuard;
        }
        DeliveryReport report = outcome.report();
        if (!deliveries.handsOutHere()) {
            if (report.stillPending() > 0) {
                send(player, texts.render("delivery.elsewhere", Map.of("count", String.valueOf(report.stillPending()))));
            } else if (reportNothing) {
                send(player, texts.render("delivery.none"));
            }
            return keepGuard;
        }
        int received = report.delivered() + report.alreadyPresent();
        if (received > 0) {
            send(player, texts.render("delivery.received", Map.of("count", String.valueOf(received))));
        }
        if (report.inventoryFull()) {
            send(player, texts.render("delivery.full", Map.of("count", String.valueOf(report.stillPending()))));
        } else if (received == 0 && reportNothing) {
            send(player, texts.render("delivery.none"));
        }
        return keepGuard;
    }
}
