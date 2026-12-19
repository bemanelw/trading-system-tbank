package com.chernyugov.trading.service.journal;

import com.chernyugov.trading.service.marketdata.MarketState;
import ru.tinkoff.piapi.contract.v1.MarketDataResponse;
import ru.tinkoff.piapi.contract.v1.Order;
import ru.tinkoff.piapi.contract.v1.OrderBook;
import ru.tinkoff.piapi.contract.v1.SecurityTradingStatus;
import ru.tinkoff.piapi.contract.v1.Trade;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.NavigableMap;
import java.util.Set;
import java.util.TreeMap;

public final class LeadLagReport {
    private static final long SECOND = 1_000_000_000L;
    private static final long LOOKBACK = 10 * SECOND;
    private static final long MAX_AGE = 3 * SECOND;
    private static final long MAX_SKEW = 2 * SECOND;
    private static final double MIN_MOVE = 0.0003;
    private static final double OFI_THRESHOLD = 0.15;
    private static final List<Integer> HORIZONS = List.of(10, 30, 60);
    private static final Set<String> TATNEFT_UIDS = Set.of(
            "88468f6c-c67a-4fb4-a006-53eed803883c", "efdb54d3-2f92-44da-b7a3-8849e96039f6");

    private LeadLagReport() {}

    public static void print(Path path, double feeBps, PrintStream out) throws IOException {
        print(path, feeBps, null, out);
    }

    public static void compareTatneftExecution(Path path, double feeBps, double legBudget, PrintStream out) throws IOException {
        if (!Double.isFinite(legBudget) || legBudget <= 0) {
            throw new IllegalArgumentException("Invalid TINVEST_MAX_LEG_RUB");
        }
        print(path, feeBps, legBudget, out);
    }

    private static void print(Path path, double feeBps, Double legBudget, PrintStream out) throws IOException {
        if (!Double.isFinite(feeBps) || feeBps < 0 || feeBps > 1000) {
            throw new IllegalArgumentException("Invalid TINVEST_FEE_BPS");
        }
        var reports = new LinkedHashMap<Pair, Summary>();
        for (Path session : sessions(path)) {
            var files = segments(session);
            if (files.isEmpty()) continue;
            var pair = pair(session, files.getFirst());
            if (pair == null || legBudget != null && !pair.isTatneft()) continue;
            var summary = reports.computeIfAbsent(pair, key -> new Summary(legBudget));
            var replay = new Replay(pair, summary, feeBps);
            long sequence = -1;
            for (Path file : files) {
                try (var reader = new Journal.Reader(file)) {
                    Journal.Frame frame;
                    while ((frame = reader.next()) != null) {
                        if (sequence >= 0 && frame.sequence() != sequence + 1) replay.reset();
                        replay.accept(frame);
                        sequence = frame.sequence();
                    }
                } catch (NoSuchFileException removedByRetention) {
                    replay.reset();
                    sequence = -1;
                }
            }
            replay.reset();
            summary.sessions++;
        }
        if (reports.isEmpty()) throw new IllegalArgumentException("No finalized paired journal segments under " + path);
        out.printf(Locale.ROOT, "Lead-lag replay | fee %.2f bps per order | entry delay 1 s | max book age 3 s%n", feeBps);
        out.println("Equal notional legs valued at bid/ask. Mean net is in bps of both legs combined.");
        reports.forEach((pair, summary) -> summary.print(pair, out));
    }

    private static List<Path> sessions(Path path) throws IOException {
        if (Files.isRegularFile(path.resolve(JournalRetentionService.CONFIGURATION)) || !segments(path).isEmpty()) {
            return List.of(path);
        }
        try (var children = Files.list(path)) {
            return children.filter(Files::isDirectory)
                    .filter(child -> child.getFileName().toString().matches("session-[0-9]+"))
                    .sorted().toList();
        }
    }

    static List<Path> segments(Path dir) throws IOException {
        try (var files = Files.list(dir)) {
            return files.filter(Files::isRegularFile).filter(file -> file.getFileName().toString().matches("\\d{12}\\.mdj"))
                    .sorted().toList();
        }
    }

