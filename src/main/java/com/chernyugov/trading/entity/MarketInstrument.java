package com.chernyugov.trading.entity;

public record MarketInstrument(String uid, String ticker, int lot, String currency, boolean shortable,
                               FutureContract future) {
    public MarketInstrument(String uid, String ticker, int lot, String currency, boolean shortable) {
        this(uid, ticker, lot, currency, shortable, null);
    }

    public MarketInstrument(String uid, String ticker, int lot, String currency) {
        this(uid, ticker, lot, currency, false);
    }
}
