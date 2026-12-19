package com.chernyugov.trading.service.strategy;

import com.chernyugov.trading.entity.MarketInstrument;
import com.chernyugov.trading.service.marketdata.MarketState;
import com.chernyugov.trading.service.screener.PairScreenerService.Assessment;
import com.chernyugov.trading.service.strategy.PairTradingStrategy.EntryOutcome;
import org.junit.jupiter.api.Test;
import ru.tinkoff.piapi.contract.v1.MarketDataResponse;
import ru.tinkoff.piapi.contract.v1.Order;
import ru.tinkoff.piapi.contract.v1.OrderBook;
import ru.tinkoff.piapi.contract.v1.Quotation;

import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

class PairTradingStrategyTest {
    @Test
    void identifiesTheCostRejectionEvenWhenTheSignalIsAboveTheThreshold() {
        var now = Instant.parse("2026-11-23T12:30:00Z");
        var market = new MarketState(List.of(
                new MarketInstrument("a", "TATN", 1, "rub", true),
                new MarketInstrument("b", "TATNP", 1, "rub", true)));
        market.accept(book("a"), now);
        market.accept(book("b"), now);
        var strategy = new PairTradingStrategy(10_000);
        var weakSignal = new Assessment("TATN / TATNP", "", 120, -1.95, 0.0001, now, true, true);
        var costlySignal = new Assessment("TATN / TATNP", "", 120, -3.5, 0.0001, now, true, true);

        assertEquals(EntryOutcome.BELOW_THRESHOLD, strategy.evaluateEntry(market, weakSignal, now).outcome());
        var costRejection = strategy.evaluateEntry(market, costlySignal, now);
        assertEquals(EntryOutcome.ENTRY_COSTS, costRejection.outcome());
        assertEquals(0.990099, costRejection.expectedGross(), 0.000001);
        assertEquals(23.76, costRejection.costs(), 0.000001);
        assertNull(costRejection.plan());
        assertNotNull(strategy.sandboxCheckEntry(market, true, now));
    }

    private static MarketDataResponse book(String uid) {
        var bid = Order.newBuilder().setPrice(Quotation.newBuilder().setUnits(99).setNano(990_000_000)).setQuantity(100);
        var ask = Order.newBuilder().setPrice(Quotation.newBuilder().setUnits(100).setNano(10_000_000)).setQuantity(100);
        return MarketDataResponse.newBuilder().setOrderbook(OrderBook.newBuilder()
                .setInstrumentUid(uid).setIsConsistent(true).addBids(bid).addAsks(ask)).build();
    }
}
