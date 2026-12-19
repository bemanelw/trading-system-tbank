package com.chernyugov.trading.controller;

import com.chernyugov.trading.dto.DashboardStateDto;
import com.chernyugov.trading.dto.SetTradingEnabledRequest;
import com.chernyugov.trading.entity.ExecutionMode;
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

@RestController
@RequestMapping("/api")
public final class OrderController {
    private final OrderService orders;
    private final MarketCaptureService capture;
    private final DashboardService dashboard;

    public OrderController(OrderService orders, MarketCaptureService capture, DashboardService dashboard) {
        this.orders = orders;
        this.capture = capture;
        this.dashboard = dashboard;
    }

    public record TradingStatus(ExecutionMode mode, boolean armed, boolean hasPosition, boolean unresolved) {}

    @GetMapping("/trading/status")
    public TradingStatus status() {
        var state = orders.view();
        return new TradingStatus(state.mode(), state.armed(), state.position() != null, state.unresolved());
    }

    @PostMapping(path = "/paper", consumes = MediaType.APPLICATION_JSON_VALUE)
    public DashboardStateDto setPaperMode(@RequestBody SetTradingEnabledRequest request,
                                         @RequestParam(name = "uid", required = false) String uid) {
        capture.paper(enabled(request));
        return dashboard.state(uid);
    }

    @PostMapping(path = "/trading/arm", consumes = MediaType.APPLICATION_JSON_VALUE)
    public DashboardStateDto arm(@RequestBody SetTradingEnabledRequest request,
                                 @RequestParam(name = "uid", required = false) String uid) {
        orders.arm(enabled(request));
        return dashboard.state(uid);
    }

    @PostMapping(path = "/trading/close", consumes = MediaType.APPLICATION_JSON_VALUE)
    public DashboardStateDto closePosition(@RequestParam(name = "uid", required = false) String uid) {
        orders.requestClose();
        return dashboard.state(uid);
    }

    @PostMapping(path = "/trading/sandbox-check", consumes = MediaType.APPLICATION_JSON_VALUE)
    public DashboardStateDto sandboxCheck(@RequestParam(name = "uid", required = false) String uid) {
        orders.requestSandboxCheck();
        return dashboard.state(uid);
    }

    @PostMapping(path = "/trading/confirm-flat", consumes = MediaType.APPLICATION_JSON_VALUE)
    public DashboardStateDto confirmFlat(@RequestParam(name = "uid", required = false) String uid) {
        orders.confirmFlat();
        return dashboard.state(uid);
    }

    private static boolean enabled(SetTradingEnabledRequest request) {
        if (request.enabled() == null) {
            throw new IllegalArgumentException("Укажите enabled");
        }
        return request.enabled();
    }
}
