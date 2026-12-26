package dev.vorosilov.foliasafeauction.core.money;

/** Outcome of a player-to-player transfer. */
public sealed interface PayResult {

    record Paid(long amount) implements PayResult {
    }

    record InvalidAmount() implements PayResult {
    }

    record SelfPayment() implements PayResult {
    }

    record InsufficientFunds(long balance, long required) implements PayResult {
    }
}
