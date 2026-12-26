package dev.vorosilov.foliasafeauction.plugin;

import dev.vorosilov.foliasafeauction.core.money.Money;
import dev.vorosilov.foliasafeauction.core.money.PayResult;
import java.util.Map;
import java.util.OptionalLong;
import org.bukkit.Bukkit;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.jetbrains.annotations.NotNull;

final class PayCommand implements CommandExecutor {

    private final AuctionContext ctx;

    PayCommand(AuctionContext ctx) {
        this.ctx = ctx;
    }

    @Override
    public boolean onCommand(@NotNull CommandSender sender, @NotNull Command command, @NotNull String label,
                             @NotNull String @NotNull [] args) {
        if (!(sender instanceof Player payer)) {
            return false;
        }
        if (args.length != 2) {
            ctx.send(payer, ctx.texts.render("pay.usage"));
            return true;
        }
        Player payee = Bukkit.getPlayerExact(args[0]);
        if (payee == null) {
            ctx.send(payer, ctx.texts.render("pay.unknown-player", Map.of("player", args[0])));
            return true;
        }
        OptionalLong amount = Money.parse(args[1]);
        if (amount.isEmpty()) {
            ctx.send(payer, ctx.texts.render("pay.invalid-amount"));
            return true;
        }
        ctx.dbTask(payer, () -> {
            ctx.economy.ensureAccount(payee.getUniqueId());
            PayResult result = ctx.economy.pay(payer.getUniqueId(), payee.getUniqueId(), amount.getAsLong());
            switch (result) {
                case PayResult.Paid paid -> {
                    String shown = ctx.texts.money(paid.amount());
                    ctx.send(payer, ctx.texts.render("pay.sent", Map.of("amount", shown, "player", payee.getName())));
                    ctx.send(payee, ctx.texts.render("pay.received", Map.of("amount", shown, "player", payer.getName())));
                }
                case PayResult.InvalidAmount invalid -> ctx.send(payer, ctx.texts.render("pay.invalid-amount"));
                case PayResult.SelfPayment self -> ctx.send(payer, ctx.texts.render("pay.self"));
                case PayResult.InsufficientFunds poor -> ctx.send(payer, ctx.texts.render("pay.insufficient",
                        Map.of("balance", ctx.texts.money(poor.balance()), "required", ctx.texts.money(poor.required()))));
            }
        });
        return true;
    }
}
