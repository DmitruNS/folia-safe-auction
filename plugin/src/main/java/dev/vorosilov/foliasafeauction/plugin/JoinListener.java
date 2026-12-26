package dev.vorosilov.foliasafeauction.plugin;

import dev.vorosilov.foliasafeauction.core.db.StorageException;
import java.util.UUID;
import java.util.logging.Level;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;

/** On join: make sure the account exists, then settle any crash leftovers and queued deliveries. */
final class JoinListener implements Listener {

    private final AuctionContext ctx;

    JoinListener(AuctionContext ctx) {
        this.ctx = ctx;
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent event) {
        Player player = event.getPlayer();
        UUID id = player.getUniqueId();
        ctx.scheduling.async(() -> {
            Object ticket = ctx.guard.tryEnter(id);
            if (ticket == null) {
                return;
            }
            boolean keepGuard = false;
            try {
                try {
                    ctx.economy.ensureAccount(id);
                } catch (StorageException e) {
                    ctx.plugin.getLogger().log(Level.WARNING, "cannot create the account of " + id + " yet", e);
                }
                keepGuard = ctx.deliverAndReport(player, false, ticket);
            } catch (RuntimeException e) {
                ctx.plugin.getLogger().log(Level.WARNING, "join reconciliation failed for " + id, e);
            } finally {
                if (!keepGuard) {
                    ctx.guard.leave(id, ticket);
                }
            }
        });
    }
}
