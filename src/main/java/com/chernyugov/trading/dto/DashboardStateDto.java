package com.chernyugov.trading.dto;

import com.fasterxml.jackson.annotation.JsonUnwrapped;

public record DashboardStateDto(@JsonUnwrapped MarketSessionDto market, OrderExecutionDto execution) {}
