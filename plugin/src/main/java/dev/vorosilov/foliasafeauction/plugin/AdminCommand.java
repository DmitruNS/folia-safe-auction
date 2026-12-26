package dev.vorosilov.foliasafeauction.plugin;

import dev.vorosilov.foliasafeauction.core.money.Money;
import dev.vorosilov.foliasafeauction.core.selftest.SelfTest;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import org.bukkit.Bukkit;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabExecutor;
import org.bukkit.entity.Player;
import org.jetbrains.annotations.NotNull;

/** {@code /ahadmin give <player> <amount>} and {@code /ahadmin selftest <buyers>}. */
final class AdminCommand implements TabExecutor {

    private final AuctionContext ctx;

    AdminCommand(AuctionContext ctx) {
        this.ctx = ctx;
    }

    @Override
    public boolean onCommand(@NotNull CommandSender sender, @NotNull Command command, @NotNull String label,
                             @NotNull String @NotNull [] args) {
        if (!sender.hasPermission("foliasafeauction.admin")) {
            ctx.send(sender, ctx.texts.render("error.no-permission"));
            return true;
        }
        if (args.length == 3 && args[0].equalsIgnoreCase("give")) {
            give(sender, args[1], args[2]);
        } else if (args.length == 2 && args[0].equalsIgnoreCase("selftest")) {
            selftest(sender, args[1]);
        } else {
            ctx.send(sender, ctx.texts.render("admin.usage"));
        }
        return true;
    }

    @Override
    public List<String> onTabComplete(@NotNull CommandSender sender, @NotNull Command command, @NotNull String alias,
                                      @NotNull String @NotNull [] args) {
        return args.length == 1 ? List.of("give", "selftest") : List.of();
    }

    private void give(CommandSender sender, String name, String amountText) {
        Player target = Bukkit.getPlayerExact(name);
        OptionalLong amount = Money.parse(amountText);
        if (target == null) {
            ctx.send(sender, ctx.texts.render("pay.unknown-player", Map.of("player", name)));
        } else if (amount.isEmpty()) {
            ctx.send(sender, ctx.texts.render("pay.invalid-amount"));
        } else {
            ctx.dbTask(sender, () -> {
                ctx.economy.ensureAccount(target.getUniqueId());
                ctx.economy.deposit(target.getUniqueId(), amount.getAsLong());
                ctx.send(sender, ctx.texts.render("admin.gave", Map.of(
                        "amount", ctx.texts.money(amount.getAsLong()), "player", target.getName())));
            });
        }
    }

    private void selftest(CommandSender sender, String countText) {
        int buyers;
        try {
            buyers = Integer.parseInt(countText);
        } catch (NumberFormatException e) {
            buyers = -1;
        }
        if (buyers < 2 || buyers > 512) {
            ctx.send(sender, ctx.texts.render("admin.selftest-bad-count"));
            return;
        }
        int count = buyers;
        ctx.send(sender, ctx.texts.render("admin.selftest-start", Map.of("buyers", String.valueOf(count))));
        ctx.dbTask(sender, () -> {
            SelfTest.Report report = new SelfTest(ctx.database, ctx.auction, ctx.economy)
                    .run(count, ctx.scheduling.asyncExecutor());
            ctx.plugin.getLogger().info(report.line());
            ctx.scheduling.reply(sender, () -> sender.sendMessage(net.kyori.adventure.text.Component.text(report.line())));
        });
    }
}
