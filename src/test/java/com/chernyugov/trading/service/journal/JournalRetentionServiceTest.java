package com.chernyugov.trading.service.journal;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class JournalRetentionServiceTest {
    @TempDir Path output;

    @Test
    void quotaRemovesOldCompletedSegmentAndPreservesActiveTemporarySegment() throws Exception {
        try (var storage = new JournalRetentionService(output.resolve("rolling"), Duration.ofDays(7), 128L * 1024 * 1024)) {
            var session = Files.createTempDirectory(storage.root(), "session-");
            var old = session.resolve("000000000001.mdj");
            var recent = session.resolve("000000000002.mdj");
            var active = session.resolve("000000000003.mdj.partial");
            for (Path path : new Path[]{old, recent, active}) {
                try (var file = new RandomAccessFile(path.toFile(), "rw")) {
                    file.setLength(70L * 1024 * 1024);
                }
            }
            Files.setLastModifiedTime(old, FileTime.from(Instant.now().minusSeconds(60)));
            storage.prune(session);
            assertFalse(Files.exists(old));
            assertTrue(Files.exists(recent));
            assertTrue(Files.exists(active));
        }
    }

    @Test
    void trimsExpiredFramesButKeepsManualRecordingAndReadableSuffix() throws Exception {
        Path manual = Files.createDirectories(output.resolve("session-123")).resolve("000000000001.mdj");
        Files.writeString(manual, "manual");
        var old = FileTime.from(Instant.now().minus(Duration.ofDays(8)));
        Files.setLastModifiedTime(manual, old);

        try (var storage = new JournalRetentionService(output.resolve("rolling"), Duration.ofDays(7), 128L * 1024 * 1024)) {
            var session = Files.createTempDirectory(storage.root(), "session-");
            storage.initialize(session, "depth=20 instrument_uid=example");
            try (var journal = new Journal(session, 16, 16, storage)) {
                journal.mark(1, Journal.CONNECTING, "connecting");
                journal.markStopped("shutdown");
            }
            var first = session.resolve("000000000001.mdj");
            Files.setLastModifiedTime(first, old);
            storage.prune(null);
            assertFalse(Files.exists(first));
            assertTrue(Files.exists(manual));
            var bytes = new ByteArrayOutputStream();
            MarketJournalReport.print(session, new PrintStream(bytes));
            assertTrue(bytes.toString().contains("Older segments were removed"));
            assertTrue(bytes.toString().contains("Recorder stop shutdown"));
        }
    }
}
