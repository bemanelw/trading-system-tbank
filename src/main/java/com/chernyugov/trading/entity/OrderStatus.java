package com.chernyugov.trading.entity;

public enum OrderStatus {
    AWAITING_CONFIRMATION, WORKING, FILLED, CANCELLED, REJECTED;

    public boolean terminal() {
        return this == FILLED || this == CANCELLED || this == REJECTED;
    }
}
