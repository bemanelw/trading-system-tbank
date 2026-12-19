package com.chernyugov.trading.service.journal;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;

/** Only manages recorder-owned files under the rolling capture directory. */
public final class JournalRetentionService implements AutoCloseable {
    static final String TRIMMED = ".retained";
    static final String CONFIGURATION = "configuration.txt";

    private record Segment(Path path, long size, Instant written) {}

    private final Path root;
    private final Duration age;
    private final long maxBytes;
    private final FileChannel lockChannel;
    private final FileLock lock;

    public JournalRetentionService(Path root, Duration age, long maxBytes) throws IOException {
        if (age.isNegative() || age.isZero() || maxBytes < 128L * 1024 * 1024) {
            throw new IllegalArgumentException("Для журнала требуется положительный срок хранения и минимум 128 МиБ");
        }
        this.root = Files.createDirectories(root).toAbsolutePath().normalize();
        this.age = age;
        this.maxBytes = maxBytes;
        lockChannel = FileChannel.open(this.root.resolve(".writer.lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        try {
            lock = lockChannel.tryLock();
            if (lock == null) {
                throw new IOException("Каталог сырого журнала уже используется другим процессом");
            }
        } catch (IOException | RuntimeException e) {
            lockChannel.close();
            throw e;
        }
    }

    public Path root() {
        return root;
    }

    public void initialize(Path session, String configuration) throws IOException {
        Files.writeString(session.resolve(CONFIGURATION), configuration);
    }

    public synchronized void prune(Path active) throws IOException {
        var segments = new ArrayList<Segment>();
        try (var children = Files.list(root)) {
            for (Path dir : children.filter(JournalRetentionService::isSession).toList()) {
                try (var contents = Files.list(dir)) {
                    for (Path file : contents.filter(path -> isSegment(path, dir.equals(active))).toList()) {
                        segments.add(new Segment(file, Files.size(file),
                                Files.getLastModifiedTime(file, LinkOption.NOFOLLOW_LINKS).toInstant()));
                    }
                }
            }
        }
        segments.sort(Comparator.comparing(Segment::written).thenComparing(s -> s.path().toString()));
        long total = segments.stream().mapToLong(Segment::size).sum();
        Instant cutoff = Instant.now().minus(age);
        for (Segment segment : segments) {
            if (!segment.written().isBefore(cutoff) && total <= maxBytes) {
                break;
            }
            Path session = segment.path().getParent();
            Files.writeString(session.resolve(TRIMMED), "prefix trimmed", java.nio.file.StandardOpenOption.CREATE,
                    java.nio.file.StandardOpenOption.TRUNCATE_EXISTING, LinkOption.NOFOLLOW_LINKS);
            Files.delete(segment.path());
            total -= segment.size();
        }
    }

    private static boolean isSession(Path path) {
        return path.getFileName().toString().matches("session-[0-9]+")
                && Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS);
    }

    private static boolean isSegment(Path path, boolean active) {
        String pattern = active ? "\\d{12}\\.mdj" : "\\d{12}\\.mdj(\\.partial)?";
        return Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) && path.getFileName().toString().matches(pattern);
    }

    @Override
    public void close() throws IOException {
        try {
            lock.release();
        } finally {
            lockChannel.close();
        }
    }
}
