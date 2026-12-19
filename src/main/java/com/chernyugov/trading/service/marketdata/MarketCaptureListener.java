package com.chernyugov.trading.service.marketdata;

import com.chernyugov.trading.entity.MarketInstrument;
import ru.tinkoff.piapi.contract.v1.MarketDataResponse;

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;

public interface MarketCaptureListener {
    default void prepared(Path directory, List<MarketInstrument> instruments) {}
    default void connecting(long id) {}
    default void connected() {}
    default void disconnected(String reason) {}
    default void message(MarketDataResponse message, Instant receivedAt) {}
}
