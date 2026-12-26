package dev.vorosilov.foliasafeauction.core.money;

import dev.vorosilov.foliasafeauction.core.db.Database;
import dev.vorosilov.foliasafeauction.core.db.Tx;
import java.util.UUID;

/** Balances, transfers and admin deposits. Every change writes its ledger rows in the same transaction. */
public final class EconomyService {

    private final Database database;

    public EconomyService(Database database) {
        this.database = database;
    }

    /** Creates the account row if missing. Idempotent and lock-free for existing rows. */
    public void ensureAccount(UUID player) {
        database.withConnection("ensureAccount", c -> {
            try (var ps = c.prepareStatement("INSERT IGNORE INTO accounts (player, balance) VALUES (?, 0)")) {
                ps.setString(1, player.toString());
                ps.executeUpdate();
            }
            return null;
        });
    }

    public long balance(UUID player) {
        return database.withConnection("balance", c -> AccountLocks.balance(c, player));
    }

    /** Admin credit from nowhere; ledger kind DEPOSIT has no payer. */
    public long deposit(UUID player, long amount) {
        if (amount <= 0 || amount > Money.MAX_AMOUNT) {
            throw new IllegalArgumentException("amount out of range: " + amount);
        }
        return database.inTransaction("deposit", c -> {
            AccountLocks.credit(c, player, amount);
            AccountLocks.ledger(c, UUID.randomUUID(), "DEPOSIT", null, player, amount, null);
            return Tx.commit(AccountLocks.balance(c, player));
        });
    }

    public PayResult pay(UUID payer, UUID payee, long amount) {
        if (amount <= 0 || amount > Money.MAX_AMOUNT) {
            return new PayResult.InvalidAmount();
        }
        if (payer.equals(payee)) {
            return new PayResult.SelfPayment();
        }
        UUID txRef = UUID.randomUUID();
        return database.inTransaction("pay", c -> {
            AccountLocks.lockInOrder(c, payer, payee);
            if (!AccountLocks.debit(c, payer, amount)) {
                return Tx.rollback(new PayResult.InsufficientFunds(AccountLocks.balance(c, payer), amount));
            }
            AccountLocks.credit(c, payee, amount);
            AccountLocks.ledger(c, txRef, "PAY", payer, payee, amount, null);
            return Tx.commit(new PayResult.Paid(amount));
        });
    }
}
