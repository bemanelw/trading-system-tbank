package com.chernyugov.trading.dto;

import java.math.BigDecimal;
import java.util.List;

public record OrderReportDto(List<ClosedPairDto> pairs, int pricedCount, BigDecimal gross, BigDecimal commission,
                             BigDecimal net) {
    public static final OrderReportDto EMPTY = new OrderReportDto(List.of(), 0, null, null, null);

    public record ClosedPairDto(String longTicker, String shortTicker, String openedAt, BigDecimal bought,
                                BigDecimal sold, BigDecimal gross, BigDecimal commission, BigDecimal net) {}
}
