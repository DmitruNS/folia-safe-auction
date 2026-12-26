package dev.vorosilov.foliasafeauction.plugin;

import dev.vorosilov.foliasafeauction.core.auction.BuyResult;
import dev.vorosilov.foliasafeauction.core.auction.CloseResult;
import dev.vorosilov.foliasafeauction.core.auction.ListResult;
import dev.vorosilov.foliasafeauction.core.auction.ListingView;
import dev.vorosilov.foliasafeauction.core.money.Money;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.UUID;
import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabExecutor;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.jetbrains.annotations.NotNull;

/** {@code /ah}: list, sell, buy, cancel, claim. Handlers only parse; storage work is scheduled off-thread. */
final class AuctionCommand implements TabExecutor {

    private static final int PAGE_SIZE = 8;
    private static final List<String> SUBCOMMANDS = List.of("list", "sell", "buy", "cancel", "claim");

    private final AuctionContext ctx;

    AuctionCommand(AuctionContext ctx) {
        this.ctx = ctx;
    }

    @Override
    public boolean onCommand(@NotNull CommandSender sender, @NotNull Command command, @NotNull String label,
                             @NotNull String @NotNull [] args) {
        String sub = args.length == 0 ? "list" : args[0].toLowerCase(java.util.Locale.ROOT);
        switch (sub) {
            case "list" -> list(sender, args);
            case "sell" -> withPlayer(sender, p -> sell(p, args));
            case "buy" -> withPlayer(sender, p -> buy(p, args));
            case "cancel" -> withPlayer(sender, p -> cancel(p, args));
            case "claim" -> withPlayer(sender, this::claim);
            default -> ctx.send(sender, ctx.texts.render("auction.usage"));
        }
        return true;
    }

    @Override
    public List<String> onTabComplete(@NotNull CommandSender sender, @NotNull Command command, @NotNull String alias,
                                      @NotNull String @NotNull [] args) {
        if (args.length != 1) {
            return List.of();
        }
        String prefix = args[0].toLowerCase(java.util.Locale.ROOT);
        return SUBCOMMANDS.stream().filter(s -> s.startsWith(prefix)).toList();
    }

    private void withPlayer(CommandSender sender, java.util.function.Consumer<Player> action) {
        if (sender instanceof Player player) {
            action.accept(player);
        } else {
            ctx.send(sender, ctx.texts.render("auction.usage"));
        }
    }

    // ---- list --------------------------------------------------------------------------------------------

    private void list(CommandSender sender, String[] args) {
        int requested = 1;
        if (args.length > 1) {
            try {
                requested = Math.max(1, Integer.parseInt(args[1]));
            } catch (NumberFormatException e) {
                ctx.send(sender, ctx.texts.render("auction.usage"));
                return;
            }
        }
        int wanted = requested;
        ctx.dbTask(sender, () -> {
            long total = ctx.auction.countActive();
            int pages = (int) Math.max(1, (total + PAGE_SIZE - 1) / PAGE_SIZE);
            int page = Math.min(wanted, pages);
            List<ListingView> views = ctx.auction.active((page - 1) * PAGE_SIZE, PAGE_SIZE);
            List<Component> lines = new ArrayList<>();
            for (ListingView view : views) {
                lines.add(line(sender, view));
            }
            Component header = ctx.texts.render("auction.header",
                    Map.of("page", String.valueOf(page), "pages", String.valueOf(pages)));
            ctx.scheduling.reply(sender, () -> {
                sender.sendMessage(header);
                if (lines.isEmpty()) {
                    sender.sendMessage(ctx.texts.render("auction.empty"));
                }
                lines.forEach(sender::sendMessage);
            });
        });
    }

    private Component line(CommandSender sender, ListingView view) {
        Component item;
        int amount;
        try {
            ItemStack stack = ItemStack.deserializeBytes(view.item());
            item = stack.displayName();
            amount = stack.getAmount();
        } catch (RuntimeException e) {
            item = ctx.texts.renderLine("auction.unknown-item", Map.of(), Map.of());
            amount = 0;
        }
        String sellerName = Bukkit.getOfflinePlayer(view.seller()).getName();
        boolean own = sender instanceof Player p && p.getUniqueId().equals(view.seller());
        return ctx.texts.renderLine(own ? "auction.line-own" : "auction.line", Map.of(
                "id", view.id().toString(),
                "short", view.id().toString().substring(0, 8),
                "amount", String.valueOf(amount),
                "price", ctx.texts.money(view.price()),
                "seller", sellerName != null ? sellerName : view.seller().toString().substring(0, 8),
                "time", Texts.duration(view.secondsLeft())), Map.of("item", item));
    }

