package com.chernyugov.trading.service.screener;

import com.chernyugov.trading.dto.StockFutureSignalDto;
import com.chernyugov.trading.dto.StockFutureSignalDto.Estimate;
import com.chernyugov.trading.entity.FutureContract;
import com.chernyugov.trading.entity.OrderEntity;
import com.chernyugov.trading.entity.OrderLeg;
import com.chernyugov.trading.entity.OrderSide;
import com.chernyugov.trading.entity.PairTradePlan;
import com.chernyugov.trading.service.marketdata.BookLiquidity;
import com.chernyugov.trading.service.marketdata.MarketState;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public final class StockFutureScreenerService {
    private static final int WARMUP = 60;
    private static final int WINDOW = 300;
    private static final double MAX_SPREAD = 0.005;
    private static final double MIN_NET_BPS = 2;
    private static final long MIN_CONTRACT_SECONDS = 86_400;
    private final Map<String, BasisHistory> histories = new HashMap<>();
    private final double fee;
    private final double budget;
    private long connection;

    public record Assessment(StockFutureSignalDto row, PairTradePlan plan) {}
    private record Quotes(BookLiquidity.FillQuote stockBuy, BookLiquidity.FillQuote stockSell,
                          BookLiquidity.FillQuote futureBuy, BookLiquidity.FillQuote futureSell,
                          MarketState.Book stockBook, MarketState.Book futureBook) {}
    private static final class BasisHistory {
        final ArrayDeque<Double> samples = new ArrayDeque<>();
        MarketState.Book stock;
        MarketState.Book future;
        Double target;
        Instant sampled;
        Estimate last;
        long checks;
        long passed;
        long blockedByLimit;
    }

    public StockFutureScreenerService(double feeBps, double budget) {
        this.fee = feeBps / 10_000;
        this.budget = budget;
    }

    public List<Assessment> evaluate(MarketState market, long connectionId, boolean connected, Instant now) {
        if (connection != connectionId) {
            histories.clear();
            connection = connectionId;
        }
        var assessments = new ArrayList<Assessment>();
        for (var future : market.instruments()) {
            var contract = future.instrument().future();
            if (contract != null) {
                var stock = market.instrument(contract.shareUid());
                if (stock != null) assessments.add(evaluate(stock, future, contract, connected, now));
            }
        }
        assessments.sort(Comparator.comparing((Assessment value) -> value.row().signal()).reversed()
                .thenComparing(value -> value.row().expectedNetRub(), Comparator.nullsLast(Comparator.reverseOrder()))
                .thenComparing(value -> value.row().stock()));
        return List.copyOf(assessments);
    }

    private Assessment evaluate(MarketState.InstrumentState stock, MarketState.InstrumentState future,
                                FutureContract contract, boolean connected, Instant now) {
        var history = histories.computeIfAbsent(future.instrument().uid(), ignored -> new BasisHistory());
        if (history.sampled != null && Duration.between(history.sampled, now).compareTo(Duration.ofMinutes(5)) > 0) {
            history.samples.clear();
            history.sampled = null;
            history.target = null;
            history.stock = null;
            history.future = null;
            history.last = null;
        }
        var a = stock.book();
        var b = future.book();
        String reason = !connected ? "Нет подключения" : invalidBook(stock, a, now);
        if (reason == null) reason = invalidBook(future, b, now);
        if (reason == null && !synchronous(a, b)) reason = "Разница во времени стаканов более 2 с";
        var quotes = reason == null ? estimate(stock, contract, a, b) : null;
        if (quotes == null) {
            return row(stock, future, contract, history, false, null, null, null, null,
                    reason == null ? "Мало лотов или спред выше 0,5%" : reason);
        }
        double stockBuy = quotes.stockBuy().average().doubleValue() * contract.sharesPerContract();
        double stockSell = quotes.stockSell().average().doubleValue() * contract.sharesPerContract();
        double factor = contract.rublesPerPoint().doubleValue();
        double futureSell = quotes.futureSell().average().doubleValue() * factor;
        double futureBuy = quotes.futureBuy().average().doubleValue() * factor;
        double openBasis = futureSell - stockBuy;
        double closeBasis = futureBuy - stockSell;
        double basisPct = 100 * openBasis / stockBuy;
        double capital = stockBuy + contract.shortMargin().doubleValue();
        boolean updated = history.stock != a || history.future != b;
        if (updated) {
            history.target = history.samples.size() < WARMUP ? null
                    : history.samples.stream().mapToDouble(Double::doubleValue).average().orElseThrow();
            if (history.samples.size() == WINDOW) history.samples.removeFirst();
            history.samples.addLast(closeBasis);
            history.stock = quotes.stockBook();
            history.future = quotes.futureBook();
            history.sampled = now;
        }
        double worstStock = quotes.stockBuy().limit().doubleValue() * contract.sharesPerContract();
        double worstFuture = quotes.futureSell().limit().doubleValue() * factor;
        double required = Math.max(worstStock, Math.max(worstFuture, futureBuy));
        double fees = fee * (worstStock + worstFuture + stockSell + futureBuy);
        double minimum = stockBuy * MIN_NET_BPS / 10_000;
        Double limitingNet = history.target == null ? null : worstFuture - worstStock - history.target - fees;
        history.last = new Estimate(history.sampled.toString(), worstStock, worstFuture, worstFuture - worstStock,
                history.target, fees, limitingNet, minimum, required, capital,
                quotes.stockSell().limit().doubleValue() * contract.sharesPerContract(),
                quotes.futureBuy().limit().doubleValue() * factor);
        if (history.target == null) {
            return row(stock, future, contract, history, true, basisPct, capital, null, null,
                    required > budget ? "Выше лимита" : "Сбор данных");
        }
        double net = openBasis - history.target - fee * (stockBuy + futureSell + stockSell + futureBuy);
        String status;
        PairTradePlan plan = null;
        if (!contract.lastTrade().isAfter(now.plusSeconds(MIN_CONTRACT_SECONDS))) {
            status = "Близко последний день торгов";
        } else if (required > budget) {
            status = "Превышен лимит";
        } else if (limitingNet < minimum) {
            status = "Ниже порога";
        } else {
            status = "Вход";
            plan = new PairTradePlan(
                    new OrderLeg(stock.instrument().uid(), stock.instrument().ticker(), OrderSide.BUY,
                            contract.sharesPerContract() / stock.instrument().lot(), quotes.stockBuy().limit(), stock.instrument().lot()),
                    new OrderLeg(future.instrument().uid(), future.instrument().ticker(), OrderSide.SELL, 1,
                            quotes.futureSell().limit(), 1, true), true);
        }
        if (updated) {
            history.checks++;
            if (plan != null) history.passed++;
            if (required > budget) history.blockedByLimit++;
        }
        return row(stock, future, contract, history, true, basisPct, capital, net, plan, status);
    }

    public static boolean canEnter(MarketState market, PairTradePlan plan, Instant now) {
        var stock = market.instrument(plan.longLeg().uid());
        var future = market.instrument(plan.shortLeg().uid());
        if (stock == null || future == null || future.instrument().future() == null) return false;
        var contract = future.instrument().future();
        if (!contract.lastTrade().isAfter(now.plusSeconds(MIN_CONTRACT_SECONDS))) return false;
        var quotes = quotes(stock, future, contract, now);
        return quotes != null && quotes.stockBuy().limit().compareTo(plan.longLeg().limit()) <= 0
                && quotes.futureSell().limit().compareTo(plan.shortLeg().limit()) >= 0;
    }

    public static Double liquidationNet(MarketState market, PairTradePlan plan, List<OrderEntity> filled,
                                        Instant now, double feeBps) {
        if (market == null || filled.size() != 2 || filled.stream().anyMatch(order -> order.averagePrice() == null
                || order.commission() == null || order.filled() != order.leg().lots())) return null;
        var stock = market.instrument(plan.longLeg().uid());
        var future = market.instrument(plan.shortLeg().uid());
        if (stock == null || future == null || future.instrument().future() == null) return null;
        var contract = future.instrument().future();
        var quotes = quotes(stock, future, contract, now);
        if (quotes == null) return null;
        double closedStock = quotes.stockSell().limit().doubleValue() * contract.sharesPerContract();
        double closedFuture = quotes.futureBuy().limit().doubleValue() * contract.rublesPerPoint().doubleValue();
        double net = closedStock - closedFuture - feeBps / 10_000 * (closedStock + closedFuture);
        for (var order : filled) {
            double executed = order.averagePrice().doubleValue() * order.filled() * order.leg().lotSize();
            net += (order.leg().side() == OrderSide.BUY ? -executed : executed) - order.commission().doubleValue();
        }
        return net;
    }

    public static boolean profitable(double net, List<OrderEntity> filled) {
        return filled.stream().filter(order -> order.leg().side() == OrderSide.BUY).findFirst().map(order ->
                net >= order.averagePrice().doubleValue() * order.filled() * order.leg().lotSize()
                        * MIN_NET_BPS / 10_000).orElse(false);
    }

    private static Quotes quotes(MarketState.InstrumentState stock, MarketState.InstrumentState future,
                                 FutureContract contract, Instant now) {
        var a = stock.book();
        var b = future.book();
        if (!PairScreenerService.eligible(stock, a, now) || !PairScreenerService.eligible(future, b, now)
                || !synchronous(a, b)) return null;
        return estimate(stock, contract, a, b);
    }

    private static String invalidBook(MarketState.InstrumentState state, MarketState.Book book, Instant now) {
        if (PairScreenerService.eligible(state, book, now)) return null;
        String ticker = state.instrument().ticker();
        if (state.status() != null && !"NORMAL_TRADING".equals(state.status())) return ticker + " вне торгов";
        if (book == null) return "Ждём стакан " + ticker;
        if (!book.data().getIsConsistent()) return "Неполный стакан " + ticker;
        if (Duration.between(book.receivedAt(), now).abs().compareTo(Duration.ofSeconds(3)) > 0)
            return "Устарел стакан " + ticker;
        return "Ждём корректные цены " + ticker;
    }

    private static boolean synchronous(MarketState.Book a, MarketState.Book b) {
        return Duration.between(a.receivedAt(), b.receivedAt()).abs().compareTo(Duration.ofSeconds(2)) <= 0;
    }

    private static Quotes estimate(MarketState.InstrumentState stock, FutureContract contract,
                                   MarketState.Book a, MarketState.Book b) {
        int stockLots = contract.sharesPerContract() / stock.instrument().lot();
        var stockBuy = BookLiquidity.estimate(a.data(), true, stockLots);
        var stockSell = BookLiquidity.estimate(a.data(), false, stockLots);
        var futureBuy = BookLiquidity.estimate(b.data(), true, 1);
        var futureSell = BookLiquidity.estimate(b.data(), false, 1);
        if (stockBuy == null || stockSell == null || futureBuy == null || futureSell == null) return null;
        if (wide(stockSell, stockBuy) || wide(futureSell, futureBuy)) return null;
        return new Quotes(stockBuy, stockSell, futureBuy, futureSell, a, b);
    }

    private static boolean wide(BookLiquidity.FillQuote sell, BookLiquidity.FillQuote buy) {
        double bid = sell.limit().doubleValue();
        double ask = buy.limit().doubleValue();
        return (ask - bid) / ((ask + bid) / 2) > MAX_SPREAD;
    }

    static String grade(double net, double minimum) {
        if (net >= minimum * 8) return "Топовый";
        if (net >= minimum * 4) return "Отличный";
        if (net >= minimum * 2) return "Хороший";
        return net >= minimum ? "Базовый" : null;
    }

    private Assessment row(MarketState.InstrumentState stock, MarketState.InstrumentState future,
                           FutureContract contract, BasisHistory history, boolean fresh, Double basis,
                           Double capital, Double net, PairTradePlan plan, String status) {
        String grade = plan == null ? null : grade(history.last.limitNetRub(), history.last.minimumRub());
        return new Assessment(new StockFutureSignalDto(stock.instrument().ticker(), future.instrument().ticker(),
                contract.lastTrade().toString(), contract.sharesPerContract(), basis, capital, net, plan != null,
                status, grade, fresh, history.samples.size(), WARMUP, history.checks, history.passed,
                history.blockedByLimit, budget, history.last), plan);
    }
}
