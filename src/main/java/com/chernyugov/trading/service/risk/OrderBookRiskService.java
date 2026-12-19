package com.chernyugov.trading.service.risk;

import com.chernyugov.trading.entity.OrderLeg;
import com.chernyugov.trading.entity.OrderSide;
import com.chernyugov.trading.service.marketdata.BookLiquidity;
import com.chernyugov.trading.service.marketdata.MarketState;
import com.chernyugov.trading.service.screener.PairScreenerService;

import java.math.BigDecimal;
import java.time.Instant;

public final class OrderBookRiskService {
    private static final double MAX_SPREAD = 0.005;

    private OrderBookRiskService() {}

    public static OrderLeg price(MarketState market, String uid, OrderSide side, long lots, Instant now) {
        if (market == null) {
            return null;
        }
        var instrument = market.instrument(uid);
        var book = instrument == null ? null : instrument.book();
        if (!PairScreenerService.eligible(instrument, book, now)) {
            return null;
        }
        double bid = MarketState.bestBid(book.data());
        double ask = MarketState.bestAsk(book.data());
        if ((ask - bid) / ((ask + bid) / 2) > MAX_SPREAD) {
            return null;
        }
        var quote = BookLiquidity.estimate(book.data(), side == OrderSide.BUY, lots);
        if (quote == null) {
            return null;
        }
        BigDecimal best = BigDecimal.valueOf(side == OrderSide.BUY ? ask : bid);
        if (quote.limit().subtract(best).abs().doubleValue() / best.doubleValue() > MAX_SPREAD) {
            return null;
        }
        return new OrderLeg(uid, instrument.instrument().ticker(), side, lots, quote.limit(), instrument.instrument().lot(),
                instrument.instrument().future() != null);
    }
}
