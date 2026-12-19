package com.chernyugov.trading.dto;

import com.chernyugov.trading.entity.ExecutionMode;
import com.chernyugov.trading.entity.OrderSide;
import com.chernyugov.trading.entity.OrderStatus;
import com.chernyugov.trading.entity.PositionPhase;

import java.math.BigDecimal;
import java.util.List;

public record OrderExecutionDto(ExecutionMode mode, boolean armed, String message,
                                PositionRowDto position, List<OrderRowDto> orders, boolean unresolved,
                                OrderReportDto report, EntryStatsDto entryStats) {
    public record OrderRowDto(String id, String ticker, OrderSide side, boolean entry, long lots, long filled,
                              BigDecimal limit, OrderStatus status, String brokerId, String time,
                              BigDecimal averagePrice, BigDecimal executedValue, BigDecimal commission, boolean future) {}

    public record PositionRowDto(String id, PositionPhase phase, String longTicker, long longLots,
                                 String shortTicker, long shortLots) {}

    public record EntryStatsDto(long checked, long aboveThreshold, long blockedByCosts, String lastCandidate,
                                Double expectedGross, Double costs) {}
}
