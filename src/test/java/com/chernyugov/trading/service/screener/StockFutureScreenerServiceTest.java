package com.chernyugov.trading.service.screener;

import com.chernyugov.trading.entity.FutureContract;
import com.chernyugov.trading.entity.MarketInstrument;
import com.chernyugov.trading.service.marketdata.BookLiquidity;
import com.chernyugov.trading.service.marketdata.MarketState;
import org.junit.jupiter.api.Test;
import ru.tinkoff.piapi.contract.v1.MarketDataResponse;
import ru.tinkoff.piapi.contract.v1.Order;
import ru.tinkoff.piapi.contract.v1.OrderBook;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class StockFutureScreenerServiceTest {
    private static final Instant START = Instant.parse("2026-01-05T10:00:00Z");

    @Test
    void ranksIndependentPairsUsingExecutableBooksAndPricesConvertedToRubles() {
        var state = market();
        var screener = new StockFutureScreenerService(5, 15_000);
        for (int i = 0; i < 60; i++) {
            Instant at = START.plusSeconds(i);
            update(state, at, 20_200, 21_200);
            assertTrue(screener.evaluate(state, 1, true, at).stream().noneMatch(row -> row.row().signal()));
        }

        var at = START.plusSeconds(60);
        update(state, at, 20_400, 21_200);
        var ranked = screener.evaluate(state, 1, true, at);
        assertEquals(2, ranked.size());
        var first = ranked.getFirst();
        assertEquals("SBER", first.row().stock());
        assertTrue(first.row().signal());
        assertEquals(2, first.row().basisPct(), 1e-8);
        assertEquals(12_000, first.row().capitalRub(), 1e-8);
        assertTrue(first.row().expectedNetRub() > 0);
        assertNotNull(first.plan());
        var row = first.row();
        assertEquals(1, row.checks());
        assertEquals(1, row.passed());
        assertEquals("Топовый", row.grade());
        assertEquals(200, row.lastEstimate().entryBasisRub(), 1e-8);
        assertEquals(111, row.lastEstimate().targetRub(), 1e-8);
        assertEquals(2, row.lastEstimate().minimumRub(), 1e-8);
        assertEquals(89 - row.lastEstimate().feesRub(), row.lastEstimate().limitNetRub(), 1e-8);
        assertEquals(1, screener.evaluate(state, 1, true, at).getFirst().row().checks());
        var stale = screener.evaluate(state, 1, true, at.plusSeconds(4)).stream()
                .filter(r -> r.row().stock().equals("SBER")).findFirst().orElseThrow();
        assertFalse(stale.row().fresh());
        assertNull(stale.plan());
        assertNull(stale.row().grade());
        assertNull(stale.row().expectedNetRub());
        assertEquals(row.lastEstimate(), stale.row().lastEstimate());
        assertEquals(10, first.plan().longLeg().lots());
        assertEquals(1, first.plan().shortLeg().lots());
        assertEquals(20_400, first.plan().shortLeg().limit().longValueExact());
        assertTrue(first.plan().shortLeg().future());
        assertFalse(ranked.getLast().row().signal());
        assertNull(ranked.getLast().plan());

        assertFalse(StockFutureScreenerService.canEnter(state, first.plan(), at.plusSeconds(4)));
        assertTrue(screener.evaluate(state, 2, true, at).stream().noneMatch(r -> r.row().signal()));
    }

    @Test
    void reportsWhenAFullHedgeExceedsTheLegBudget() {
        var state = market();
        var screener = new StockFutureScreenerService(5, 10_100);
        for (int i = 0; i < 61; i++) {
            Instant at = START.plusSeconds(i);
            update(state, at, i == 60 ? 20_400 : 20_200, 21_200);
            var rows = screener.evaluate(state, 1, true, at);
            if (i == 60) {
                var sber = rows.stream().filter(row -> row.row().stock().equals("SBER")).findFirst().orElseThrow();
                assertNull(sber.plan());
                assertNull(sber.row().grade());
                assertEquals(1, sber.row().blockedByLimit());
                assertTrue(sber.row().status().contains("лимит"));
            }
        }
    }

    @Test
    void gradesDependOnConservativeNetRelativeToEntryThreshold() {
        assertNull(StockFutureScreenerService.grade(1.99, 2));
        assertEquals("Базовый", StockFutureScreenerService.grade(2, 2));
        assertEquals("Хороший", StockFutureScreenerService.grade(4, 2));
        assertEquals("Отличный", StockFutureScreenerService.grade(8, 2));
        assertEquals("Топовый", StockFutureScreenerService.grade(16, 2));
    }

    private static MarketState market() {
        return new MarketState(List.of(new MarketInstrument("sber", "SBER", 10, "rub"),
                future("sber", "SRH6"), new MarketInstrument("gazp", "GAZP", 10, "rub"), future("gazp", "GZH6")));
    }

    private static MarketInstrument future(String share, String ticker) {
        var contract = new FutureContract(share, 100, new BigDecimal("0.5"), BigDecimal.valueOf(2000),
                START.plusSeconds(864_000));
        return new MarketInstrument(ticker, ticker, 1, "rub", true, contract);
    }

    private static void update(MarketState state, Instant at, long sberFuture, long gazpFuture) {
        updateBook(state, at, "sber", 99.9, 100, 100);
        updateBook(state, at, "gazp", 104.9, 105, 100);
        updateBook(state, at, "SRH6", sberFuture, sberFuture + 2, 20);
        updateBook(state, at, "GZH6", gazpFuture, gazpFuture + 2, 20);
    }

    private static void updateBook(MarketState state, Instant at, String uid, double bid, double ask, long qty) {
        var book = OrderBook.newBuilder().setInstrumentUid(uid).setIsConsistent(true)
                .addBids(order(bid, qty)).addAsks(order(ask, qty));
        state.accept(MarketDataResponse.newBuilder().setOrderbook(book).build(), at);
    }

    private static Order order(double price, long quantity) {
        return Order.newBuilder().setPrice(BookLiquidity.quotation(BigDecimal.valueOf(price))).setQuantity(quantity).build();
    }
}
