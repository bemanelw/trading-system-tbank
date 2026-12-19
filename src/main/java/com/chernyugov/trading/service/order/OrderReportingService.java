package com.chernyugov.trading.service.order;

import com.chernyugov.trading.dto.OrderReportDto;
import com.chernyugov.trading.dto.OrderReportDto.ClosedPairDto;
import com.chernyugov.trading.entity.OrderEntity;
import com.chernyugov.trading.repository.OrderRepository.ClosedPair;

import java.math.BigDecimal;
import java.util.List;

final class OrderReportingService {
    private OrderReportingService() {}

    static BigDecimal executedValue(OrderEntity order) {
        if (order.filled() == 0 || order.leg().lotSize() <= 0 || order.averagePrice() == null
                || order.averagePrice().signum() <= 0) {
            return null;
        }
        return order.averagePrice().multiply(BigDecimal.valueOf(order.filled()))
                .multiply(BigDecimal.valueOf(order.leg().lotSize()));
    }

    static OrderReportDto report(List<ClosedPair> pairs) {
        if (pairs.isEmpty()) {
            return OrderReportDto.EMPTY;
        }
        var rows = pairs.stream().map(OrderReportingService::closedPair).toList();
        var priced = rows.stream().filter(row -> row.net() != null).toList();
        if (priced.isEmpty()) {
            return new OrderReportDto(rows, 0, null, null, null);
        }
        BigDecimal gross = priced.stream().map(ClosedPairDto::gross).reduce(BigDecimal.ZERO, BigDecimal::add);
        BigDecimal commission = priced.stream().map(ClosedPairDto::commission).reduce(BigDecimal.ZERO, BigDecimal::add);
        return new OrderReportDto(rows, priced.size(), gross, commission, gross.subtract(commission));
    }

    private static ClosedPairDto closedPair(ClosedPair pair) {
        BigDecimal gross = pair.complete() ? pair.sold().subtract(pair.bought()) : null;
        return new ClosedPairDto(pair.longTicker(), pair.shortTicker(), pair.openedAt().toString(),
                pair.complete() ? pair.bought() : null, pair.complete() ? pair.sold() : null, gross,
                pair.complete() ? pair.commission() : null, pair.complete() ? gross.subtract(pair.commission()) : null);
    }
}
