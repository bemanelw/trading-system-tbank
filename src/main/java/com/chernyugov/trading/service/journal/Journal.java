package com.chernyugov.trading.service.journal;

import com.google.protobuf.MessageLite;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.zip.CRC32C;

import static java.nio.file.StandardOpenOption.CREATE_NEW;
import static java.nio.file.StandardOpenOption.WRITE;

public final class Journal implements AutoCloseable {
    private static final int MAGIC = 0x54424D44;
    private static final int VERSION = 1;
    private static final int HEADER_BYTES = 49;
    private static final int MAX_PAYLOAD = 16 * 1024 * 1024;
    private static final long SEGMENT_NANOS = TimeUnit.SECONDS.toNanos(30);
    public static final byte MARKET_DATA = 1;
    public static final byte CONNECTING = 2;
    public static final byte DISCONNECTED = 3;
    public static final byte STOPPED = 4;
    public static final byte CONFIGURATION = 5;

    public record Time(Instant utc, long monotonicNanos) {
        public static Time now() {
            return new Time(Instant.now(), System.nanoTime());
        }
    }

    public record Frame(long sequence, long connection, Instant receivedAt, long elapsedNanos,
                 long queueNanos, byte kind, byte[] payload) {}

    private record Pending(long connection, Time time, byte kind, MessageLite message, byte[] metadata) {}

    private static final Pending END = new Pending(0, null, (byte) 0, null, null);

    private final Path directory;
    private final long segmentBytes;
    private final long startedNanos = System.nanoTime();
    private final ArrayBlockingQueue<Pending> queue;
    private final CompletableFuture<Void> finished = new CompletableFuture<>();

    public Journal(Path directory, int capacity, long segmentBytes) {
        this(directory, capacity, segmentBytes, null);
    }

    public Journal(Path directory, int capacity, long segmentBytes, JournalRetentionService retention) {
        this.directory = directory;
        this.segmentBytes = segmentBytes;
        queue = new ArrayBlockingQueue<>(capacity);
        Thread.ofPlatform().name("market-data-journal").daemon().start(() -> write(retention));
    }

    public void marketData(long connection, Time time, MessageLite message) {
        append(new Pending(connection, time, MARKET_DATA, message, null));
    }

    public void mark(long connection, byte kind, String text) {
        append(new Pending(connection, Time.now(), kind, null, text.getBytes(StandardCharsets.UTF_8)));
    }

    public void markStopped(String text) throws InterruptedException {
        var entry = new Pending(0, Time.now(), STOPPED, null, text.getBytes(StandardCharsets.UTF_8));
        while (!queue.offer(entry, 200, TimeUnit.MILLISECONDS)) {
            checkWriter();
        }
    }

    private void append(Pending entry) {
        checkWriter();
        if (!queue.offer(entry)) {
            throw new IllegalStateException("Journal queue is full. Recording stopped with a data gap.");
        }
    }

    public void checkWriter() {
        if (finished.isDone()) {
            finished.join();
            throw new IllegalStateException("Journal is already closed");
        }
    }

    @Override
    public void close() throws IOException, InterruptedException {
        while (!finished.isDone() && !queue.offer(END, 200, TimeUnit.MILLISECONDS)) {
            // Only the control thread waits. The stream callback always uses offer().
        }
        try {
            finished.get();
        } catch (ExecutionException e) {
            throw new IOException("Market data could not be written", e.getCause());
        }
    }

