package com.chernyugov.trading.service.strategy;

import com.chernyugov.trading.entity.OrderSide;
import com.chernyugov.trading.entity.PairTradePlan;
import com.chernyugov.trading.service.marketdata.MarketState;
import com.chernyugov.trading.service.risk.OrderBookRiskService;
import com.chernyugov.trading.service.screener.PairScreenerService;

import java.time.Duration;
import java.time.Instant;

public final class PairTradingStrategy {
    public enum EntryOutcome {
        WAITING_FOR_BOOKS("Ожидаем свежие синхронные стаканы"),
        WARMUP("Накопление наблюдений для сигнала"),
        BELOW_THRESHOLD("Модуль z-score ниже 2"),
        SHORT_UNAVAILABLE("Шорт по выбранной бумаге недоступен"),
        BOOK_LIQUIDITY("Недостаточная глубина стакана или слишком широкий спред"),
        BUDGET_LIMIT("Объём превышает лимит на одну сторону пары"),
        ENTRY_COSTS("Расчётное движение не покрывает издержки"),
        READY("Сигнал прошёл рыночные фильтры");

        private final String description;

        EntryOutcome(String description) {
            this.description = description;
        }

        public String description() {
            return description;
        }
    }

    public record EntryDecision(EntryOutcome outcome, PairTradePlan plan, Double expectedGross, Double costs) {
        private static EntryDecision skipped(EntryOutcome outcome) {
            return new EntryDecision(outcome, null, null, null);
        }
    }

    private final double legBudget;
    private final double fee;

    public PairTradingStrategy(double legBudget) {
        this(legBudget, 5);
    }

    public PairTradingStrategy(double legBudget, double feeBps) {
        if (!Double.isFinite(legBudget) || legBudget <= 0) {
            throw new IllegalArgumentException("Введите положительный бюджет позиции");
        }
        if (!Double.isFinite(feeBps) || feeBps < 0 || feeBps > 1000) {
            throw new IllegalArgumentException("Комиссия должна быть задана в базисных пунктах");
        }
        this.legBudget = legBudget;
        fee = feeBps / 10_000;
    }

    public PairTradePlan entry(MarketState market, PairScreenerService.Assessment evaluation, Instant now) {
        return evaluateEntry(market, evaluation, now).plan();
    }

    public EntryDecision evaluateEntry(MarketState market, PairScreenerService.Assessment evaluation, Instant now) {
        if (evaluation == null || !evaluation.fresh() || !recent(evaluation, now)) {
            return EntryDecision.skipped(EntryOutcome.WAITING_FOR_BOOKS);
        }
        if (evaluation.score() == null) {
            return EntryDecision.skipped(EntryOutcome.WARMUP);
        }
        if (Math.abs(evaluation.score()) < 2) {
            return EntryDecision.skipped(EntryOutcome.BELOW_THRESHOLD);
        }
        return entry(market, evaluation.score() < 0, evaluation.gap(), now, false);
    }

    public PairTradePlan sandboxCheckEntry(MarketState market, boolean longFirst, Instant now) {
        return entry(market, longFirst, 0, now, true).plan();
    }

    private EntryDecision entry(MarketState market, boolean longFirst, double gap, Instant now, boolean sandboxCheck) {
        if (market == null || market.instruments().size() < 2) {
            return EntryDecision.skipped(EntryOutcome.WAITING_FOR_BOOKS);
        }
        var a = market.instruments().getFirst();
        var b = market.instruments().get(1);
        var buyer = longFirst ? a : b;
        var seller = longFirst ? b : a;
        var longBook = buyer.book();
        var shortBook = seller.book();
        var longInstrument = buyer.instrument();
        var shortInstrument = seller.instrument();
        if (!valid(buyer, longBook, now) || !valid(seller, shortBook, now)
                || Duration.between(longBook.receivedAt(), shortBook.receivedAt()).abs().compareTo(Duration.ofSeconds(2)) > 0) {
            return EntryDecision.skipped(EntryOutcome.WAITING_FOR_BOOKS);
        }
        if (!shortInstrument.shortable()) {
            return EntryDecision.skipped(EntryOutcome.SHORT_UNAVAILABLE);
        }
        long longLots = sandboxCheck ? 1 : (long) (legBudget / (MarketState.bestAsk(longBook.data()) * longInstrument.lot()));
        long shortLots = sandboxCheck ? 1 : (long) (legBudget / (MarketState.bestAsk(shortBook.data()) * shortInstrument.lot()));
        if (longLots == 0 || shortLots == 0) {
            return EntryDecision.skipped(EntryOutcome.BUDGET_LIMIT);
        }
        var buy = OrderBookRiskService.price(market, longInstrument.uid(), OrderSide.BUY, longLots, now);
        var sell = OrderBookRiskService.price(market, shortInstrument.uid(), OrderSide.SELL, shortLots, now);
        var exitLong = OrderBookRiskService.price(market, longInstrument.uid(), OrderSide.SELL, longLots, now);
        var exitShort = OrderBookRiskService.price(market, shortInstrument.uid(), OrderSide.BUY, shortLots, now);
        if (buy == null || sell == null || exitLong == null || exitShort == null) {
            return EntryDecision.skipped(EntryOutcome.BOOK_LIQUIDITY);
        }
        double longUnits = (double) longLots * longInstrument.lot();
        double shortUnits = (double) shortLots * shortInstrument.lot();
        double longCost = buy.limit().doubleValue() * longUnits;
        double shortCost = Math.max(exitShort.limit().doubleValue(), sell.limit().doubleValue()) * shortUnits;
        if (longCost > legBudget || shortCost > legBudget) {
            return EntryDecision.skipped(EntryOutcome.BUDGET_LIMIT);
        }
        if (sandboxCheck) {
            return new EntryDecision(EntryOutcome.READY, new PairTradePlan(buy, sell, longFirst), null, null);
        }
        double cashRoundTrip = longCost - exitLong.limit().doubleValue() * longUnits
                + (exitShort.limit().doubleValue() - sell.limit().doubleValue()) * shortUnits;
        double fees = fee * (longCost + exitLong.limit().doubleValue() * longUnits
                + (exitShort.limit().doubleValue() + sell.limit().doubleValue()) * shortUnits);
        double expectedGross = gap * Math.min(longCost, shortCost);
        double costs = cashRoundTrip + fees;
        return expectedGross > costs
                ? new EntryDecision(EntryOutcome.READY, new PairTradePlan(buy, sell, longFirst), expectedGross, costs)
                : new EntryDecision(EntryOutcome.ENTRY_COSTS, null, expectedGross, costs);
    }

    public static boolean recent(PairScreenerService.Assessment evaluation, Instant now) {
        return evaluation.evaluatedAt() != null
                && Duration.between(evaluation.evaluatedAt(), now).abs().compareTo(Duration.ofSeconds(3)) <= 0;
    }

    private static boolean valid(MarketState.InstrumentState state, MarketState.Book book, Instant now) {
        return state.instrument().lot() > 0 && "rub".equalsIgnoreCase(state.instrument().currency())
                && PairScreenerService.eligible(state, book, now);
    }
}
