package com.chernyugov.trading.entity;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

public record OrderEntity(UUID id, UUID positionId, OrderLeg leg, boolean entry, OrderStatus status, long filled,
                          String brokerId, Instant createdAt, BigDecimal averagePrice, BigDecimal commission) {}
