package dev.vorosilov.foliasafeauction.plugin;

import dev.vorosilov.foliasafeauction.core.auction.AuctionService;
import dev.vorosilov.foliasafeauction.core.auction.AuctionSettings;
import dev.vorosilov.foliasafeauction.core.db.DbConfig;
import dev.vorosilov.foliasafeauction.core.db.Database;
import dev.vorosilov.foliasafeauction.core.db.Migrator;
import dev.vorosilov.foliasafeauction.core.delivery.DeliveryService;
import dev.vorosilov.foliasafeauction.core.auction.ExpirySweep;
import dev.vorosilov.foliasafeauction.core.delivery.FileRequeueJournal;
import dev.vorosilov.foliasafeauction.core.money.EconomyService;
import dev.vorosilov.foliasafeauction.core.text.Messages;
import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Level;
import org.bukkit.Bukkit;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;

public final class AuctionPlugin extends JavaPlugin {

    private static final Duration EXPIRY_PERIOD = Duration.ofSeconds(10);

    private Database database;
    private ScheduledTask expiryTask;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        for (String bundled : new String[] {"messages.yml", "lang/messages_ru.yml", "lang/messages_sr.yml"}) {
            if (!Path.of(getDataFolder().getPath(), bundled).toFile().exists()) {
                saveResource(bundled, false);
            }
        }
        FileConfiguration config = getConfig();
        Texts texts;
        AuctionSettings settings;
        try {
            texts = loadTexts(config.getString("messages-file", "messages.yml"), config.getString("economy.currency-name", "coins"));
            settings = new AuctionSettings(Duration.ofMinutes(config.getLong("auction.duration-minutes", 1440)),
                    config.getInt("auction.commission-basis-points", 0));
            database = Database.open(DbConfig.of(
                    config.getString("database.host", "127.0.0.1"), config.getInt("database.port", 3306),
                    config.getString("database.name", "auction"), config.getString("database.user", "auction"),
                    config.getString("database.password", ""), config.getInt("database.pool-size", 8)));
            int version = new Migrator(database).migrate();
            getLogger().info("Database ready, schema version " + version);
        } catch (RuntimeException e) {
            getLogger().log(Level.SEVERE, "Cannot start: " + e.getMessage(), e);
            getServer().getPluginManager().disablePlugin(this);
            return;
        }

        Scheduling scheduling = new Scheduling(this);
        PlayerGuard guard = new PlayerGuard();
        FileRequeueJournal journal = new FileRequeueJournal(getDataFolder().toPath().resolve("requeue.journal"));
        DeliveryService deliveries;
        if (config.getBoolean("delivery.enabled", true)) {
            deliveries = new DeliveryService(database, journal);
            getLogger().info("Deliveries: ON, items are handed out on this server (delivery.enabled: true)");
        } else {
            deliveries = DeliveryService.elsewhere(database);
            getLogger().info("Deliveries: OFF, items are only counted here and handed out on the server that has "
                    + "delivery.enabled: true; the requeue journal is not replayed on this server");
            int left = journal.sizeIfReadable().orElse(0); // unreadable: logged as SEVERE, the plugin still starts
            if (left > 0) {
                getLogger().warning(left + " requeue journal entries wait in " + getDataFolder().toPath().resolve(
                        "requeue.journal") + "; they are replayed only while delivery.enabled is true on this server");
            }
        }
        AuctionContext ctx = new AuctionContext(this, database, new EconomyService(database),
                new AuctionService(database, settings), deliveries,
                new FoliaInventoryPort(this, scheduling), scheduling, guard, texts);

        // Items taken back before the last stop must be back in the queue before any player can join.
        try {
            ctx.deliveries.flushRequeue();
        } catch (RuntimeException e) {
            getLogger().log(Level.WARNING, "requeue journal could not be replayed yet, the timer will retry", e);
        }
        getServer().getPluginManager().registerEvents(guard, this);
        getServer().getPluginManager().registerEvents(new JoinListener(ctx), this);
        Objects.requireNonNull(getCommand("balance")).setExecutor(new BalanceCommand(ctx));
        Objects.requireNonNull(getCommand("pay")).setExecutor(new PayCommand(ctx));
        AuctionCommand auctionCommand = new AuctionCommand(ctx);
        Objects.requireNonNull(getCommand("ah")).setExecutor(auctionCommand);
        Objects.requireNonNull(getCommand("ah")).setTabCompleter(auctionCommand);
        AdminCommand adminCommand = new AdminCommand(ctx);
        Objects.requireNonNull(getCommand("ahadmin")).setExecutor(adminCommand);
        Objects.requireNonNull(getCommand("ahadmin")).setTabCompleter(adminCommand);

        expiryTask = scheduling.asyncRepeating(task -> expire(ctx), EXPIRY_PERIOD, EXPIRY_PERIOD);
        getLogger().info("FoliaSafeAuction enabled");
    }

    /** Timer body, runs on the async scheduler: close due listings, then hand returns to sellers who are online. */
    private void expire(AuctionContext ctx) {
        try {
            Set<UUID> sellers = ExpirySweep.run(ctx.deliveries, ctx.auction);
            for (UUID seller : sellers) {
                Player online = Bukkit.getPlayer(seller);
                Object ticket = online == null ? null : ctx.guard.tryEnter(seller);
                if (ticket != null) {
                    boolean keepGuard = false;
                    try {
                        keepGuard = ctx.deliverAndReport(online, false, ticket);
                    } finally {
                        if (!keepGuard) {
                            ctx.guard.leave(seller, ticket);
                        }
                    }
                }
            }
        } catch (RuntimeException e) {
            getLogger().log(Level.WARNING, "expiry sweep failed, will retry", e);
        }
    }

    private Texts loadTexts(String fileName, String currency) {
        Path file = getDataFolder().toPath().resolve(fileName).normalize();
        if (!file.startsWith(getDataFolder().toPath().normalize())) {
            throw new IllegalArgumentException("messages-file must stay inside the plugin folder");
        }
        try (InputStream bundled = Objects.requireNonNull(getResource("messages.yml"), "bundled messages.yml missing")) {
            Messages defaults = Messages.load(bundled);
            return new Texts(Messages.load(file).withFallback(defaults), currency);
        } catch (IOException e) {
            throw new IllegalStateException("cannot read messages", e);
        }
    }

    @Override
    public void onDisable() {
        if (expiryTask != null) {
            expiryTask.cancel();
        }
        if (database != null) {
            database.close();
        }
    }
}
