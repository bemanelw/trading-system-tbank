package com.chernyugov.trading.entity;

import java.math.BigDecimal;
import java.time.Instant;

public record FutureContract(String shareUid, int sharesPerContract, BigDecimal rublesPerPoint,
                             BigDecimal shortMargin, Instant lastTrade) {}