    private void write(JournalRetentionService retention) {
        var header = ByteBuffer.allocate(HEADER_BYTES);
        var checksum = new CRC32C();
        long sequence = 0;
        long segmentNumber = 0;
        try {
            Pending entry = queue.take();
            while (entry != END) {
                String name = "%012d.mdj".formatted(++segmentNumber);
                Path temporary = directory.resolve(name + ".partial");
                try (var channel = FileChannel.open(temporary, CREATE_NEW, WRITE);
                     var output = new BufferedOutputStream(Channels.newOutputStream(channel), 256 * 1024)) {
                    writePrefix(output);
                    long bytes = 2L * Integer.BYTES;
                    long deadline = System.nanoTime() + SEGMENT_NANOS;
                    do {
                        long queueNanos = System.nanoTime() - entry.time.monotonicNanos;
                        byte[] payload = entry.message != null ? entry.message.toByteArray() : entry.metadata;
                        bytes += writeFrame(output, header, checksum, ++sequence, entry, queueNanos, payload);
                        long remaining = deadline - System.nanoTime();
                        if (bytes >= segmentBytes || remaining <= 0) {
                            break;
                        }
                        entry = queue.poll(remaining, TimeUnit.NANOSECONDS);
                    } while (entry != null && entry != END);
                    output.flush();
                    channel.force(false);
                }
                Files.move(temporary, directory.resolve(name));
                if (retention != null) {
                    retention.prune(directory);
                }
                if (entry != END) {
                    entry = queue.take();
                }
            }
            finished.complete(null);
        } catch (Throwable e) {
            finished.completeExceptionally(e);
        }
    }

    private static void writePrefix(OutputStream output) throws IOException {
        output.write(ByteBuffer.allocate(2 * Integer.BYTES).putInt(MAGIC).putInt(VERSION).array());
    }

    private long writeFrame(OutputStream output, ByteBuffer header, CRC32C crc, long sequence,
                            Pending entry, long queueNanos, byte[] payload) throws IOException {
        if (payload.length > MAX_PAYLOAD) {
            throw new IOException("Market data message exceeds the journal frame size");
        }
        header.clear();
        header.putLong(sequence).putLong(entry.connection)
                .putLong(entry.time.utc.getEpochSecond()).putInt(entry.time.utc.getNano())
                .putLong(entry.time.monotonicNanos - startedNanos).putLong(queueNanos)
                .put(entry.kind).putInt(payload.length);
        crc.reset();
        crc.update(header.array());
        crc.update(payload);
        output.write(header.array());
        output.write(payload);
        long checksum = crc.getValue();
        for (int shift = 24; shift >= 0; shift -= 8) {
            output.write((int) (checksum >>> shift) & 0xff);
        }
        return HEADER_BYTES + payload.length + Integer.BYTES;
    }

    public static final class Reader implements AutoCloseable {
        private final boolean partial;
        private final DataInputStream input;
        private final CRC32C crc = new CRC32C();
        private final byte[] headerBytes = new byte[HEADER_BYTES];

        public Reader(Path file) throws IOException {
            partial = file.getFileName().toString().endsWith(".partial");
            input = new DataInputStream(new BufferedInputStream(Files.newInputStream(file), 256 * 1024));
            try {
                if (input.readInt() != MAGIC || input.readInt() != VERSION) {
                    throw new IOException("Invalid journal header: " + file);
                }
            } catch (IOException e) {
                input.close();
                throw e;
            }
        }

        public Frame next() throws IOException {
            int first = input.read();
            if (first == -1) {
                return null;
            }
            try {
                headerBytes[0] = (byte) first;
                input.readFully(headerBytes, 1, HEADER_BYTES - 1);
                var header = ByteBuffer.wrap(headerBytes);
                long sequence = header.getLong();
                long connection = header.getLong();
                var time = Instant.ofEpochSecond(header.getLong(), header.getInt());
                long elapsed = header.getLong();
                long queueNanos = header.getLong();
                byte kind = header.get();
                int length = header.getInt();
                if (length < 0 || length > MAX_PAYLOAD) {
                    throw new IOException("Invalid frame length: " + length);
                }
                byte[] payload = new byte[length];
                input.readFully(payload);
                crc.reset();
                crc.update(headerBytes);
                crc.update(payload);
                if (input.readInt() != (int) crc.getValue()) {
                    throw new IOException("Journal checksum mismatch at sequence " + sequence);
                }
                return new Frame(sequence, connection, time, elapsed, queueNanos, kind, payload);
            } catch (EOFException e) {
                if (!partial) {
                    throw e;
                }
                return null;
            }
        }

        @Override
        public void close() throws IOException {
            input.close();
        }
    }
}
