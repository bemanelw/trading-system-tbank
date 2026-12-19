package com.chernyugov.trading.entity;

public record PairTradePlan(OrderLeg longLeg, OrderLeg shortLeg, boolean longFirst) {}
