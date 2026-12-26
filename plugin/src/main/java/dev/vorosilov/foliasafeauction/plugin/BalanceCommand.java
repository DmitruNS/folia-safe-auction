package dev.vorosilov.foliasafeauction.plugin;

import java.util.Map;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.jetbrains.annotations.NotNull;

final class BalanceCommand implements CommandExecutor {

    private final AuctionContext ctx;

    BalanceCommand(AuctionContext ctx) {
        this.ctx = ctx;
    }

    @Override
    public boolean onCommand(@NotNull CommandSender sender, @NotNull Command command, @NotNull String label,
                             @NotNull String @NotNull [] args) {
        if (!(sender instanceof Player player)) {
            return false;
        }
        ctx.dbTask(player, () -> {
            long balance = ctx.economy.balance(player.getUniqueId());
            ctx.send(player, ctx.texts.render("balance.show", Map.of("amount", ctx.texts.money(balance))));
        });
        return true;
    }
}
