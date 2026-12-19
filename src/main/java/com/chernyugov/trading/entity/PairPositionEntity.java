package com.chernyugov.trading.entity;

import java.time.Instant;
import java.util.UUID;

public record PairPositionEntity(UUID id, ExecutionMode mode, String account, PairTradePlan plan,
                                 PositionPhase phase, Instant createdAt) {}
