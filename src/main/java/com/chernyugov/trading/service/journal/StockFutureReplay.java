package com.chernyugov.trading.service.journal;

import com.chernyugov.trading.dto.StockFutureSignalDto;
import com.chernyugov.trading.dto.StockFutureSignalDto.Estimate;
import com.chernyugov.trading.service.marketdata.MarketState;
import com.chernyugov.trading.service.marketdata.StockFutureManifest;
import com.chernyugov.trading.service.screener.StockFutureScreenerService;
import ru.tinkoff.piapi.contract.v1.MarketDataResponse;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Path;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/** Independent event study by pair. No broker, no simulated account or shared capital. */
public final class StockFutureReplay {
    private StockFutureReplay() {}

    public static void report(Path dir, double feeBps, double limit, PrintStream out) throws IOException {
        if (!Double.isFinite(feeBps) || feeBps < 0 || !Double.isFinite(limit) || limit <= 0) {
            throw new IllegalArgumentException("Invalid fee or limit");
        }
        var state = new MarketState(StockFutureManifest.read(dir));
        var screener = new StockFutureScreenerService(feeBps, limit);
        Map<String, Study> studies = new LinkedHashMap<>();
        for (var item : state.instruments()) {
            var c = item.instrument().future();
            if (c != null) {
                String name = state.instrument(c.shareUid()).instrument().ticker() + "/" + item.instrument().ticker();
                studies.put(name, new Study(feeBps));
                out.printf(Locale.ROOT, "%s shares=%d RUB_per_point=%s lastTrade=%s%n",
                        name, c.sharesPerContract(), c.rublesPerPoint(), c.lastTrade());
            }
        }
        Instant start = null, last = null, tick = null;
        long sequence = -1, connection = -1, epoch = 0;
        var segments = LeadLagReport.segments(dir);
        if (segments.isEmpty()) throw new IOException("Нет завершённых сегментов .mdj");
        for (Path file : segments) {
            try (var reader = new Journal.Reader(file)) {
                for (Journal.Frame f; (f = reader.next()) != null;) {
                    if (sequence >= 0 && f.sequence() != sequence + 1) throw new IOException("Разрыв журнала " + file);
                    sequence = f.sequence();
                    if (f.kind() != Journal.MARKET_DATA) {
                        connection = -1;
                        continue;
                    }
                    Instant at = f.receivedAt();
                    if (start == null) start = at;
                    if (tick == null || connection != f.connection() || at.isBefore(last) || at.isAfter(last.plusSeconds(300))) {
                        studies.values().forEach(Study::reset);
                        state.clearQuotes();
                        epoch++;
                        connection = f.connection();
                        tick = at.plusSeconds(1);
                    }
                    // Apply an event only after sampling timestamps strictly earlier than its receipt.
                    while (tick.isBefore(at)) {
                        for (var value : screener.evaluate(state, epoch, true, tick)) {
                            var row = value.row();
                            studies.get(row.stock() + "/" + row.future()).observe(tick, row);
                        }
                        tick = tick.plusSeconds(1);
                    }
                    state.accept(MarketDataResponse.parseFrom(f.payload()), at);
                    last = at;
                }
            }
        }
        studies.values().forEach(Study::reset);
        out.printf(Locale.ROOT, "start=%s end=%s fee_bps=%.4f leg_limit=%.2f segments=%d epochs=%d%n",
                start, last, feeBps, limit, segments.size(), epoch);
        out.println("pair,checks,over_limit,qualified_checks,best_net_rub,max_leg_rub,scenario,episodes,missed_entry,"
                + "incomplete,closed,ever_gross_positive,ever_net_positive,positive,target,stop,timeout,gross_rub,fees_rub,net_rub");
        studies.forEach((name, s) -> {
            String prefix = name + "," + s.checks + "," + s.blocked + "," + s.passed + ","
                    + (s.best == null ? "" : String.format(Locale.ROOT, "%.4f", s.best))
                    + String.format(Locale.ROOT, ",%.2f", s.maxLeg);
            s.signal.print(prefix + ",signal", out);
            s.raw.print(prefix + ",gross_only", out);
        });
    }

    static final class Study {
        final Trial signal;
        final Trial raw;
        long checks, blocked, passed, previous;
        Double best;
        double maxLeg;

