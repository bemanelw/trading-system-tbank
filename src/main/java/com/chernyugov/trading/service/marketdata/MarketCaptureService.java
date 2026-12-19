package com.chernyugov.trading.service.marketdata;

import com.chernyugov.trading.dto.MarketSessionDto;
import com.chernyugov.trading.entity.MarketInstrument;
import com.chernyugov.trading.service.journal.JournalRetentionService;
import com.chernyugov.trading.service.screener.PairScreenerService;
import com.chernyugov.trading.service.screener.StockFutureScreenerService;
import com.chernyugov.trading.service.strategy.PaperTradingService;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import ru.tinkoff.piapi.contract.v1.MarketDataResponse;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;
import static java.nio.file.StandardCopyOption.REPLACE_EXISTING;

public final class MarketCaptureService implements AutoCloseable {
    @FunctionalInterface
    public interface Capture {
        void run(Path output, List<String> instruments, BooleanSupplier stopping,
                 MarketCaptureListener listener) throws Exception;
    }

    public record TradingInput(MarketState market, PairScreenerService.Assessment assessment, boolean connected,
                               boolean stockFutures, List<StockFutureScreenerService.Assessment> futures) {}
    private record Settings(List<String> instruments, boolean captureOnStartup, boolean stockFutures) {}
    private enum Phase { STOPPED, STARTING, CONNECTING, LIVE, RECONNECTING, STOPPING, FAILED }

    private final Path output;
    private final Path settingsFile;
    private final Capture capture;
    private final Capture futuresCapture;
    private final double feeBps;
    private final double budget;
    private final JournalRetentionService retention;
    private final ScheduledExecutorService sampler;
    private volatile Settings settings;
    private volatile CaptureRun current;
    private boolean closed;

    public MarketCaptureService(Path output, Capture capture) throws IOException {
        this(output, capture, null);
    }

    public MarketCaptureService(Path output, Capture capture, JournalRetentionService retention) throws IOException {
        this(output, capture, null, retention, 5, 10_000);
    }

