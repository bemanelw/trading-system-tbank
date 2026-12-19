package com.chernyugov.trading.entity;

import java.math.BigDecimal;

public record OrderLeg(String uid, String ticker, OrderSide side, long lots, BigDecimal limit, int lotSize, boolean future) {
    public OrderLeg(String uid, String ticker, OrderSide side, long lots, BigDecimal limit, int lotSize) {
        this(uid, ticker, side, lots, limit, lotSize, false);
    }

    public OrderLeg(String uid, String ticker, OrderSide side, long lots, BigDecimal limit) {
        this(uid, ticker, side, lots, limit, 0);
    }
}
