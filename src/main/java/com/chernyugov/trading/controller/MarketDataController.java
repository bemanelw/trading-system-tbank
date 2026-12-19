package com.chernyugov.trading.controller;

import com.chernyugov.trading.config.LocalSettings;
import com.chernyugov.trading.dto.DashboardStateDto;
import com.chernyugov.trading.dto.StartCaptureRequest;
import com.chernyugov.trading.service.dashboard.DashboardService;
import com.chernyugov.trading.service.marketdata.MarketCaptureService;
import com.chernyugov.trading.service.order.OrderService;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.util.Objects;

@RestController
@RequestMapping("/api/capture")
public final class MarketDataController {
    private final MarketCaptureService capture;
    private final OrderService orders;
    private final DashboardService dashboard;

    public MarketDataController(MarketCaptureService capture, OrderService orders, DashboardService dashboard) {
        this.capture = capture;
        this.orders = orders;
        this.dashboard = dashboard;
    }

    @GetMapping("/configured")
    public boolean isMarketDataConfigured() throws IOException {
        return LocalSettings.value("TINVEST_READ_ONLY_TOKEN", null) != null;
    }

    @PostMapping(path = "/start", consumes = MediaType.APPLICATION_JSON_VALUE)
    public DashboardStateDto start(@RequestBody StartCaptureRequest request,
                                   @RequestParam(name = "uid", required = false) String uid) throws IOException {
        validate(request);
        capture.start(request.instruments(), request.stockFutures());
        return dashboard.state(uid);
    }

    @PostMapping(path = "/instruments", consumes = MediaType.APPLICATION_JSON_VALUE)
    public DashboardStateDto configurePair(@RequestBody StartCaptureRequest request,
                                           @RequestParam(name = "uid", required = false) String uid) throws IOException {
        validate(request);
        orders.configurePair(request.instruments(), request.stockFutures());
        return dashboard.state(uid);
    }

    private static void validate(StartCaptureRequest request) {
        if (request.instruments() == null || request.instruments().stream().anyMatch(Objects::isNull)) {
            throw new IllegalArgumentException("Укажите список инструментов");
        }
    }

    @PostMapping(path = "/stop", consumes = MediaType.APPLICATION_JSON_VALUE)
    public DashboardStateDto stop(@RequestParam(name = "uid", required = false) String uid) throws IOException {
        orders.stopCapture();
        return dashboard.state(uid);
    }
}