    private static Pair pair(Path session, Path firstSegment) throws IOException {
        Path configuration = session.resolve(JournalRetentionService.CONFIGURATION);
        if (Files.isRegularFile(configuration)) return Pair.parse(Files.readString(configuration));
        try (var reader = new Journal.Reader(firstSegment)) {
            var frame = reader.next();
            return frame != null && frame.kind() == Journal.CONFIGURATION
                    ? Pair.parse(new String(frame.payload(), StandardCharsets.UTF_8)) : null;
        }
    }

    private record Pair(String first, String second) {
        static Pair parse(String configuration) {
            String[] fields = configuration.strip().split(" instrument_uid=", 2);
            if (fields.length < 2) return null;
            String[] uids = fields[1].split(",");
            if (uids.length < 2 || uids[0].equals(uids[1])) return null;
            return new Pair(uids[0], uids[1]);
        }

        int index(String uid) {
            return first.equals(uid) ? 0 : second.equals(uid) ? 1 : -1;
        }

        boolean isTatneft() {
            return TATNEFT_UIDS.contains(first) && TATNEFT_UIDS.contains(second);
        }
    }

    record Quote(long received, long exchange, double bid, double ask, long bidSize, long askSize, OrderBook book) {
        double mid() { return (bid + ask) / 2; }
        double depth() { return (bidSize + askSize) / 2.0; }

        boolean fresh(long time) {
            return received <= time && time - received <= MAX_AGE && Math.abs(time - exchange) <= MAX_AGE;
        }
    }

    private record Signal(int leader, int side, boolean confirmed) {}
    private record Entry(Quote follower, Quote leader) {}

    private static final class Replay {
        private final Pair pair;
        private final Summary summary;
        private final List<Trial> trials = new ArrayList<>();
        private final List<NavigableMap<Long, Quote>> history = List.of(new TreeMap<>(), new TreeMap<>());
        private final List<NavigableMap<Long, SecurityTradingStatus>> statuses = List.of(new TreeMap<>(), new TreeMap<>());

        Replay(Pair pair, Summary summary, double feeBps) {
            this.pair = pair;
            this.summary = summary;
            for (var window : summary.windows) {
                trials.add(new Trial(this, window, false, feeBps));
                trials.add(new Trial(this, window, true, feeBps));
            }
        }

        void accept(Journal.Frame frame) throws IOException {
            long time = frame.elapsedNanos();
            trials.forEach(trial -> trial.advanceBefore(time));
            if (frame.kind() == Journal.DISCONNECTED || frame.kind() == Journal.CONNECTING || frame.kind() == Journal.STOPPED) {
                reset();
            }
            if (frame.kind() != Journal.MARKET_DATA) return;
            var data = MarketDataResponse.parseFrom(frame.payload());
            if (summary.legBudget != null && data.hasTrade()) {
                var trade = data.getTrade();
                int index = pair.index(trade.getInstrumentUid());
                if (index >= 0 && trade.hasTime()) {
                    summary.trades[index]++;
                    long exchange = trade.getTime().getSeconds() * SECOND + trade.getTime().getNanos();
                    long exchangeOnTimeline = time - (nanos(frame.receivedAt()) - exchange);
                    if (trading(index, time)) {
                        trials.forEach(trial -> trial.onTrade(index, trade, exchangeOnTimeline, time));
                    }
                }
                return;
            }
            if (data.hasTradingStatus()) {
                var status = data.getTradingStatus();
                int index = pair.index(status.getInstrumentUid());
                if (index >= 0) {
                    var changes = statuses.get(index);
                    changes.put(time, status.getTradingStatus());
                    var anchor = changes.floorKey(time - LOOKBACK);
                    if (anchor != null) changes.headMap(anchor, false).clear();
                }
                return;
            }
            if (!data.hasOrderbook()) return;
            var book = data.getOrderbook();
            int index = pair.index(book.getInstrumentUid());
            if (index < 0) return;
            var bid = MarketState.bestBid(book);
            var ask = MarketState.bestAsk(book);
            if (!book.getIsConsistent() || !book.hasTime() || bid == null || ask == null || bid >= ask) {
                history.get(index).clear();
                return;
            }
            long exchange = book.getTime().getSeconds() * SECOND + book.getTime().getNanos();
            long exchangeOnTimeline = time - (nanos(frame.receivedAt()) - exchange);
            var quote = new Quote(time, exchangeOnTimeline, bid, ask, sizeAt(book.getBidsList(), bid), sizeAt(book.getAsksList(), ask), book);
            var series = history.get(index);
            series.put(time, quote);
            history.forEach(quotes -> quotes.headMap(time - LOOKBACK - MAX_AGE, false).clear());
            summary.books++;
            if (summary.legBudget != null) {
                var receivedAt = frame.receivedAt();
                if (summary.firstBook == null || receivedAt.isBefore(summary.firstBook)) summary.firstBook = receivedAt;
                if (summary.lastBook == null || receivedAt.isAfter(summary.lastBook)) summary.lastBook = receivedAt;
            }
            var signal = detect(index, quote);
            if (signal == null) return;
            if (signal.confirmed()) summary.confirmed++;
            else summary.control++;
            trials.forEach(trial -> trial.onSignal(signal, time));
        }

