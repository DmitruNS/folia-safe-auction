package dev.vorosilov.foliasafeauction.core.db;

/** Unchecked wrapper for a storage failure. The transaction that raised it was rolled back or never committed. */
public class StorageException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    public StorageException(String message, Throwable cause) {
        super(message, cause);
    }
}
