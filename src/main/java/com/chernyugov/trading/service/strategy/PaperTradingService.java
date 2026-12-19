package com.chernyugov.trading.service.strategy;

import com.chernyugov.trading.dto.PaperTradingDto;
import com.chernyugov.trading.dto.PaperTradingDto.PaperActionDto;
import com.chernyugov.trading.dto.PaperTradingDto.PaperPositionDto;
import com.chernyugov.trading.dto.PaperTradingDto.ScorePointDto;
import com.chernyugov.trading.service.marketdata.BookLiquidity;
import com.chernyugov.trading.service.marketdata.MarketState;
import com.chernyugov.trading.service.screener.PairScreenerService;
import ru.tinkoff.piapi.contract.v1.OrderBook;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.List;

public final class PaperTradingService {
    private static final double NOTIONAL = 10_000;
    private static final double FEE = 0.0005;

    private record Leg(String ticker, int lotSize, long lots, double entry) {
        double notional() {
            return lotSize * lots * entry;
        }
    }
    private record OpenPair(Leg longLeg, Leg shortLeg, boolean longFirst, Instant openedAt) {}

    private final ArrayDeque<ScorePointDto> history = new ArrayDeque<>();
    private final ArrayDeque<PaperActionDto> actions = new ArrayDeque<>();
    private boolean enabled;
    private String pair = "";
    private String message = "Ожидание рыночного потока";
    private int samples;
    private Double score;
    private OpenPair open;
    private double realized;

    public synchronized void enable(boolean value) {
        enabled = value;
    }

    public synchronized void stop(Instant now) {
        enabled = false;
        if (open != null) {
            add(now, "Сброс симуляции", "Открытая виртуальная пара снята без расчёта P&L", null);
            open = null;
        }
        message = "Запись остановлена";
    }

    public synchronized void tick(MarketState market, PairScreenerService.Assessment assessment, Instant now) {
        pair = assessment.pair();
        message = assessment.message();
        samples = assessment.samples();
        score = assessment.score();
        if (!assessment.fresh()) {
            return;
        }
        var first = market.instruments().get(0);
        var second = market.instruments().get(1);
        var a = first.book();
        var b = second.book();
        if (!PairScreenerService.eligible(first, a, now) || !PairScreenerService.eligible(second, b, now)) {
            return;
        }
        if (score != null && assessment.newSample()) {
            history.addLast(new ScorePointDto(now.toString(), score));
            if (history.size() > 180) {
                history.removeFirst();
            }
        }
        if (open != null) {
            closeIfNeeded(a.data(), b.data(), now);
        } else if (enabled && assessment.newSample() && score != null && Math.abs(score) >= 2) {
            enter(first, second, a.data(), b.data(), assessment.gap(), now);
        }
    }

    private void enter(MarketState.InstrumentState first, MarketState.InstrumentState second, OrderBook a, OrderBook b,
                       double gap, Instant now) {
        boolean longFirst = score < 0;
        var longInstrument = (longFirst ? first : second).instrument();
        var shortInstrument = (longFirst ? second : first).instrument();
        var longBook = longFirst ? a : b;
        var shortBook = longFirst ? b : a;
        int longLot = longInstrument.lot();
        int shortLot = shortInstrument.lot();
        if (longLot <= 0 || shortLot <= 0 || !"rub".equalsIgnoreCase(longInstrument.currency())
                || !"rub".equalsIgnoreCase(shortInstrument.currency())) {
            message = "Симуляции нужны два рублёвых тикера TQBR с известной лотностью";
            return;
        }
        long longLots = (long) (NOTIONAL / (MarketState.bestAsk(longBook) * longLot));
        long shortLots = (long) (NOTIONAL / (MarketState.bestBid(shortBook) * shortLot));
        double askLong = vwap(longBook, true, longLots);
        double bidLong = vwap(longBook, false, longLots);
        double bidShort = vwap(shortBook, false, shortLots);
        double askShort = vwap(shortBook, true, shortLots);
        double longUnits = (double) longLot * longLots;
        double shortUnits = (double) shortLot * shortLots;
        double costs = longUnits * (askLong - bidLong + FEE * (askLong + bidLong))
                + shortUnits * (askShort - bidShort + FEE * (askShort + bidShort));
        double edge = gap * Math.min(askLong * longUnits, bidShort * shortUnits);
        if (!(edge > costs) || costs < 0) {
            message = "Стакан или оценка издержек не позволяют открыть виртуальную пару";
            return;
        }
        open = new OpenPair(new Leg(longInstrument.ticker(), longLot, longLots, askLong),
                new Leg(shortInstrument.ticker(), shortLot, shortLots, bidShort), longFirst, now);
        add(now, "Открыта виртуальная пара", longInstrument.ticker() + " ↑ / " + shortInstrument.ticker() + " ↓", null);
    }

    private void closeIfNeeded(OrderBook a, OrderBook b, Instant now) {
        var longBook = open.longFirst ? a : b;
        var shortBook = open.longFirst ? b : a;
        var longLeg = open.longLeg;
        var shortLeg = open.shortLeg;
        double bid = vwap(longBook, false, longLeg.lots);
        double ask = vwap(shortBook, true, shortLeg.lots);
        if (!Double.isFinite(bid) || !Double.isFinite(ask)) {
            return;
        }
        double pnl = (bid - longLeg.entry - FEE * (bid + longLeg.entry)) * longLeg.lotSize * longLeg.lots
                + (shortLeg.entry - ask - FEE * (ask + shortLeg.entry)) * shortLeg.lotSize * shortLeg.lots;
        boolean converged = score != null && (open.longFirst ? score >= -0.5 : score <= 0.5);
        boolean timedOut = Duration.between(open.openedAt, now).compareTo(Duration.ofMinutes(5)) >= 0;
        boolean lossLimit = pnl <= -(longLeg.notional() + shortLeg.notional()) * 0.005;
        if (converged || timedOut || lossLimit) {
            realized += pnl;
            add(now, "Закрыта виртуальная пара", lossLimit ? "Лимит потерь" : timedOut ? "Лимит времени" : "Схождение", pnl);
            open = null;
        }
    }

    private void add(Instant now, String event, String details, Double pnl) {
        actions.addFirst(new PaperActionDto(now.toString(), event, details, pnl));
        if (actions.size() > 30) {
            actions.removeLast();
        }
    }

    public synchronized PaperTradingDto view() {
        var position = open == null ? null : new PaperPositionDto(open.longLeg.ticker, open.shortLeg.ticker, open.longLeg.lots,
                open.shortLeg.lots, open.openedAt.toString());
        return new PaperTradingDto(enabled, pair, message, samples, PairScreenerService.WARMUP, score, position, realized,
                List.copyOf(history), List.copyOf(actions));
    }

    private static double vwap(OrderBook book, boolean buy, long lots) {
        var estimate = BookLiquidity.estimate(book, buy, lots);
        return estimate == null ? Double.NaN : estimate.average().doubleValue();
    }
}
