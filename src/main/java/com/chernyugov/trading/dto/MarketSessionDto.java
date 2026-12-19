package com.chernyugov.trading.dto;

import java.util.List;

public record MarketSessionDto(String phase, String note, String session, boolean active, long connection,
                               List<String> configured, long messages, String lastReceivedAt, String serverTime,
                               List<InstrumentSummaryDto> instruments, OrderBookDto selected, PaperTradingDto paper,
                               boolean stockFutures, List<StockFutureSignalDto> stockFutureSignals) {
    public record InstrumentSummaryDto(String uid, String ticker, int lot, String status, long books, long trades,
                                       Double bid, Double ask, Long ageMs, Boolean consistent) {}

    public record OrderBookDto(String uid, String ticker, List<PriceLevelDto> bids, List<PriceLevelDto> asks,
                               List<MarketTradeDto> trades, String exchangeTime, String receivedAt, Boolean consistent) {}

    public record PriceLevelDto(double price, long lots) {}
    public record MarketTradeDto(String exchangeTime, double price, long lots, String direction) {}
}
