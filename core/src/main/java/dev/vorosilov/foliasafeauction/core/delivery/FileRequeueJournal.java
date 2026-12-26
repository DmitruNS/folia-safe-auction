package dev.vorosilov.foliasafeauction.core.delivery;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalInt;
import java.util.UUID;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * One entry per line: the delivery id and the attempt token of its failed record, separated by a space. Appends are fsynced before returning; removal rewrites the file to a temporary
 * name, fsyncs it and moves it over the old one atomically. The directory is fsynced after the file is created and
 * after the move, so a power loss cannot undo either. Unreadable lines (a torn last write) are ignored, and an
 * append after a torn line starts on a new line so that it is not glued to the torn one.
 */
public final class FileRequeueJournal implements RequeueJournal {

    private static final Logger LOG = Logger.getLogger(FileRequeueJournal.class.getName());

    private final Path file;
    /** Size and modification time of the file the last warning was about: warn once per state, not per timer tick. */
    private String warnedState;

    public FileRequeueJournal(Path file) {
        this.file = file;
    }

    @Override
    public synchronized void append(UUID deliveryId, UUID attempt) {
        try {
            Path dir = file.toAbsolutePath().getParent();
            Files.createDirectories(dir);
            boolean created = !Files.exists(file);
            // READ and APPEND cannot be combined; the instance is synchronized and the file has one writer.
            try (FileChannel channel = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.READ,
                    StandardOpenOption.WRITE)) {
                String line = (endsWithoutNewline(channel) ? "\n" : "") + deliveryId + " " + attempt + "\n";
                channel.position(channel.size());
                writeFully(channel, line);
                channel.force(true);
            }
            if (created) {
                forceDirectory(dir);
            }
        } catch (IOException e) {
            throw new UncheckedIOException("cannot write the requeue journal " + file, e);
        }
    }

    @Override
    public synchronized void remove(UUID deliveryId) {
        Map<UUID, UUID> remaining = pending();
        if (remaining.remove(deliveryId) == null) {
            return;
        }
        try {
            Path temp = file.resolveSibling(file.getFileName() + ".tmp");
            StringBuilder text = new StringBuilder();
            remaining.forEach((id, attempt) -> text.append(id).append(' ').append(attempt).append('\n'));
            try (FileChannel channel = FileChannel.open(temp, StandardOpenOption.CREATE, StandardOpenOption.WRITE,
                    StandardOpenOption.TRUNCATE_EXISTING)) {
                writeFully(channel, text.toString());
                channel.force(true);
            }
            Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            forceDirectory(file.toAbsolutePath().getParent());
        } catch (IOException e) {
            throw new UncheckedIOException("cannot rewrite the requeue journal " + file, e);
        }
    }

    /**
     * Number of entries, or empty if the file cannot be read (logged as SEVERE with the path). For startup checks
     * that must not stop the plugin.
     */
    public OptionalInt sizeIfReadable() {
        try {
            return OptionalInt.of(pending().size());
        } catch (UncheckedIOException e) {
            LOG.log(Level.SEVERE, "cannot read the requeue journal " + file + "; check its permissions and the disk", e);
            return OptionalInt.empty();
        }
    }

    private static boolean endsWithoutNewline(FileChannel channel) throws IOException {
        long size = channel.size();
        if (size == 0) {
            return false;
        }
        ByteBuffer last = ByteBuffer.allocate(1);
        channel.read(last, size - 1);
        return last.get(0) != '\n';
    }

    private static void writeFully(FileChannel channel, String text) throws IOException {
        ByteBuffer bytes = ByteBuffer.wrap(text.getBytes(StandardCharsets.UTF_8));
        while (bytes.hasRemaining()) {
            channel.write(bytes);
        }
    }

    /** Makes a new or renamed directory entry durable (Linux and macOS; a no-op where directories cannot be opened). */
    private static void forceDirectory(Path dir) throws IOException {
        try (FileChannel channel = FileChannel.open(dir, StandardOpenOption.READ)) {
            channel.force(true);
        } catch (IOException e) {
            if (!System.getProperty("os.name", "").startsWith("Windows")) {
                throw e;
            }
        }
    }

    @Override
    public synchronized Map<UUID, UUID> pending() {
        Map<UUID, UUID> entries = new LinkedHashMap<>();
        if (!Files.exists(file)) {
            return entries;
        }
        try {
            String state = Files.size(file) + "@" + Files.getLastModifiedTime(file).toMillis();
            boolean warn = !state.equals(warnedState);
            List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
            for (int i = 0; i < lines.size(); i++) {
                String line = lines.get(i).strip();
                if (line.isEmpty()) {
                    continue;
                }
                String[] parts = line.split(" ");
                try {
                    if (parts.length != 2) {
                        throw new IllegalArgumentException("expected <delivery id> <attempt token>");
                    }
                    entries.put(UUID.fromString(parts[0]), UUID.fromString(parts[1]));
                } catch (IllegalArgumentException e) {
                    if (!warn) {
                        continue;
                    }
                    warnedState = state;
                    LOG.warning("ignoring unreadable line " + (i + 1) + " of the requeue journal " + file
                            + " (a torn last write or a foreign format): " + line);
                }
            }
            return entries;
        } catch (IOException e) {
            throw new UncheckedIOException("cannot read the requeue journal " + file, e);
        }
    }
}
