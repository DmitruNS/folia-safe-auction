package dev.vorosilov.foliasafeauction.core.support;

import dev.vorosilov.foliasafeauction.core.delivery.RequeueJournal;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * An in-memory requeue journal a test can steer: it can freeze one thread right after that thread took its
 * snapshot of the pending ids (a timer that stalls on a slow database), and it can refuse to drop entries
 * (a full disk at the moment the journal is rewritten).
 */
public final class ControlledJournal implements RequeueJournal {

    private final RequeueJournal delegate = RequeueJournal.inMemory();
    private final CountDownLatch frozen = new CountDownLatch(1);
    private final CountDownLatch released = new CountDownLatch(1);
    private volatile Thread freezeThread;
    private volatile boolean removeFails;

    /** The next {@link #pending()} call made by the calling thread returns its snapshot only after {@link #release()}. */
    public void freezeNextSnapshotOfThisThread() {
        freezeThread = Thread.currentThread();
    }

    public boolean awaitFrozen(Duration timeout) throws InterruptedException {
        return frozen.await(timeout.toMillis(), TimeUnit.MILLISECONDS);
    }

    public void release() {
        released.countDown();
    }

    public void setRemoveFails(boolean fails) {
        this.removeFails = fails;
    }

    @Override
    public void append(UUID deliveryId, UUID attempt) {
        delegate.append(deliveryId, attempt);
    }

    @Override
    public void remove(UUID deliveryId) {
        if (removeFails) {
            throw new UncheckedIOException("cannot rewrite the requeue journal (test)", new IOException("No space left on device"));
        }
        delegate.remove(deliveryId);
    }

    @Override
    public Map<UUID, UUID> pending() {
        Map<UUID, UUID> snapshot = delegate.pending();
        if (Thread.currentThread() == freezeThread) {
            freezeThread = null;
            frozen.countDown();
            try {
                if (!released.await(30, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("test never released the frozen snapshot");
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
        }
        return snapshot;
    }
}