    // ---- sell / buy / cancel / claim ---------------------------------------------------------------------

    private void sell(Player player, String[] args) {
        if (args.length != 2) {
            ctx.send(player, ctx.texts.render("auction.usage"));
            return;
        }
        OptionalLong price = Money.parse(args[1]);
        if (price.isEmpty()) {
            ctx.send(player, ctx.texts.render("auction.sell-invalid-price"));
            return;
        }
        ctx.playerTask(player, ticket -> {
            ListResult result = ctx.auction.list(player.getUniqueId(), price.getAsLong(), ctx.inventory);
            switch (result) {
                case ListResult.Listed listed -> ctx.send(player, ctx.texts.render("auction.sell-done", Map.of(
                        "price", ctx.texts.money(price.getAsLong()), "id", listed.listingId().toString())));
                case ListResult.NothingToSell nothing -> ctx.send(player, ctx.texts.render("auction.sell-nothing"));
                case ListResult.Failed failed -> ctx.send(player, ctx.texts.render(switch (failed.reason()) {
                    case STORAGE -> "auction.sell-failed";
                    case ESCROW_LOST -> "auction.sell-escrow-lost";
                    case ESCROW_LOST_AFTER_SALE -> "auction.sell-escrow-review";
                }));
                case ListResult.Unresolved unresolved -> {
                    ctx.send(player, ctx.texts.render("auction.sell-unresolved"));
                    ctx.settleInBackground(player, java.util.List.of(unresolved.listingId()), ticket);
                    return false; // the guard stays on until the listing is settled
                }
            }
            if (result instanceof ListResult.Failed failed
                    && failed.reason() == ListResult.Reason.ESCROW_LOST_AFTER_SALE) {
                ctx.plugin.getLogger().severe("Escrow lost after sale for seller " + player.getUniqueId()
                        + "; item may be duplicated, review the listing and the ledger.");
            }
            return true;
        });
    }

    private static UUID parseId(String text) {
        try {
            return UUID.fromString(text);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private void buy(Player player, String[] args) {
        UUID listingId = args.length == 2 ? parseId(args[1]) : null;
        if (listingId == null) {
            ctx.send(player, ctx.texts.render("auction.buy-invalid-id"));
            return;
        }
        ctx.playerTask(player, ticket -> {
            boolean[] keepGuard = {false};
            switch (ctx.auction.buy(player.getUniqueId(), listingId)) {
                case BuyResult.Bought bought -> {
                    ctx.send(player, ctx.texts.render("auction.buy-done",
                            Map.of("price", ctx.texts.money(bought.price()))));
                    keepGuard[0] = ctx.deliverAndReport(player, false, ticket);
                }
                case BuyResult.AlreadySoldOrGone gone -> ctx.send(player, ctx.texts.render("auction.buy-gone"));
                case BuyResult.OwnListing own -> ctx.send(player, ctx.texts.render("auction.buy-own"));
                case BuyResult.InsufficientFunds poor -> ctx.send(player, ctx.texts.render("auction.buy-insufficient",
                        Map.of("balance", ctx.texts.money(poor.balance()), "required", ctx.texts.money(poor.required()))));
            }
            return !keepGuard[0];
        });
    }

    private void cancel(Player player, String[] args) {
        UUID listingId = args.length == 2 ? parseId(args[1]) : null;
        if (listingId == null) {
            ctx.send(player, ctx.texts.render("auction.buy-invalid-id"));
            return;
        }
        ctx.playerTask(player, ticket -> {
            boolean[] keepGuard = {false};
            switch (ctx.auction.cancel(player.getUniqueId(), listingId)) {
                case CloseResult.Cancelled cancelled -> {
                    ctx.send(player, ctx.texts.render("auction.cancel-done"));
                    keepGuard[0] = ctx.deliverAndReport(player, false, ticket);
                }
                case CloseResult.NotYours notYours -> ctx.send(player, ctx.texts.render("auction.cancel-not-yours"));
                case CloseResult.NotActive notActive -> ctx.send(player, ctx.texts.render("auction.cancel-not-active"));
            }
            return !keepGuard[0];
        });
    }

    private void claim(Player player) {
        ctx.playerTask(player, ticket -> !ctx.deliverAndReport(player, true, ticket));
    }
}
