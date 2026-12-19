package com.chernyugov.trading.service.screener;

import com.chernyugov.trading.service.marketdata.MarketState;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;

public final class PairScreenerService {
    public static final int WARMUP = 60;
    private static final int WINDOW = 300;

    public record Assessment(String pair, String message, int samples, Double score, double gap,
                             Instant evaluatedAt, boolean fresh, boolean newSample) {}

    private final ArrayDeque<Double> ratios = new ArrayDeque<>();
    private MarketState.Book previousA;
    private MarketState.Book previousB;
    private long connection;
    private volatile Assessment latest = new Assessment("", "Ожидание рыночного потока", 0, null, 0, null, false, false);

    public Assessment latest() { return latest; }

    public Assessment evaluate(MarketState market, long connectionId, boolean connected, Instant now) {
        if (market == null || market.instruments().size() < 2) {
            return latest = new Assessment("", "Укажите два тикера TQBR", 0, null, 0, null, false, false);
        }
        var first = market.instruments().get(0);
        var second = market.instruments().get(1);
        String pair = first.instrument().ticker() + " / " + second.instrument().ticker();
        if (connection != connectionId) {
            connection = connectionId;
            ratios.clear();
            previousA = null;
            previousB = null;
        }
        var a = first.book();
        var b = second.book();
        if (!connected || !eligible(first, a, now) || !eligible(second, b, now)
                || Duration.between(a.receivedAt(), b.receivedAt()).abs().compareTo(Duration.ofSeconds(2)) > 0) {
            return latest = new Assessment(pair, "Ожидание синхронных стаканов пары", ratios.size(), null, 0, null, false, false);
        }
        if (a == previousA && b == previousB) {
            var previous = latest;
            return latest = new Assessment(pair, previous.message, ratios.size(), previous.score, previous.gap,
                    previous.evaluatedAt, true, false);
        }
        previousA = a;
        previousB = b;
        double ratio = Math.log(mid(a) / mid(b));
        Double score = null;
        double gap = 0;
        String message = "Накопление наблюдений для модели пары";
        if (ratios.size() >= WARMUP) {
            double mean = ratios.stream().mapToDouble(Double::doubleValue).average().orElseThrow();
            double variance = ratios.stream().mapToDouble(last -> (last - mean) * (last - mean)).average().orElseThrow();
            gap = Math.abs(ratio - mean);
            score = variance > 1e-12 ? (ratio - mean) / Math.sqrt(variance) : null;
            message = score == null ? "Недостаточный разброс цен для сигнала" : "Относительная цена рассчитана";
        }
        if (ratios.size() == WINDOW) {
            ratios.removeFirst();
        }
        ratios.addLast(ratio);
        return latest = new Assessment(pair, message, ratios.size(), score, gap, now, true, true);
    }

    public static boolean eligible(MarketState.InstrumentState state, MarketState.Book book, Instant now) {
        if (state == null || state.status() != null && !state.status().equals("NORMAL_TRADING")
                || book == null || !book.data().getIsConsistent()
                || Duration.between(book.receivedAt(), now).abs().compareTo(Duration.ofSeconds(3)) > 0) {
            return false;
        }
        if (book.data().hasTime()) {
            var exchange = book.data().getTime();
            var published = Instant.ofEpochSecond(exchange.getSeconds(), exchange.getNanos());
            if (Duration.between(published, now).abs().compareTo(Duration.ofSeconds(3)) > 0) {
                return false;
            }
        }
        Double bid = MarketState.bestBid(book.data());
        Double ask = MarketState.bestAsk(book.data());
        return bid != null && ask != null && ask > bid;
    }

    private static double mid(MarketState.Book book) {
        return (MarketState.bestBid(book.data()) + MarketState.bestAsk(book.data())) / 2;
    }
}
