package com.chernyugov.trading.service.journal;

import com.chernyugov.trading.service.journal.LeadLagReport.Quote;
import com.chernyugov.trading.service.marketdata.BookLiquidity;
import com.chernyugov.trading.service.marketdata.MarketState;
import ru.tinkoff.piapi.contract.v1.Trade;
import ru.tinkoff.piapi.contract.v1.TradeDirection;

import java.io.PrintStream;
import java.util.Locale;

final class PassivePairReplay {
    private static final long REST_NANOS = 3_000_000_000L;

    private final Comparison result;
    private final long placed;
    private final double fee;
    private final double notional;
    private final double firstCross;
    private final double secondCross;
    private final Attempt samePrice;
    private final Attempt tradeThrough;

    static PassivePairReplay open(Comparison result, double budget, double feeBps, long placed,
                                  int side, Quote first, Quote second) {
        long firstLots = (long) (budget / (side > 0 ? first.ask() : first.bid()));
        long secondLots = (long) (budget / (side > 0 ? second.bid() : second.ask()));
        double firstCross = cross(first, side, firstLots);
        double secondCross = cross(second, -side, secondLots);
        if (!Double.isFinite(firstCross) || !Double.isFinite(secondCross)
                || firstCross * firstLots > budget || secondCross * secondLots > budget
                || first.bidSize() <= 0 || first.askSize() <= 0 || second.bidSize() <= 0 || second.askSize() <= 0) {
            result.unavailableEntry++;
            return null;
        }
        return new PassivePairReplay(result, feeBps / 10_000, placed, side,
                first, second, firstLots, secondLots, firstCross, secondCross);
    }

    private PassivePairReplay(Comparison result, double fee, long placed, int side, Quote first, Quote second,
                              long firstLots, long secondLots, double firstCross, double secondCross) {
        this.result = result;
        this.placed = placed;
        this.fee = fee;
        this.firstCross = firstCross;
        this.secondCross = secondCross;
        notional = firstCross * firstLots + secondCross * secondLots;
        samePrice = new Attempt(first, second, side, firstLots, secondLots);
        tradeThrough = new Attempt(first, second, side, firstLots, secondLots);
    }

    long cutoff() {
        return placed + REST_NANOS;
    }

    boolean expired() {
        return samePrice.expired;
    }

    void onTrade(int index, Trade trade, long exchange, long received) {
        if (exchange <= placed || exchange > cutoff() || received > cutoff()) return;
        double price = MarketState.price(trade.getPrice());
        samePrice.onTrade(index, trade, price, false);
        tradeThrough.onTrade(index, trade, price, true);
    }

    void expire(Quote first, Quote second) {
        samePrice.expire(first, second, fee);
        tradeThrough.expire(first, second, fee);
    }

    void finish(Quote first, Quote second) {
        result.entries++;
        double crossNet = samePrice.first.net(firstCross, first, samePrice.first.lots, fee)
                + samePrice.second.net(secondCross, second, samePrice.second.lots, fee);
        if (Double.isFinite(crossNet)) {
            result.crossClosed++;
            result.crossRub += crossNet;
        }
        result.samePrice.add(samePrice, first, second, fee, notional, crossNet);
        result.tradeThrough.add(tradeThrough, first, second, fee, notional, crossNet);
    }

    private static double cross(Quote quote, int side, long lots) {
        if (quote == null) return Double.NaN;
        var fill = BookLiquidity.estimate(quote.book(), side > 0, lots);
        return fill == null ? Double.NaN : fill.average().doubleValue();
    }

    private static final class Attempt {
        final Leg first;
        final Leg second;
        boolean expired;
        double abortedNet = Double.NaN;

        Attempt(Quote first, Quote second, int side, long firstLots, long secondLots) {
            this.first = new Leg(first, side, firstLots);
            this.second = new Leg(second, -side, secondLots);
        }

        void onTrade(int index, Trade trade, double price, boolean allowThrough) {
            if (!expired) (index == 0 ? first : second).fill(trade.getDirection(), price, trade.getQuantity(), allowThrough);
        }

        void expire(Quote firstExit, Quote secondExit, double fee) {
            if (expired) return;
            expired = true;
            if (!full()) {
                abortedNet = first.net(first.price, firstExit, first.filled, fee)
                        + second.net(second.price, secondExit, second.filled, fee);
            }
        }

