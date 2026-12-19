package com.chernyugov.trading.service.order;

import com.chernyugov.trading.entity.OrderStatus;

import java.math.BigDecimal;

public record BrokerOrderExecution(OrderStatus status, long filled, String brokerId,
                                   BigDecimal averagePrice, BigDecimal commission) {}
