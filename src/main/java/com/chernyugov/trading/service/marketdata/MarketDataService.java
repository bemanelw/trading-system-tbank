package com.chernyugov.trading.service.marketdata;

import com.chernyugov.trading.config.LocalSettings;
import com.chernyugov.trading.entity.MarketInstrument;
import com.chernyugov.trading.service.journal.Journal;
import com.chernyugov.trading.service.journal.JournalRetentionService;
import com.chernyugov.trading.service.tbank.TinkoffGrpcChannelFactory;
import io.grpc.Channel;
import io.grpc.StatusRuntimeException;
import ru.tinkoff.piapi.contract.v1.InstrumentIdType;
import ru.tinkoff.piapi.contract.v1.InstrumentRequest;
import ru.tinkoff.piapi.contract.v1.InstrumentsServiceGrpc;
import ru.tinkoff.piapi.contract.v1.MarketDataStreamServiceGrpc;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

public final class MarketDataService {
    private static final String TOKEN_KEY = "TINVEST_READ_ONLY_TOKEN";
    private static final int QUEUE_CAPACITY = 32_768;
    private static final int MAX_INSTRUMENTS = 150;
    private static final long SEGMENT_BYTES = 64L * 1024 * 1024;

    public static List<String> validateInstruments(List<String> values) {
        if (values.isEmpty() || values.size() > MAX_INSTRUMENTS) {
            throw new IllegalArgumentException("Укажите от 1 до " + MAX_INSTRUMENTS + " инструментов");
        }
        var normalized = values.stream().map(value -> {
            if (value.length() == 36) {
                return UUID.fromString(value).toString();
            }
            if (value.matches("[A-Za-z0-9][A-Za-z0-9_-]{0,23}")) {
                return value.toUpperCase(Locale.ROOT);
            }
            throw new IllegalArgumentException("Ожидается тикер TQBR или UID инструмента");
        }).toList();
        if (normalized.stream().distinct().count() != normalized.size()) {
            throw new IllegalArgumentException("Список инструментов содержит дубликаты");
        }
        return normalized;
    }

    private static List<MarketInstrument> resolveInstruments(Channel channel, List<String> values, BooleanSupplier stopping) {
        var client = InstrumentsServiceGrpc.newBlockingStub(channel);
        var instruments = new ArrayList<MarketInstrument>(values.size());
        for (String value : values) {
            if (stopping.getAsBoolean()) {
                return List.of();
            }
            if (value.length() == 36) {
                instruments.add(new MarketInstrument(value, value, 0, ""));
            } else {
                var request = InstrumentRequest.newBuilder().setIdType(InstrumentIdType.INSTRUMENT_ID_TYPE_TICKER)
                        .setClassCode("TQBR").setId(value).build();
                try {
                    var share = client.withDeadlineAfter(5, TimeUnit.SECONDS).shareBy(request).getInstrument();
                    instruments.add(new MarketInstrument(UUID.fromString(share.getUid()).toString(), share.getTicker(),
                            share.getLot(), share.getCurrency(), share.getShortEnabledFlag()));
                } catch (StatusRuntimeException e) {
                    throw new IllegalArgumentException("Не удалось загрузить инструмент " + value + " (" + e.getStatus().getCode() + ")");
                }
            }
        }
        if (instruments.stream().map(MarketInstrument::uid).distinct().count() != instruments.size()) {
            throw new IllegalArgumentException("Список содержит один инструмент под несколькими именами");
        }
        return instruments;
    }

    public void record(Path output, List<String> input, BooleanSupplier stopping, MarketCaptureListener listener,
                       JournalRetentionService retention) throws Exception {
        record(output, input, stopping, listener, retention, false);
    }

    public void recordStockFutures(Path output, List<String> input, BooleanSupplier stopping,
                                   MarketCaptureListener listener, JournalRetentionService retention) throws Exception {
        record(output, input, stopping, listener, retention, true);
    }

    private void record(Path output, List<String> input, BooleanSupplier stopping, MarketCaptureListener listener,
                        JournalRetentionService retention, boolean stockFutures) throws Exception {
        var symbols = stockFutures ? validateStockFutures(input) : validateInstruments(input);
        String token = LocalSettings.required(TOKEN_KEY);
        var channel = TinkoffGrpcChannelFactory.create(false, token, "trading-system-tbank-recorder").build();
        try {
            var instruments = stockFutures ? StockFutureDirectory.resolve(InstrumentsServiceGrpc.newBlockingStub(channel),
                    symbols, stopping) : resolveInstruments(channel, symbols, stopping);
            if (stopping.getAsBoolean()) {
                return;
            }
            Path root = retention == null ? Files.createDirectories(output) : retention.root();
            var directory = Files.createTempDirectory(root, "session-").toAbsolutePath();
            if (stockFutures) StockFutureManifest.write(directory, instruments);
            var uids = instruments.stream().map(MarketInstrument::uid).toList();
            if (retention != null) {
                retention.initialize(directory, MarketStreamSession.configuration(uids));
                retention.prune(directory);
            }
            listener.prepared(directory, instruments);
            recordSession(channel, directory, uids, stopping, listener, retention);
        } finally {
            channel.shutdownNow();
        }
    }

    static List<String> validateStockFutures(List<String> input) {
        var stocks = validateInstruments(input);
        if (stocks.size() > MAX_INSTRUMENTS / 2 || stocks.stream().anyMatch(symbol -> symbol.length() == 36)) {
            throw new IllegalArgumentException("Укажите до 75 тикеров акций TQBR");
        }
        return stocks;
    }

    private static void recordSession(Channel channel, Path directory, List<String> instruments, BooleanSupplier stopping,
                                      MarketCaptureListener listener, JournalRetentionService retention) throws Exception {
        try (var journal = new Journal(directory, QUEUE_CAPACITY, SEGMENT_BYTES, retention)) {
            var recorder = new MarketStreamSession(MarketDataStreamServiceGrpc.newStub(channel), journal, instruments, listener);
            try {
                recorder.run(stopping);
            } catch (Exception e) {
                try {
                    journal.markStopped("failed: " + e.getMessage());
                } catch (Exception markerFailure) {
                    e.addSuppressed(markerFailure);
                }
                throw e;
            }
            journal.markStopped("shutdown");
        }
    }
}
