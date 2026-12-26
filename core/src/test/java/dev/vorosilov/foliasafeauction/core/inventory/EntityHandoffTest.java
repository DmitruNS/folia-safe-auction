package dev.vorosilov.foliasafeauction.core.inventory;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class EntityHandoffTest {

    @Test
    void runsTheWorkAndReturnsItsResult() {
        String result = EntityHandoff.call((task, retired) -> {
            task.run();
            return true;
        }, () -> "done", "retired", Duration.ofSeconds(1));
        assertEquals("done", result);
    }

    @Test
    void aRetiredTargetYieldsTheFallback() {
        String result = EntityHandoff.call((task, retired) -> {
            retired.run();
            return true;
        }, () -> "done", "retired", Duration.ofSeconds(1));
        assertEquals("retired", result);
    }

    @Test
    void aCallThatTimedOutNeverRunsLater() {
        List<Runnable> queue = new ArrayList<>();
        AtomicInteger executions = new AtomicInteger();

        assertThrows(IllegalStateException.class, () -> EntityHandoff.call((task, retired) -> {
            queue.add(task); // the region is busy and does not get to it in time
            return true;
        }, () -> executions.incrementAndGet(), 0, Duration.ofMillis(100)));

        queue.forEach(Runnable::run); // the region catches up later
        assertEquals(0, executions.get(), "a task the caller gave up on must not touch the inventory afterwards");
    }
}
