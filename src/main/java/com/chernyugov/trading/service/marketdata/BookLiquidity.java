package com.chernyugov.trading.service.marketdata;

import ru.tinkoff.piapi.contract.v1.Order;
import ru.tinkoff.piapi.contract.v1.OrderBook;
import ru.tinkoff.piapi.contract.v1.Quotation;

import java.math.BigDecimal;
import java.math.MathContext;
import java.util.Comparator;

public final class BookLiquidity {
    public record FillQuote(BigDecimal average, BigDecimal limit) {}

    private BookLiquidity() {}

    public static FillQuote estimate(OrderBook book, boolean buy, long lots) {
        if (lots <= 0) {
            return null;
        }
        Comparator<Order> priceOrder = Comparator.comparing(level -> decimal(level.getPrice()));
        var levels = (buy ? book.getAsksList() : book.getBidsList()).stream()
                .filter(level -> level.getQuantity() > 0 && decimal(level.getPrice()).signum() > 0)
                .sorted(buy ? priceOrder : priceOrder.reversed()).toList();
        long remaining = lots;
        BigDecimal total = BigDecimal.ZERO;
        for (var level : levels) {
            long take = Math.min(remaining, level.getQuantity());
            BigDecimal price = decimal(level.getPrice());
            total = total.add(price.multiply(BigDecimal.valueOf(take)));
            remaining -= take;
            if (remaining == 0) {
                return new FillQuote(total.divide(BigDecimal.valueOf(lots), MathContext.DECIMAL64), price);
            }
        }
        return null;
    }

    public static BigDecimal decimal(Quotation price) {
        return BigDecimal.valueOf(price.getUnits()).add(BigDecimal.valueOf(price.getNano(), 9));
    }

    public static Quotation quotation(BigDecimal price) {
        long units = price.longValue();
        int nanos = price.subtract(BigDecimal.valueOf(units)).movePointRight(9).intValueExact();
        return Quotation.newBuilder().setUnits(units).setNano(nanos).build();
    }
}
