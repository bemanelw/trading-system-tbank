package com.chernyugov.trading.cli;

import com.chernyugov.trading.config.LocalSettings;
import com.chernyugov.trading.entity.MarketInstrument;
import com.chernyugov.trading.service.journal.LeadLagReport;
import com.chernyugov.trading.service.journal.StockFutureReplay;
import com.chernyugov.trading.service.journal.MarketJournalReport;
import com.chernyugov.trading.service.marketdata.MarketCaptureListener;
import com.chernyugov.trading.service.marketdata.MarketDataService;

import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

public final class TerminalCommand {
    public static final String USAGE = "Usage: serve [port] | watch [port] | demo [port] | record <output-directory> <tickers...> "
            + "| report <session-directory> | lead-lag <session-or-rolling-directory> "
            + "| lead-lag-passive <session-or-rolling-directory> | basis-report <session-directory> [leg-limit-rub]";

    private TerminalCommand() {}

    public static boolean supports(String command) {
        return "record".equals(command) || "report".equals(command) || "lead-lag".equals(command)
                || "lead-lag-passive".equals(command) || "basis-report".equals(command);
    }

    public static void run(String[] args) throws Exception {
        if (args.length >= 2 && args.length <= 3 && args[0].equals("basis-report")) {
            double fee = Double.parseDouble(LocalSettings.value("TINVEST_FEE_BPS", "5"));
            double limit = Double.parseDouble(args.length == 3 ? args[2] :
                    LocalSettings.value("TINVEST_SANDBOX_FUTURES_MAX_LEG_RUB",
                            LocalSettings.value("TINVEST_MAX_LEG_RUB", "10000")));
            StockFutureReplay.report(Path.of(args[1]), fee, limit, System.out);
            return;
        }
        if (args.length == 2 && args[0].equals("report")) {
            MarketJournalReport.print(Path.of(args[1]), System.out);
            return;
        }
        if (args.length >= 3 && args[0].equals("record")) {
            record(Path.of(args[1]), Arrays.asList(args).subList(2, args.length));
            return;
        }
        if (args.length == 2 && args[0].equals("lead-lag")) {
            double feeBps = Double.parseDouble(LocalSettings.value("TINVEST_FEE_BPS", "5"));
            LeadLagReport.print(Path.of(args[1]), feeBps, System.out);
            return;
        }
        if (args.length == 2 && args[0].equals("lead-lag-passive")) {
            double feeBps = Double.parseDouble(LocalSettings.value("TINVEST_FEE_BPS", "5"));
            double budget = Double.parseDouble(LocalSettings.value("TINVEST_MAX_LEG_RUB", "10000"));
            LeadLagReport.compareTatneftExecution(Path.of(args[1]), feeBps, budget, System.out);
            return;
        }
        throw new IllegalArgumentException(USAGE);
    }

    private static void record(Path output, List<String> instruments) throws Exception {
        var stopping = new AtomicBoolean();
        var finished = new CountDownLatch(1);
        var shutdown = new Thread(() -> {
            stopping.set(true);
            try {
                if (!finished.await(20, TimeUnit.SECONDS)) {
                    System.err.println("Journal shutdown timed out. Check the partial segment under " + output.toAbsolutePath());
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }, "market-data-shutdown");
        Runtime.getRuntime().addShutdownHook(shutdown);
        try {
            new MarketDataService().record(output, instruments, stopping::get, new MarketCaptureListener() {
                @Override
                public void prepared(Path directory, List<MarketInstrument> resolved) {
                    resolved.forEach(instrument -> System.out.printf("%s %s%n", instrument.ticker(), instrument.uid()));
                    System.out.println("Recording market data to " + directory);
                }
            }, null);
        } finally {
            finished.countDown();
            if (!stopping.get()) {
                Runtime.getRuntime().removeShutdownHook(shutdown);
            }
        }
    }
}
