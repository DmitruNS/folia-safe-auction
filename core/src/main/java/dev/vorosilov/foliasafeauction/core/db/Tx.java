package dev.vorosilov.foliasafeauction.core.db;

/** Result of a transaction body: a value plus the decision to commit or roll back. */
public record Tx<T>(T value, boolean commit) {

    public static <T> Tx<T> commit(T value) {
        return new Tx<>(value, true);
    }

    /** Business-level refusal: the work done so far is rolled back, the value is still returned to the caller. */
    public static <T> Tx<T> rollback(T value) {
        return new Tx<>(value, false);
    }
}
