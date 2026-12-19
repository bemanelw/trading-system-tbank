package com.chernyugov.trading.service.journal;

import com.chernyugov.trading.dto.StockFutureSignalDto.Estimate;
import org.junit.jupiter.api.Test;

import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertEquals;

class StockFutureReplayTest {
    private static final Instant START = Instant.parse("2026-12-10T12:00:00Z");
    private static Estimate quote(double bid, double ask) {
        return new Estimate(START.toString(), 10_000, bid, bid - 10_000, 110d, 20, 90d, 2,
                ask, 12_000, 9_999, ask);
    }

    @Test
    void chargesAllFourFeesAndUsesPricesAfterDelay() {
        var trial = new StockFutureReplay.Trial(5);
        trial.tick(START, quote(10200, 10201), true, true);
        trial.tick(START.plusSeconds(1), quote(10200, 10201), false, true);
        trial.tick(START.plusSeconds(2), quote(10140, 10142), true, true);
        assertEquals(0, trial.closed);
        trial.tick(START.plusSeconds(3), quote(10180, 10181), true, true);
        assertEquals(18, trial.gross, 1e-8);
        assertEquals(20.19, trial.fees, 1e-8);
        assertEquals(-2.19, trial.net, 1e-8);
        assertEquals(1, trial.target);
        assertEquals(1, trial.netWins);
        assertEquals(0, trial.positive);
        trial.tick(START.plusSeconds(4), quote(10200, 10201), true, true);
        assertEquals(1, trial.episodes);
    }

    @Test
    void countsLostLimitsAndDoesNotInventTradesAtDisconnect() {
        var trial = new StockFutureReplay.Trial(5);
        trial.tick(START, quote(10200, 10201), true, true);
        trial.tick(START.plusSeconds(1), quote(10199, 10201), true, false);
        assertEquals(1, trial.missed);
        trial.tick(START.plusSeconds(2), quote(10200, 10201), true, true);
        trial.tick(START.plusSeconds(3), quote(10200, 10201), true, true);
        trial.reset();
        assertEquals(2, trial.episodes);
        assertEquals(1, trial.incomplete);
        assertEquals(0, trial.closed);
    }

    @Test
    void distinguishesConvergenceBeforeFeesFromProfitAndTimesOut() {
        var trial = new StockFutureReplay.Trial(5);
        trial.tick(START, quote(10200, 10201), true, true);
        trial.tick(START.plusSeconds(1), quote(10200, 10201), true, true);
        trial.tick(START.plusSeconds(300), quote(10190, 10191), true, false);
        trial.tick(START.plusSeconds(301), quote(10191, 10192), true, false);
        assertEquals(1, trial.timeout);
        assertEquals(1, trial.grossWins);
        assertEquals(0, trial.netWins);
        assertEquals(0, trial.positive);
        assertEquals(7, trial.gross, 1e-8); // (10,200 - 10,000) + (9,999 - 10,192)
    }
}
