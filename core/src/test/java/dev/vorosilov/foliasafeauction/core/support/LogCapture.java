package dev.vorosilov.foliasafeauction.core.support;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

/** Records what one class logs at a given level while the capture is open. */
public final class LogCapture extends Handler implements AutoCloseable {

    private final Logger logger;
    private final Level level;
    private final List<String> messages = new CopyOnWriteArrayList<>();

    public LogCapture(Class<?> source, Level level) {
        this.logger = Logger.getLogger(source.getName());
        this.level = level;
        logger.addHandler(this);
    }

    public boolean has(String fragment) {
        return count(fragment) > 0;
    }

    public long count(String fragment) {
        return messages.stream().filter(m -> m.contains(fragment)).count();
    }

    @Override
    public void publish(LogRecord record) {
        if (record.getLevel() == level) {
            messages.add(String.valueOf(record.getMessage()));
        }
    }

    @Override
    public void flush() {
    }

    @Override
    public void close() {
        logger.removeHandler(this);
    }
}
