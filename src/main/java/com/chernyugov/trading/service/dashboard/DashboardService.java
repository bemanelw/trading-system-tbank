package com.chernyugov.trading.service.dashboard;

import com.chernyugov.trading.dto.DashboardStateDto;
import com.chernyugov.trading.service.marketdata.MarketCaptureService;
import com.chernyugov.trading.service.order.OrderService;
import org.springframework.stereotype.Service;

@Service
public final class DashboardService {
    private final MarketCaptureService capture;
    private final OrderService orders;

    public DashboardService(MarketCaptureService capture, OrderService orders) {
        this.capture = capture;
        this.orders = orders;
    }

    public DashboardStateDto state(String instrumentUid) {
        return new DashboardStateDto(capture.view(instrumentUid), orders.view());
    }
}
