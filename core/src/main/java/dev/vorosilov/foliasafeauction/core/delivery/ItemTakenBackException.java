package dev.vorosilov.foliasafeauction.core.delivery;

import dev.vorosilov.foliasafeauction.core.db.StorageException;

/** Recording a delivery failed and the item was taken back out of the inventory: it waits in the queue again. */
public final class ItemTakenBackException extends StorageException {
    private static final long serialVersionUID = 1L;

    public ItemTakenBackException(StorageException cause) {
        super("delivery could not be recorded; the item went back to the queue", cause);
    }
}
