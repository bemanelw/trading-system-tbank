package com.chernyugov.trading.service.marketdata;

import com.chernyugov.trading.config.LocalSettings;
import com.chernyugov.trading.entity.FutureContract;
import com.chernyugov.trading.entity.MarketInstrument;
import com.chernyugov.trading.service.tbank.TinkoffGrpcChannelFactory;
import com.fasterxml.jackson.databind.ObjectMapper;
import ru.tinkoff.piapi.contract.v1.InstrumentIdType;
import ru.tinkoff.piapi.contract.v1.InstrumentRequest;
import ru.tinkoff.piapi.contract.v1.InstrumentsServiceGrpc;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.MathContext;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/** Preserve exact contract multipliers at capture time, including after expiry. */
public final class StockFutureManifest {
    private static final String FILE = "contracts.json";
    private static final ObjectMapper JSON = new ObjectMapper();
    private StockFutureManifest() {}

    private record Pair(String stockUid, String stock, int lot, String futureUid, String future,
                        int shares, BigDecimal rublesPerPoint, BigDecimal margin, String lastTrade) {
        void append(List<MarketInstrument> result) throws IOException {
            if (lot <= 0 || shares <= 0 || shares % lot != 0 || rublesPerPoint.signum() <= 0) {
                throw new IOException("Некорректный множитель " + future);
            }
            result.add(new MarketInstrument(stockUid, stock, lot, "rub"));
            result.add(new MarketInstrument(futureUid, future, 1, "rub", true,
                    new FutureContract(stockUid, shares, rublesPerPoint, margin, Instant.parse(lastTrade))));
        }
    }

    static void write(Path directory, List<MarketInstrument> instruments) throws IOException {
        var pairs = new ArrayList<Pair>();
        for (int i = 0; i < instruments.size(); i += 2) {
            var a = instruments.get(i);
            var b = instruments.get(i + 1);
            var contract = b.future();
            if (!contract.shareUid().equals(a.uid())) throw new IOException("Несовпадение базовой акции");
            pairs.add(new Pair(a.uid(), a.ticker(), a.lot(), b.uid(), b.ticker(), contract.sharesPerContract(),
                    contract.rublesPerPoint(), contract.shortMargin(), contract.lastTrade().toString()));
        }
        Files.writeString(directory.resolve(FILE), JSON.writerWithDefaultPrettyPrinter().writeValueAsString(pairs));
    }

    public static List<MarketInstrument> read(Path directory) throws IOException {
        var file = directory.resolve(FILE);
        String[] parts = Files.readString(directory.resolve("configuration.txt")).strip().split(" instrument_uid=", 2);
        if (parts.length != 2) throw new IOException("Нет списка инструментов");
        var ids = List.of(parts[1].split(","));
        if (ids.size() % 2 != 0 || ids.size() > 150) throw new IOException("Ожидались пары акция/фьючерс");
        var pairs = Files.isRegularFile(file) ? List.of(JSON.readValue(file.toFile(), Pair[].class)) : lookup(ids);
        var result = new ArrayList<MarketInstrument>();
        for (var pair : pairs) pair.append(result);
        if (!ids.equals(result.stream().map(MarketInstrument::uid).toList())) {
            throw new IOException("UID контрактов не соответствуют записи");
        }
        return result;
    }

    // Old journals contain only UIDs. Never substitute today's nearest expiry.
    private static List<Pair> lookup(List<String> ids) throws IOException {
        var channel = TinkoffGrpcChannelFactory.create(false, LocalSettings.required("TINVEST_READ_ONLY_TOKEN"),
                "trading-system-tbank-history").build();
        try {
            var client = InstrumentsServiceGrpc.newBlockingStub(channel);
            var pairs = new ArrayList<Pair>();
            var request = InstrumentRequest.newBuilder().setIdType(InstrumentIdType.INSTRUMENT_ID_TYPE_UID);
            for (int i = 0; i < ids.size(); i += 2) {
                var a = client.withDeadlineAfter(8, TimeUnit.SECONDS).shareBy(request.setId(ids.get(i)).build()).getInstrument();
                var b = client.withDeadlineAfter(8, TimeUnit.SECONDS).futureBy(request.setId(ids.get(i+1)).build()).getInstrument();
                var step = BookLiquidity.decimal(b.getMinPriceIncrement());
                var rub = BookLiquidity.decimal(b.getMinPriceIncrementAmount());
                if (a.getPositionUid().isBlank() || !a.getPositionUid().equals(b.getBasicAssetPositionUid())
                        || b.getLot() != 1 || !b.hasLastTradeDate() || step.signum() <= 0 || rub.signum() <= 0
                        || !"rub".equalsIgnoreCase(a.getCurrency()) || !"rub".equalsIgnoreCase(b.getCurrency())) {
                    throw new IOException("Не удалось восстановить параметры " + b.getTicker());
                }
                var expiry = b.getLastTradeDate();
                // Historical margin is unknown and is not used to compute the signal or P&L.
                pairs.add(new Pair(a.getUid(), a.getTicker(), a.getLot(), b.getUid(), b.getTicker(),
                        BookLiquidity.decimal(b.getBasicAssetSize()).intValueExact(), rub.divide(step, MathContext.DECIMAL64),
                        BigDecimal.ZERO, Instant.ofEpochSecond(expiry.getSeconds(), expiry.getNanos()).toString()));
            }
            return pairs;
        } finally {
            channel.shutdownNow();
        }
    }
}
