package com.chernyugov.trading.controller;

import com.chernyugov.trading.dto.RebalanceReplayDto;
import com.chernyugov.trading.service.rebalance.RebalanceReplayService;
import com.chernyugov.trading.service.rebalance.RebalanceScreenerService;
import com.chernyugov.trading.service.rebalance.RebalanceMonitor;
import com.chernyugov.trading.service.rebalance.IndexCompositionService;
import org.springframework.web.bind.annotation.*;

import java.io.IOException;
import java.util.List;

@RestController
@RequestMapping("/api/rebalance")
public final class RebalanceController {
    private final RebalanceReplayService replay;
    private final RebalanceScreenerService screener;
    private final RebalanceMonitor monitor;
    private final IndexCompositionService composition;

    public RebalanceController(RebalanceReplayService replay, RebalanceScreenerService screener, RebalanceMonitor monitor,
                               IndexCompositionService composition) {
        this.composition = composition;
        this.monitor = monitor;
        this.replay = replay;
        this.screener = screener;
    }

    @GetMapping("/monitor")
    public RebalanceMonitor.Status status() { return monitor.status(); }

    @GetMapping("/composition")
    public IndexCompositionService.Composition composition() { return composition.current(); }

    @GetMapping("/events")
    public List<RebalanceReplayDto.EventInfo> events() { return replay.events(); }

    @GetMapping("/replay")
    public RebalanceReplayDto replay(@RequestParam("effective") String effective,
                                     @RequestParam(name="budget", defaultValue="200000") int budget,
                                     @RequestParam(name="tariff", defaultValue="TRADER") String tariff) {
        return replay.replay(effective, budget, switch (tariff) {
            case "INVESTOR" -> RebalanceReplayService.Tariff.INVESTOR;
            case "TRADER" -> RebalanceReplayService.Tariff.TRADER;
            case "STRESS" -> RebalanceReplayService.Tariff.STRESS;
            default -> throw new IllegalArgumentException("Неизвестный тариф");
        });
    }

    @PostMapping("/scan")
    public RebalanceScreenerService.Snapshot scan(@RequestBody RebalanceScreenerService.Request request) throws IOException {
        return screener.scan(request);
    }
}