        private Signal detect(int leader, Quote now) {
            int follower = 1 - leader;
            long time = now.received();
            long reference = time - LOOKBACK;
            var old = asOf(leader, reference);
            var olderFollower = asOf(follower, reference);
            var recentFollower = asOf(follower, time);
            if (!ready(old, olderFollower, reference) || !ready(now, recentFollower, time)) return null;
            double change = now.mid() / old.mid() - 1;
            int side = change > 0 ? 1 : -1;
            if (Math.abs(change) < MIN_MOVE || side * (now.bid() - old.bid()) <= 0 ||
                    side * (now.ask() - old.ask()) <= 0 ||
                    side * (recentFollower.mid() / olderFollower.mid() - 1) >= Math.abs(change) / 2) return null;
            var preceding = history.get(leader).subMap(old.received(), false, time, false);
            if (preceding.size() < 2) {
                summary.insufficientFlow++;
                return null;
            }
            double flow = 0;
            double depth = 0;
            var previous = old;
            for (var quote : preceding.values()) {
                flow += orderFlow(previous, quote);
                depth += quote.depth();
                previous = quote;
            }
            return new Signal(leader, side, side * flow >= OFI_THRESHOLD * depth);
        }

        Quote asOf(int index, long time) {
            var entry = history.get(index).floorEntry(time);
            return entry == null ? null : entry.getValue();
        }

        boolean ready(Quote first, Quote second, long time) {
            return first != null && second != null && first.fresh(time) && second.fresh(time)
                    && Math.abs(first.received() - second.received()) <= MAX_SKEW
                    && trading(0, time) && trading(1, time);
        }

        private boolean trading(int index, long time) {
            var recorded = statuses.get(index).floorEntry(time);
            return recorded == null || recorded.getValue() == SecurityTradingStatus.SECURITY_TRADING_STATUS_NORMAL_TRADING;
        }

        void reset() {
            trials.forEach(Trial::reset);
            history.forEach(NavigableMap::clear);
            statuses.forEach(NavigableMap::clear);
        }
    }

    private static final class Trial {
        private final Replay replay;
        private final int seconds;
        private final boolean confirmed;
        private final double feeBps;
        private final Result result;
        private final PassivePairReplay.Comparison comparison;
        private Signal signal;
        private Entry entry;
        private PassivePairReplay passive;
        private long deadline;

        Trial(Replay replay, Window window, boolean confirmed, double feeBps) {
            this.replay = replay;
            seconds = window.seconds();
            this.confirmed = confirmed;
            this.feeBps = feeBps;
            result = confirmed ? window.confirmed() : window.control();
            comparison = result.comparison;
        }

        void onSignal(Signal received, long time) {
            if (received.confirmed() != confirmed) return;
            if (signal != null) {
                result.overlap++;
                return;
            }
            signal = received;
            deadline = time + SECOND;
        }

        void advanceBefore(long now) {
            while (signal != null && deadline < now) {
                var follower = replay.asOf(1 - signal.leader(), deadline);
                var leader = replay.asOf(signal.leader(), deadline);
                boolean ready = replay.ready(follower, leader, deadline);
                if (entry != null && passive != null) {
                    advancePassive(deadline);
                    passive.finish(ready ? follower : null, ready ? leader : null);
                }
                if (!ready) {
                    if (entry == null) result.staleEntry++;
                    else result.staleExit++;
                    clear();
                } else if (entry == null) {
                    entry = new Entry(follower, leader);
                    if (comparison != null) {
                        passive = PassivePairReplay.open(comparison, replay.summary.legBudget, feeBps,
                                deadline, signal.side(), follower, leader);
                    }
                    deadline += seconds * SECOND;
                } else {
                    int side = signal.side();
                    double net = (pnl(entry.follower(), follower, side) + pnl(entry.leader(), leader, -side)) / 2 - 2 * feeBps;
                    result.complete++;
                    if (side * (follower.mid() - entry.follower().mid()) > 0) result.correctDirection++;
                    if (net > 0) result.profitable++;
                    result.totalNet += net;
                    clear();
                }
            }
            if (passive != null) advancePassive(now);
        }

