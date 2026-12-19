package com.chernyugov.trading.entity;

import java.util.List;
import java.util.Map;

/** Observations only. Entry logic receives a separate slice without exit prices. */
public record RebalanceEvent(String published, String effective, String entry, String exit, String link,
                             List<Stock> stocks, String contract, double reference, double sell,
                             int capacity, double buy, int coverCapacity, double settlement,
                             boolean expires, double index, double fund, List<Mark> days) {
    public record Stock(String ticker, int lot, double price, long volume, double close, long outVolume,
                        Map<String, Double> dividends) {}
    public record Mark(String day, List<Double> stocks, double future, double index, double fund) {}
}