        boolean full() {
            return first.filled == first.lots && second.filled == second.lots;
        }

        double net(Quote firstExit, Quote secondExit, double fee) {
            if (!full()) return abortedNet;
            return first.net(first.price, firstExit, first.filled, fee)
                    + second.net(second.price, secondExit, second.filled, fee);
        }
    }

    static final class Leg {
        final int side;
        final long lots;
        final double price;
        long ahead;
        long filled;

        Leg(Quote quote, int side, long lots) {
            this.side = side;
            this.lots = lots;
            price = side > 0 ? quote.bid() : quote.ask();
            ahead = side > 0 ? quote.bidSize() : quote.askSize();
        }

        void fill(TradeDirection direction, double tradePrice, long quantity, boolean allowThrough) {
            var opposing = side > 0 ? TradeDirection.TRADE_DIRECTION_SELL : TradeDirection.TRADE_DIRECTION_BUY;
            if (direction != opposing || quantity <= 0 || tradePrice <= 0) return;
            if (allowThrough && side * (tradePrice - price) < 0) {
                ahead = 0;
                filled = lots;
            } else if (tradePrice == price) {
                long consumed = Math.min(quantity, ahead);
                ahead -= consumed;
                filled += Math.min(lots - filled, quantity - consumed);
            }
        }

        double net(double entry, Quote exit, long volume, double fee) {
            if (volume == 0) return 0;
            double exitPrice = cross(exit, -side, volume);
            return volume * (side * (exitPrice - entry) - fee * (entry + exitPrice));
        }
    }

    static final class Comparison {
        int entries, unavailableEntry, crossClosed;
        double crossRub;
        private final Totals samePrice = new Totals();
        private final Totals tradeThrough = new Totals();

        void print(PrintStream out) {
            out.printf(Locale.ROOT, "  Size/depth comparison: %d entries | %d unavailable at entry | "
                    + "immediate closed %d, net %+.4f RUB%n", entries, unavailableEntry, crossClosed, crossRub);
            samePrice.print(out, "at-limit");
            tradeThrough.print(out, "through-limit");
        }
    }

    private static final class Totals {
        int noFill, paired, oneLeg, bothPartial, partial, unresolved, exposureUnresolved, cancelledUnknown, matched;
        double maxOneLegRub, netRub, matchedCross, matchedPassive, matchedNotional;

        void add(Attempt attempt, Quote first, Quote second, double fee, double notional, double crossNet) {
            long firstFilled = attempt.first.filled;
            long secondFilled = attempt.second.filled;
            if (attempt.full()) {
                paired++;
            } else if (firstFilled == 0 && secondFilled == 0) {
                if (attempt.expired) noFill++;
                else cancelledUnknown++;
            } else if (firstFilled == 0 || secondFilled == 0) {
                oneLeg++;
                maxOneLegRub = Math.max(maxOneLegRub, firstFilled * attempt.first.price + secondFilled * attempt.second.price);
            } else {
                bothPartial++;
            }
            if (firstFilled > 0 && firstFilled < attempt.first.lots || secondFilled > 0 && secondFilled < attempt.second.lots) {
                partial++;
            }
            double net = attempt.net(first, second, fee);
            if (!Double.isFinite(net)) {
                unresolved++;
                if (firstFilled > 0 || secondFilled > 0) exposureUnresolved++;
                return;
            }
            netRub += net;
            if (Double.isFinite(crossNet)) {
                matched++;
                matchedCross += crossNet;
                matchedPassive += net;
                matchedNotional += notional;
            }
        }

        void print(PrintStream out, String model) {
            out.printf(Locale.ROOT, "  %-13s no-fill %d | both full %d | one leg %d (max %.2f RUB) | "
                            + "both nonzero, incomplete %d | any partial %d | unresolved %d (with fills %d, truncated without fills %d) "
                            + "| known net %+.4f RUB%n",
                    model, noFill, paired, oneLeg, maxOneLegRub, bothPartial, partial, unresolved, exposureUnresolved,
                    cancelledUnknown, netRub);
            if (matched > 0) {
                out.printf(Locale.ROOT, "    Matched %d | immediate %+.4f RUB (%+.2f bps) | passive %+.4f RUB (%+.2f bps)%n",
                        matched, matchedCross, 10_000 * matchedCross / matchedNotional,
                        matchedPassive, 10_000 * matchedPassive / matchedNotional);
            }
        }
    }
}
