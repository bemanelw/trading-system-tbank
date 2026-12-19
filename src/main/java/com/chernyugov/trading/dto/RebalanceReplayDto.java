package com.chernyugov.trading.dto;

import com.chernyugov.trading.service.strategy.IndexRebalanceStrategy.Plan;
import java.util.List;

public record RebalanceReplayDto(EventInfo event, Plan plan, List<Frame> frames) {
    public record EventInfo(String effective, String published, String entry, String exit, List<String> tickers,
                            String contract, String link) {}
    public record Fill(String ticker, String side, long units, double price, double commission) {}
    public record Frame(String time, String stage, double basketPct, double indexPct, double stock,
                        double hedge, double fees, double dividends, double pnl, double fundGain,
                        List<Fill> fills) {}
}
