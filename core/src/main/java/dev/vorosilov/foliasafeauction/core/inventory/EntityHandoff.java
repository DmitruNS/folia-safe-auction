package dev.vorosilov.foliasafeauction.core.inventory;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

/**
 * Runs a piece of work on another thread (a player's entity scheduler) and waits for its result from a
 * worker thread. Kept free of any server API so its behaviour under lag can be tested.
 */
public final class EntityHandoff {

    /** Queues {@code task} on the target thread; {@code retired} runs instead if the target is gone. Returns false if refused at once. */
    public interface Submitter {
        boolean submit(Runnable task, Runnable retired);
    }

    private static final int NEW = 0;
    private static final int RUNNING = 1;
    private static final int CANCELLED = 2;
    private static final Duration RUNNING_GRACE = Duration.ofSeconds(60);

    private EntityHandoff() {
    }

    public static <T> T call(Submitter submitter, Supplier<T> work, T whenRetired, Duration timeout) {
        CompletableFuture<T> result = new CompletableFuture<>();
        AtomicInteger state = new AtomicInteger(NEW);
        boolean accepted = submitter.submit(() -> {
            if (!state.compareAndSet(NEW, RUNNING)) {
                return; // the caller timed out and walked away: this task must never touch anything
            }
            try {
                result.complete(work.get());
            } catch (Throwable e) {
                result.completeExceptionally(e);
            }
        }, () -> result.complete(whenRetired));
        if (!accepted) {
            return whenRetired;
        }
        try {
            return result.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted while waiting for the entity scheduler", e);
        } catch (TimeoutException e) {
            if (state.compareAndSet(NEW, CANCELLED)) {
                // From here on "timed out" means: did not run and never will.
                throw new IllegalStateException("entity scheduler did not run the task in time; it was cancelled", e);
            }
            return awaitRunningTask(result); // it had just started: its outcome is the truth
        } catch (ExecutionException e) {
            throw new IllegalStateException("entity scheduler task failed", e);
        }
    }

    private static <T> T awaitRunningTask(CompletableFuture<T> result) {
        try {
            return result.get(RUNNING_GRACE.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted while waiting for a running task", e);
        } catch (ExecutionException | TimeoutException e) {
            throw new IllegalStateException("entity scheduler task failed", e);
        }
    }
}
