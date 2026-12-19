package com.chernyugov.trading.service.journal;

import com.google.protobuf.Timestamp;
import ru.tinkoff.piapi.contract.v1.MarketDataResponse;
import ru.tinkoff.piapi.contract.v1.SubscriptionStatus;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;

public final class MarketJournalReport {
    private final Map<String, InstrumentStats> instruments = new TreeMap<>();
    private final MillisHistogram queueAge = new MillisHistogram();
    private long frames;
    private long connections;
    private long interruptions;
    private long heartbeats;
    private long partialSegments;
    private long bytes;
    private long elapsedNanos;
    private long confirmed;
    private long rejected;
    private Instant first;
    private Instant last;
    private String configuration = "missing";
    private String stop = "missing";

    public static void print(Path directory, PrintStream output) throws IOException {
        var report = new MarketJournalReport();
        Path configuration = directory.resolve(JournalRetentionService.CONFIGURATION);
        if (Files.isRegularFile(configuration)) {
            report.configure(Files.readString(configuration));
        }
        boolean trimmed = Files.exists(directory.resolve(JournalRetentionService.TRIMMED));
        try (var files = Files.list(directory)) {
            for (Path file : files.filter(path -> path.getFileName().toString().matches("\\d{12}\\.mdj(\\.partial)?"))
                    .sorted().toList()) {
                report.read(file, trimmed);
            }
        }
        if (report.frames == 0) {
            throw new IOException("No journal frames in " + directory);
        }
        output.println("Configuration " + report.configuration);
        output.printf(Locale.ROOT, "Recorded %s to %s UTC | %,d bytes%n", report.first, report.last, report.bytes);
        if (trimmed) {
            output.println("Older segments were removed by the retention policy.");
        }
        output.printf("Frames %d | connections %d | interruptions %d | heartbeats %d | partial segments %d%n",
                report.frames, report.connections, report.interruptions, report.heartbeats, report.partialSegments);
        output.printf("Subscription acknowledgements | confirmed %d | rejected %d%n", report.confirmed, report.rejected);
        output.println("Recorder stop " + report.stop);
        output.println("Journal queue age " + report.queueAge);
        report.instruments.forEach((uid, item) -> {
            double seconds = report.elapsedNanos / 1_000_000_000.0;
            output.printf(Locale.ROOT, "%s | books %d (%.2f/s) | inconsistent %d | trades %d (%.2f/s) | statuses %d%n",
                    uid, item.books, seconds > 0 ? item.books / seconds : 0, item.inconsistent,
                    item.trades, seconds > 0 ? item.trades / seconds : 0, item.statuses);
            output.println("  Exchange time to local receipt, books " + item.bookAge);
            output.println("  Exchange time to local receipt, trades " + item.tradeAge);
        });
    }

    private long sequence;

    private void read(Path file, boolean trimmed) throws IOException {
        long size = Files.size(file);
        bytes += size;
        boolean partial = file.getFileName().toString().endsWith(".partial");
        if (partial) {
            partialSegments++;
            if (size < 2L * Integer.BYTES) {
                return;
            }
        }
        try (var reader = new Journal.Reader(file)) {
            Journal.Frame frame;
            while ((frame = reader.next()) != null) {
                if (frames == 0 && trimmed) {
                    sequence = frame.sequence() - 1;
                }
                if (frame.sequence() != ++sequence) {
                    throw new IOException("Missing or out-of-order journal frame at sequence " + sequence);
                }
                frames++;
                accept(frame);
            }
        }
    }

    private void accept(Journal.Frame frame) throws IOException {
        if (first == null) {
            first = frame.receivedAt();
        }
        last = frame.receivedAt();
        elapsedNanos = frame.elapsedNanos();
        switch (frame.kind()) {
            case Journal.CONFIGURATION -> configure(metadata(frame));
            case Journal.CONNECTING -> connections++;
            case Journal.DISCONNECTED -> {
                if (!metadata(frame).equals("shutdown")) {
                    interruptions++;
                }
            }
            case Journal.STOPPED -> stop = metadata(frame);
            case Journal.MARKET_DATA -> {
                queueAge.add(TimeUnit.NANOSECONDS.toMillis(frame.queueNanos()));
                acceptMessage(frame.receivedAt(), MarketDataResponse.parseFrom(frame.payload()));
            }
            default -> throw new IOException("Unknown journal frame type " + frame.kind());
        }
    }