        Study(double bps) {
            signal = new Trial(bps);
            raw = new Trial(bps);
        }

        void reset() {
            previous = 0;
            signal.reset();
            raw.reset();
        }

        void observe(Instant now, StockFutureSignalDto row) {
            var e = row.fresh() ? row.lastEstimate() : null;
            boolean changed = row.checks() > previous;
            previous = row.checks();
            boolean eligible = e != null && e.targetRub() != null
                    && e.requiredLimitRub() <= row.legLimitRub()
                    && Instant.parse(row.lastTrade()).isAfter(now.plusSeconds(86_400));
            if (changed && e != null && e.targetRub() != null) {
                checks++;
                maxLeg = Math.max(maxLeg, e.requiredLimitRub());
                if (e.requiredLimitRub() > row.legLimitRub()) blocked++;
                if (row.signal()) passed++;
                if (eligible && (best == null || e.limitNetRub() > best)) best = e.limitNetRub();
            }
            signal.tick(now, e, changed, row.signal() && eligible);
            raw.tick(now, e, changed, eligible && e.entryBasisRub() > e.targetRub());
        }
    }

    /** At most one observation per continuous opportunity, no overlap within a pair/scenario. */
    static final class Trial {
        private final double fee;
        private boolean above;
        private Instant detected;
        private Estimate entry;
        private boolean entered;
        private Instant exitRequested;
        private Reason reason;
        private enum Reason { TARGET, STOP, TIMEOUT }
        int episodes, missed, incomplete, closed, positive, target, stop, timeout;
        private boolean grossReached, netReached;
        int grossWins, netWins;
        double gross, fees, net;

        Trial(double bps) { fee = bps / 10_000; }

        void reset() {
            if (detected != null) incomplete++;
            detected = null;
            above = false;
        }

        void tick(Instant now, Estimate book, boolean changed, boolean opportunity) {
            boolean trigger = changed && opportunity && !above;
            if (changed) above = opportunity;
            if (detected == null) {
                if (trigger && book != null) {
                    episodes++;
                    detected = now;
                    entry = book;
                    entered = false;
                    grossReached = netReached = false;
                    exitRequested = null;
                }
                return;
            }
            if (!entered) {
                // Both original limits must still be marketable after one second.
                if (book == null || book.stockRub() > entry.stockRub() || book.futureRub() < entry.futureRub()) {
                    missed++;
                    detected = null;
                    return;
                }
                entered = true;
            }
            if (exitRequested != null && now.isAfter(exitRequested.plusSeconds(15))) {
                incomplete++;
                detected = null;
                return;
            }
            if (book == null) {
                if (exitRequested == null && !now.isBefore(detected.plusSeconds(300))) request(now, Reason.TIMEOUT);
                return;
            }
            double change = entry.entryBasisRub() + book.stockExitRub() - book.futureExitRub();
            double costs = fee * (entry.stockRub() + entry.futureRub() + book.stockExitRub() + book.futureExitRub());
            double pnl = change - costs;
            if (!now.isAfter(detected.plusSeconds(300))) {
                grossReached |= change > 0;
                netReached |= pnl > 0;
            }
            if (exitRequested == null) {
                if (pnl >= entry.minimumRub()) request(now, Reason.TARGET);
                else if (pnl <= -entry.stockRub() * 0.005) request(now, Reason.STOP);
                else if (!now.isBefore(detected.plusSeconds(300))) request(now, Reason.TIMEOUT);
                return;
            }
            // First eligible quote at least a second after the exit decision, including adverse moves.
            closed++;
            if (grossReached) grossWins++;
            if (netReached) netWins++;
            gross += change;
            fees += costs;
            if (pnl > 0) positive++;
            net += pnl;
            switch (reason) {
                case TARGET -> target++;
                case STOP -> stop++;
                case TIMEOUT -> timeout++;
            }
            detected = null;
        }

        private void request(Instant at, Reason why) {
            exitRequested = at;
            reason = why;
        }

        void print(String key, PrintStream out) {
            out.printf(Locale.ROOT, "%s,%d,%d,%d,%d,%d,%d,%d,%d,%d,%d,%.4f,%.4f,%.4f%n", key,
                    episodes, missed, incomplete, closed, grossWins, netWins, positive, target, stop, timeout,
                    gross, fees, net);
        }
    }
}
