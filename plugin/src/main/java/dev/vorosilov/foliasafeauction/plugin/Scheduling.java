package dev.vorosilov.foliasafeauction.plugin;

import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import java.time.Duration;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

/**
 * The only class that talks to Folia schedulers. Rules it enforces:
 * database work runs on the async scheduler, never on a region thread;
 * anything that touches a player or an inventory runs on that player's entity scheduler.
 */
final class Scheduling {

    private final Plugin plugin;

    Scheduling(Plugin plugin) {
        this.plugin = plugin;
    }

    /** Runs {@code task} on the async scheduler pool. */
    void async(Runnable task) {
        plugin.getServer().getAsyncScheduler().runNow(plugin, t -> task.run());
    }

    void asyncLater(Runnable task, Duration delay) {
        plugin.getServer().getAsyncScheduler().runDelayed(plugin, t -> task.run(), delay.toMillis(), TimeUnit.MILLISECONDS);
    }

    Executor asyncExecutor() {
        return this::async;
    }

    ScheduledTask asyncRepeating(Consumer<ScheduledTask> task, Duration initialDelay, Duration period) {
        return plugin.getServer().getAsyncScheduler().runAtFixedRate(
                plugin, task, initialDelay.toMillis(), period.toMillis(), TimeUnit.MILLISECONDS);
    }

    /** Fire-and-forget on the player's own region thread; dropped silently if the player is gone. */
    void onPlayer(Player player, Runnable task) {
        player.getScheduler().run(plugin, t -> task.run(), null);
    }

    /** Queues a task on the player's entity scheduler; false if the player is already gone. */
    boolean submitToPlayer(Player player, Runnable task, Runnable retired) {
        return player.getScheduler().run(plugin, t -> task.run(), retired) != null;
    }

    /** Sends a message to any sender from any thread: players via their entity scheduler. */
    void reply(CommandSender sender, Runnable send) {
        if (sender instanceof Player player) {
            onPlayer(player, send);
        } else {
            send.run();
        }
    }
}
