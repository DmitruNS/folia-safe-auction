package dev.vorosilov.foliasafeauction.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.vorosilov.foliasafeauction.core.delivery.FileRequeueJournal;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.OptionalInt;
import java.util.logging.Level;
import java.util.UUID;
import dev.vorosilov.foliasafeauction.core.support.LogCapture;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class FileRequeueJournalTest {

    @Test
    void entriesSurviveANewInstanceAndRemovalIsDurable(@TempDir Path dir) {
        Path file = dir.resolve("sub/requeue.journal");
        UUID a = UUID.randomUUID();
        UUID b = UUID.randomUUID();
        UUID ta = UUID.randomUUID();
        UUID tb = UUID.randomUUID();
        FileRequeueJournal first = new FileRequeueJournal(file);
        first.append(a, ta);
        first.append(b, tb);

        FileRequeueJournal second = new FileRequeueJournal(file);
        assertEquals(Map.of(a, ta, b, tb), second.pending());
        second.remove(a);
        second.remove(a);

        assertEquals(Map.of(b, tb), new FileRequeueJournal(file).pending());
    }

    @Test
    void aTornLastLineIsIgnored(@TempDir Path dir) throws IOException {
        Path file = dir.resolve("requeue.journal");
        UUID a = UUID.randomUUID();
        UUID ta = UUID.randomUUID();
        Files.writeString(file, a + " " + ta + "\n" + UUID.randomUUID() + " 1234-torn-li");

        assertEquals(Map.of(a, ta), new FileRequeueJournal(file).pending());
    }

    @Test
    void anEntryAppendedAfterATornLastLineIsStillRead(@TempDir Path dir) throws IOException {
        Path file = dir.resolve("requeue.journal");
        UUID a = UUID.randomUUID();
        UUID b = UUID.randomUUID();
        UUID ta = UUID.randomUUID();
        UUID tb = UUID.randomUUID();
        Files.writeString(file, a + " " + ta + "\n1234-torn-li"); // the process died in the middle of an append

        new FileRequeueJournal(file).append(b, tb);

        assertEquals(Map.of(a, ta, b, tb), new FileRequeueJournal(file).pending());
    }

    @Test
    void aLineOfAnotherFormatIsSkippedWithAWarning(@TempDir Path dir) throws IOException {
        Path file = dir.resolve("requeue.journal");
        UUID old = UUID.randomUUID();
        UUID a = UUID.randomUUID();
        UUID ta = UUID.randomUUID();
        Files.writeString(file, old + "\n" + a + " " + ta + "\n"); // first line: an id without a token

        try (LogCapture warnings = new LogCapture(FileRequeueJournal.class, Level.WARNING)) {
            assertEquals(Map.of(a, ta), new FileRequeueJournal(file).pending());
            assertTrue(warnings.has("line 1 of the requeue journal"), "not skipped silently");
        }
    }

    @Test
    void aTornLineIsReportedOncePerFileStateNotOnEveryRead(@TempDir Path dir) throws IOException {
        Path file = dir.resolve("requeue.journal");
        Files.writeString(file, UUID.randomUUID() + " " + UUID.randomUUID() + "\n1234-torn-li");
        FileRequeueJournal journal = new FileRequeueJournal(file);

        try (LogCapture warnings = new LogCapture(FileRequeueJournal.class, Level.WARNING)) {
            for (int tick = 0; tick < 5; tick++) {
                journal.pending(); // the 10 s timer and every player pass read the journal
            }
            assertEquals(1, warnings.count("unreadable line"), "one warning while the file stays the same");
            journal.append(UUID.randomUUID(), UUID.randomUUID()); // the file changes: one new warning is fine
            journal.pending();
            journal.pending();
            assertEquals(2, warnings.count("unreadable line"));
        }
    }

    @Test
    void anUnreadableJournalIsReportedWithoutThrowing(@TempDir Path dir) throws IOException {
        Path file = dir.resolve("requeue.journal");
        Files.createDirectories(file); // a directory where the file should be: reading it fails

        try (LogCapture severe = new LogCapture(FileRequeueJournal.class, Level.SEVERE)) {
            assertEquals(OptionalInt.empty(), new FileRequeueJournal(file).sizeIfReadable());
            assertTrue(severe.has(file.toString()), "the path is in the message");
        }
    }
}