        private void advancePassive(long now) {
            long cutoff = passive.cutoff();
            if (cutoff < now && !passive.expired()) {
                passive.expire(liquidationQuote(1 - signal.leader(), cutoff), liquidationQuote(signal.leader(), cutoff));
            }
        }

        private Quote liquidationQuote(int index, long time) {
            var quote = replay.asOf(index, time);
            return quote != null && quote.fresh(time) && replay.trading(index, time) ? quote : null;
        }

        void onTrade(int index, Trade trade, long exchange, long received) {
            if (passive != null) passive.onTrade(index == signal.leader() ? 1 : 0, trade, exchange, received);
        }

        void reset() {
            if (signal != null) result.unfinished++;
            if (passive != null) passive.finish(null, null);
            clear();
        }

        private void clear() {
            signal = null;
            entry = null;
            passive = null;
        }
    }

    private record Window(int seconds, Result confirmed, Result control) {
        Window(int seconds, boolean compare) { this(seconds, new Result(compare), new Result(compare)); }
    }

    private static final class Result {
        final PassivePairReplay.Comparison comparison;
        int complete, staleEntry, staleExit, overlap, correctDirection, profitable, unfinished;
        double totalNet;

        Result(boolean compare) {
            comparison = compare ? new PassivePairReplay.Comparison() : null;
        }

        void print(PrintStream out, String group, int seconds) {
            String mean = complete == 0 ? "—" : String.format(Locale.ROOT, "%.2f", totalNet / complete);
            out.printf(Locale.ROOT, "%ds %-11s complete %d | direction %d | profitable %d | mean net %s bps "
                            + "| stale entry/exit %d/%d | overlap %d | unfinished %d%n",
                    seconds, group, complete, correctDirection, profitable, mean, staleEntry, staleExit, overlap, unfinished);
            if (comparison != null) comparison.print(out);
        }
    }

    private static final class Summary {
        final List<Window> windows;
        final Double legBudget;
        final long[] trades = new long[2];
        Instant firstBook, lastBook;
        long books, confirmed, control, insufficientFlow;
        int sessions;

        Summary(Double legBudget) {
            this.legBudget = legBudget;
            windows = HORIZONS.stream().map(seconds -> new Window(seconds, legBudget != null)).toList();
        }

        void print(Pair pair, PrintStream out) {
            out.printf("Pair %s / %s | sessions %d | books %d%n", pair.first(), pair.second(), sessions, books);
            if (legBudget != null) {
                out.printf(Locale.ROOT, "Books %s to %s | tape prints by instrument %d / %d | budget %.2f RUB per leg | 1 share per lot%n",
                        firstBook, lastBook, trades[0], trades[1], legBudget);
            }
            out.printf("Candidates with OFI confirmation %d | without %d | insufficient OFI observations %d%n",
                    confirmed, control, insufficientFlow);
            for (var window : windows) {
                window.confirmed().print(out, "confirmed", window.seconds());
                window.control().print(out, "control", window.seconds());
            }
        }
    }

    private static long sizeAt(List<Order> levels, double price) {
        return levels.stream().filter(level -> level.getQuantity() > 0 && MarketState.price(level.getPrice()) == price)
                .mapToLong(Order::getQuantity).sum();
    }

    private static double orderFlow(Quote previous, Quote current) {
        return (current.bid() >= previous.bid() ? current.bidSize() : 0)
                - (current.bid() <= previous.bid() ? previous.bidSize() : 0)
                - (current.ask() <= previous.ask() ? current.askSize() : 0)
                + (current.ask() >= previous.ask() ? previous.askSize() : 0);
    }

    private static double pnl(Quote entry, Quote exit, int side) {
        return 10_000 * (side > 0 ? exit.bid() - entry.ask() : entry.bid() - exit.ask()) / entry.mid();
    }

    private static long nanos(Instant time) {
        return time.getEpochSecond() * SECOND + time.getNano();
    }
}
