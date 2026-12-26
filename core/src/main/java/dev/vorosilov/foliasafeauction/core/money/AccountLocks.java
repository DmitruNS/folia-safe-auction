package dev.vorosilov.foliasafeauction.core.money;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.List;
import java.util.UUID;

/**
 * Row-lock helper shared by every transaction that touches two accounts.
 *
 * <p>Accounts are always locked in ascending order of their UUID text. Opposite transfers (A pays B while B
 * pays A) therefore queue behind each other instead of deadlocking.
 */
public final class AccountLocks {

    private AccountLocks() {
    }

    public static void lockInOrder(Connection c, UUID first, UUID second) throws SQLException {
        List<String> ordered = List.of(first.toString(), second.toString()).stream().sorted().distinct().toList();
        try (PreparedStatement ps = c.prepareStatement("SELECT balance FROM accounts WHERE player = ? FOR UPDATE")) {
            for (String player : ordered) {
                ps.setString(1, player);
                ps.executeQuery().close();
            }
        }
    }

    /** Conditional debit: affects zero rows when the balance would go negative. */
    public static boolean debit(Connection c, UUID player, long amount) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "UPDATE accounts SET balance = balance - ? WHERE player = ? AND balance >= ?")) {
            ps.setLong(1, amount);
            ps.setString(2, player.toString());
            ps.setLong(3, amount);
            return ps.executeUpdate() == 1;
        }
    }

    public static void credit(Connection c, UUID player, long amount) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO accounts (player, balance) VALUES (?, ?) "
                        + "ON DUPLICATE KEY UPDATE balance = balance + VALUES(balance)")) {
            ps.setString(1, player.toString());
            ps.setLong(2, amount);
            ps.executeUpdate();
        }
    }

    public static long balance(Connection c, UUID player) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT balance FROM accounts WHERE player = ?")) {
            ps.setString(1, player.toString());
            try (var rs = ps.executeQuery()) {
                return rs.next() ? rs.getLong(1) : 0L;
            }
        }
    }

    public static void ledger(Connection c, UUID txRef, String kind, UUID payer, UUID payee, long amount,
                              UUID listingId) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO ledger (tx_ref, kind, payer, payee, amount, listing_id) VALUES (?, ?, ?, ?, ?, ?)")) {
            ps.setString(1, txRef.toString());
            ps.setString(2, kind);
            ps.setString(3, payer == null ? null : payer.toString());
            ps.setString(4, payee == null ? null : payee.toString());
            ps.setLong(5, amount);
            ps.setString(6, listingId == null ? null : listingId.toString());
            ps.executeUpdate();
        }
    }
}