    private void configure(String value) throws IOException {
        configuration = value;
        String uidField = " instrument_uid=";
        int fieldStart = configuration.indexOf(uidField);
        if (fieldStart < 0) {
            throw new IOException("Instrument list missing from journal configuration");
        }
        for (String uid : configuration.substring(fieldStart + uidField.length()).split(",")) {
            instrument(uid);
        }
    }

    private static String metadata(Journal.Frame frame) {
        return new String(frame.payload(), StandardCharsets.UTF_8);
    }

    private void acceptMessage(Instant receivedAt, MarketDataResponse response) {
        switch (response.getPayloadCase()) {
            case ORDERBOOK -> {
                var book = response.getOrderbook();
                var stats = instrument(book.getInstrumentUid());
                stats.books++;
                if (!book.getIsConsistent()) {
                    stats.inconsistent++;
                }
                if (book.hasTime()) {
                    stats.bookAge.add(ageMillis(book.getTime(), receivedAt));
                }
            }
            case TRADE -> {
                var trade = response.getTrade();
                var stats = instrument(trade.getInstrumentUid());
                stats.trades++;
                if (trade.hasTime()) {
                    stats.tradeAge.add(ageMillis(trade.getTime(), receivedAt));
                }
            }
            case TRADING_STATUS -> instrument(response.getTradingStatus().getInstrumentUid()).statuses++;
            case SUBSCRIBE_ORDER_BOOK_RESPONSE -> response.getSubscribeOrderBookResponse().getOrderBookSubscriptionsList()
                    .forEach(subscription -> countAcknowledgement(subscription.getSubscriptionStatus()));
            case SUBSCRIBE_TRADES_RESPONSE -> response.getSubscribeTradesResponse().getTradeSubscriptionsList()
                    .forEach(subscription -> countAcknowledgement(subscription.getSubscriptionStatus()));
            case SUBSCRIBE_INFO_RESPONSE -> response.getSubscribeInfoResponse().getInfoSubscriptionsList()
                    .forEach(subscription -> countAcknowledgement(subscription.getSubscriptionStatus()));
            case PING -> heartbeats++;
            default -> { }
        }
    }

    private void countAcknowledgement(SubscriptionStatus status) {
        if (status == SubscriptionStatus.SUBSCRIPTION_STATUS_SUCCESS) {
            confirmed++;
        } else {
            rejected++;
        }
    }

    private InstrumentStats instrument(String uid) {
        return instruments.computeIfAbsent(uid, unused -> new InstrumentStats());
    }

    private static long ageMillis(Timestamp timestamp, Instant arrival) {
        return Duration.between(Instant.ofEpochSecond(timestamp.getSeconds(), timestamp.getNanos()), arrival).toMillis();
    }

    private static final class InstrumentStats {
        private final MillisHistogram bookAge = new MillisHistogram();
        private final MillisHistogram tradeAge = new MillisHistogram();
        private long books;
        private long inconsistent;
        private long trades;
        private long statuses;
    }

    private static final class MillisHistogram {
        private static final int MAX_MILLIS = 10_000;
        private final int[] bins = new int[MAX_MILLIS + 1];
        private long observed;
        private long negative;

        void add(long millis) {
            if (millis < 0) {
                negative++;
            } else {
                bins[Math.toIntExact(Math.min(millis, MAX_MILLIS))]++;
                observed++;
            }
        }

        private String percentile(int percent) {
            long rank = (observed * percent + 99) / 100;
            long cumulative = 0;
            for (int i = 0; i < bins.length; i++) {
                cumulative += bins[i];
                if (cumulative >= rank) {
                    return i == MAX_MILLIS ? ">=" + MAX_MILLIS : Integer.toString(i);
                }
            }
            throw new IllegalStateException("Invalid histogram");
        }

        @Override
        public String toString() {
            if (observed == 0) {
                return "no nonnegative observations, negative=" + negative;
            }
            return "p50=" + percentile(50) + " ms, p95=" + percentile(95) +
                    " ms, p99=" + percentile(99) + " ms, n=" + observed + ", negative=" + negative;
        }
    }
}