    public MarketCaptureService(Path output, Capture capture, Capture futuresCapture, JournalRetentionService retention,
                                double feeBps, double budget) throws IOException {
        this.output = output.toAbsolutePath().normalize();
        this.capture = capture;
        this.futuresCapture = futuresCapture;
        this.feeBps = feeBps;
        this.budget = budget;
        if (!Double.isFinite(feeBps) || feeBps < 0 || !Double.isFinite(budget) || budget <= 0) {
            throw new IllegalArgumentException("Проверьте TINVEST_FEE_BPS и TINVEST_MAX_LEG_RUB");
        }
        this.retention = retention;
        Files.createDirectories(this.output);
        settingsFile = this.output.resolve("settings.properties");
        settings = loadSettings();
        sampler = Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().daemon().name("paper-bot").factory());
        sampler.scheduleWithFixedDelay(this::tick, 0, 1, TimeUnit.SECONDS);
    }

    public synchronized void restore() {
        if (settings.captureOnStartup && current == null) {
            launch(settings);
        }
    }

    public synchronized void start(List<String> instruments) throws IOException {
        start(instruments, false);
    }

    public synchronized void start(List<String> instruments, boolean stockFutures) throws IOException {
        requireStopped();
        save(new Settings(validate(instruments, stockFutures), true, stockFutures));
        launch(settings);
    }

    public synchronized void configurePair(List<String> instruments) throws IOException {
        configurePair(instruments, false);
    }

    public synchronized void configurePair(List<String> instruments, boolean stockFutures) throws IOException {
        requireStopped();
        if (!stockFutures && instruments.size() != 2) {
            throw new IllegalArgumentException("Выберите два инструмента");
        }
        var validated = validate(instruments, stockFutures);
        boolean pairChanged = !settings.instruments.equals(validated) || settings.stockFutures != stockFutures;
        save(new Settings(validated, false, stockFutures));
        if (pairChanged) {
            current = null;
        }
    }

    private List<String> validate(List<String> instruments, boolean stockFutures) {
        if (stockFutures && futuresCapture == null) {
            throw new IllegalStateException("Поток фьючерсов не настроен");
        }
        return stockFutures ? MarketDataService.validateStockFutures(instruments)
                : MarketDataService.validateInstruments(instruments);
    }

    private void requireStopped() {
        if (closed) {
            throw new IllegalStateException("Приложение завершает работу");
        }
        if (current != null && current.worker.isAlive()) {
            throw new IllegalStateException("Сначала остановите текущую запись");
        }
    }

    private void launch(Settings validated) {
        var run = new CaptureRun(validated);
        current = run;
        run.worker.start();
    }

    public synchronized void stop() throws IOException {
        save(new Settings(settings.instruments, false, settings.stockFutures));
        if (current != null && current.worker.isAlive()) {
            current.requestStop();
        }
    }

    public synchronized void paper(boolean enable) {
        var run = current;
        if (run == null || run.stopping.get() || !run.worker.isAlive()) {
            throw new IllegalStateException("Для симуляции сначала запустите рыночный поток");
        }
        if (run.stockFutures) {
            throw new IllegalStateException("Режим симуляции старой пары доступен только для двух акций");
        }
        if (enable && (run.market == null || run.market.instruments().size() < 2)) {
            throw new IllegalStateException("Для симуляции нужны как минимум два инструмента в потоке");
        }
        run.paper.enable(enable);
    }

    public MarketSessionDto view(String selected) {
        Instant now = Instant.now();
        var run = current;
        if (run == null) {
            return new MarketSessionDto("STOPPED", "Запись остановлена", null, false, 0, settings.instruments, 0,
                    null, now.toString(), List.of(), null, null, settings.stockFutures, List.of());
        }
        var market = run.market;
        var last = market == null ? null : market.lastReceivedAt();
        return new MarketSessionDto(run.phase.name(), run.note, run.directory == null ? null : output.relativize(run.directory).toString(),
                run.worker.isAlive(), run.connection, settings.instruments, market == null ? 0 : market.messages(),
                last == null ? null : last.toString(), now.toString(), market == null ? List.of() : market.summaries(now),
                market == null ? null : market.details(selected), run.stockFutures ? null : run.paper.view(),
                run.stockFutures, run.phase == Phase.LIVE && !run.stopping.get()
                        ? run.futures.stream().map(StockFutureScreenerService.Assessment::row).toList() : List.of());
    }

    public TradingInput tradingInput() {
        var run = current;
        return run == null ? new TradingInput(null, null, false, settings.stockFutures, List.of()) :
                new TradingInput(run.market, run.screener.latest(), run.phase == Phase.LIVE && !run.stopping.get(),
                        run.stockFutures, run.futures);
    }

    @Scheduled(fixedDelay = 60_000)
    public void prune() {
        if (retention != null) {
            var run = current;
            try {
                retention.prune(run != null && run.worker.isAlive() ? run.directory : null);
            } catch (IOException e) {
                LoggerFactory.getLogger(MarketCaptureService.class).warn("Journal retention failed: {}", e.getClass().getSimpleName());
            }
        }
    }

    private void tick() {
        var run = current;
        if (run != null && run.worker.isAlive() && !run.stopping.get()) {
            var now = Instant.now();
            var market = run.market;
            if (run.stockFutures) {
                if (market != null) {
                    run.futures = run.stockScreener.evaluate(market, run.connection, run.phase == Phase.LIVE, now);
                }
                return;
            }
            var observation = run.screener.evaluate(market, run.connection, run.phase == Phase.LIVE, now);
            run.paper.tick(market, observation, now);
        }
    }

    private Settings loadSettings() throws IOException {
        if (!Files.exists(settingsFile)) {
            boolean stockFutures = futuresCapture != null;
            return new Settings(stockFutures ? List.of("SBER", "GAZP", "LKOH", "TATN", "ROSN", "NVTK",
                    "GMKN", "YDEX", "SNGS", "CHMF", "NLMK", "VTBR") : List.of("SBER", "SBERP"),
                    true, stockFutures);
        }
        var properties = new Properties();
        try (var reader = Files.newBufferedReader(settingsFile)) {
            properties.load(reader);
        }
        boolean stockFutures = Boolean.parseBoolean(properties.getProperty("stockFutures", "false"));
        var instruments = validate(List.of(properties.getProperty("instruments", "SBER,SBERP").split(",")), stockFutures);
        return new Settings(instruments, Boolean.parseBoolean(properties.getProperty("captureOnStartup", "true")), stockFutures);
    }

    private void save(Settings updated) throws IOException {
        var properties = new Properties();
        properties.setProperty("instruments", String.join(",", updated.instruments));
        properties.setProperty("captureOnStartup", Boolean.toString(updated.captureOnStartup));
        properties.setProperty("stockFutures", Boolean.toString(updated.stockFutures));
        Path temporary = Files.createTempFile(output, "settings-", ".tmp");
        try {
            try (var writer = Files.newBufferedWriter(temporary)) {
                properties.store(writer, "Market workspace");
            }
            try {
                Files.move(temporary, settingsFile, ATOMIC_MOVE, REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temporary, settingsFile, REPLACE_EXISTING);
            }
            settings = updated;
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    @Override
    public void close() throws InterruptedException {
        CaptureRun run;
        synchronized (this) {
            if (closed) {
                return;
            }
            closed = true;
            sampler.shutdownNow();
            run = current;
            if (run != null && run.worker.isAlive()) {
                run.requestStop();
            }
        }
        if (run != null) {
            run.worker.join(25_000);
        }
    }

    private final class CaptureRun implements MarketCaptureListener {
        private final AtomicBoolean stopping = new AtomicBoolean();
        private final PairScreenerService screener = new PairScreenerService();
        private final PaperTradingService paper = new PaperTradingService();
        private final StockFutureScreenerService stockScreener = new StockFutureScreenerService(feeBps, budget);
        private final boolean stockFutures;
        private volatile List<StockFutureScreenerService.Assessment> futures = List.of();
        private final Thread worker;
        private volatile MarketState market;
        private volatile Phase phase = Phase.STARTING;
        private volatile String note = "Загрузка инструментов";
        private volatile Path directory;
        private volatile long connection;

        private CaptureRun(Settings configured) {
            stockFutures = configured.stockFutures;
            worker = Thread.ofVirtual().name("market-capture").unstarted(() -> {
                try {
                    (stockFutures ? futuresCapture : capture).run(output, configured.instruments, stopping::get, this);
                    update(Phase.STOPPED, "Запись остановлена");
                } catch (Exception e) {
                    Throwable cause = e instanceof java.util.concurrent.CompletionException && e.getCause() != null
                            ? e.getCause() : e;
                    update(Phase.FAILED, cause.getMessage() == null ? cause.getClass().getSimpleName() : cause.getMessage());
                } finally {
                    paper.stop(Instant.now());
                }
            });
        }

        private synchronized void requestStop() {
            if (phase == Phase.STOPPED || phase == Phase.FAILED) {
                return;
            }
            stopping.set(true);
            update(Phase.STOPPING, "Завершение записи на диск");
        }

        private synchronized void update(Phase next, String details) {
            if (!stopping.get() || next == Phase.STOPPING || next == Phase.STOPPED || next == Phase.FAILED) {
                note = details;
                phase = next;
            }
        }

        @Override
        public void prepared(Path directory, List<MarketInstrument> instruments) {
            this.directory = directory;
            market = new MarketState(instruments);
        }

        @Override
        public void connecting(long id) {
            market.clearQuotes();
            futures = List.of();
            connection = id;
            update(Phase.CONNECTING, "Ожидание подтверждения подписок");
        }

        @Override
        public void connected() {
            update(Phase.LIVE, "Подписки подтверждены");
        }

        @Override
        public void disconnected(String reason) {
            update(Phase.RECONNECTING, "Переподключение · " + reason);
        }

        @Override
        public void message(MarketDataResponse message, Instant receivedAt) {
            market.accept(message, receivedAt);
        }
    }
}
