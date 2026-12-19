package com.chernyugov.trading.dto;

public record StockFutureSignalDto(String stock, String future, String lastTrade, int shares,
                                   Double basisPct, Double capitalRub, Double expectedNetRub,
                                   boolean signal, String status, String grade, boolean fresh,
                                   int samples, int warmup, long checks, long passed, long blockedByLimit,
                                   double legLimitRub, Estimate lastEstimate) {
    /** Last valid two-book calculation. Never a source of order instructions. */
    public record Estimate(String time, double stockRub, double futureRub, double entryBasisRub,
                           Double targetRub, double feesRub, Double limitNetRub, double minimumRub,
                           double requiredLimitRub, double capitalRub, double stockExitRub, double futureExitRub) {}
}
