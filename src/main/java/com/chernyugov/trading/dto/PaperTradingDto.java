package com.chernyugov.trading.dto;

import java.util.List;

public record PaperTradingDto(boolean enabled, String pair, String message, int samples, int warmup, Double score,
                               PaperPositionDto position, double realizedPnl,
                               List<ScorePointDto> history, List<PaperActionDto> actions) {
    public record ScorePointDto(String time, double score) {}
    public record PaperActionDto(String time, String event, String detail, Double pnl) {}
    public record PaperPositionDto(String longTicker, String shortTicker, long longLots, long shortLots, String openedAt) {}
}
