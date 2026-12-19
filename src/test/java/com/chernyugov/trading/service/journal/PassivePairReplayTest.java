package com.chernyugov.trading.service.journal;

import com.chernyugov.trading.service.journal.LeadLagReport.Quote;
import org.junit.jupiter.api.Test;
import ru.tinkoff.piapi.contract.v1.Order;
import ru.tinkoff.piapi.contract.v1.OrderBook;
import ru.tinkoff.piapi.contract.v1.Quotation;
import ru.tinkoff.piapi.contract.v1.Trade;
import ru.tinkoff.piapi.contract.v1.TradeDirection;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;

import static org.junit.jupiter.api.Assertions.assertTrue;

class PassivePairReplayTest {
    @Test
    void consumesQueueAndLiquidatesOnlyTheActuallyFilledLots() {
        var stats = new PassivePairReplay.Comparison();
        var entry = quote(100, 101);
        var exit = quote(99, 101);
        var replay = PassivePairReplay.open(stats, 1000, 5, 1, 1, entry, entry);
        replay.onTrade(0, print(100, 1000, TradeDirection.TRADE_DIRECTION_SELL), 1, 2);
        replay.onTrade(0, print(100, 1000, TradeDirection.TRADE_DIRECTION_BUY), 2, 2);
        replay.onTrade(0, print(100, 90, TradeDirection.TRADE_DIRECTION_SELL), 2, 2);
        replay.onTrade(0, print(100, 11, TradeDirection.TRADE_DIRECTION_SELL), 3, 3);
        replay.expire(exit, null);
        replay.onTrade(1, print(101, 1000, TradeDirection.TRADE_DIRECTION_BUY), replay.cutoff(), replay.cutoff() + 1);
        replay.finish(exit, exit);

        String report = report(stats);
        assertTrue(report.contains("both full 0 | one leg 1 (max 100.00 RUB)"), report);
        assertTrue(report.contains("any partial 1 | unresolved 0"), report);
        assertTrue(report.contains("known net -1.0995 RUB"), report);
    }

    @Test
    void tradeThroughIsASeparateFillAssumptionAndStaleUnwindStaysUnresolved() {
        var stats = new PassivePairReplay.Comparison();
        var entry = quote(100, 101);
        var replay = PassivePairReplay.open(stats, 1000, 5, 1, 1, entry, entry);
        replay.onTrade(0, print(99, 1, TradeDirection.TRADE_DIRECTION_SELL), 2, 2);
        replay.expire(null, entry);
        replay.finish(entry, entry);

        String report = report(stats);
        assertTrue(report.contains("at-limit      no-fill 1"), report);
        assertTrue(report.contains("through-limit no-fill 0 | both full 0 | one leg 1"), report);
        assertTrue(report.contains("unresolved 1 (with fills 1"), report);
    }

    private static String report(PassivePairReplay.Comparison stats) {
        var buffer = new ByteArrayOutputStream();
        stats.print(new PrintStream(buffer));
        return buffer.toString();
    }

    private static Quote quote(long bid, long ask) {
        var book = OrderBook.newBuilder().addBids(level(bid)).addAsks(level(ask)).build();
        return new Quote(0, 0, bid, ask, 100, 100, book);
    }

    private static Order level(long price) {
        return Order.newBuilder().setQuantity(100).setPrice(Quotation.newBuilder().setUnits(price)).build();
    }

    private static Trade print(long price, long lots, TradeDirection direction) {
        return Trade.newBuilder().setPrice(Quotation.newBuilder().setUnits(price)).setQuantity(lots)
                .setDirection(direction).build();
    }
}
