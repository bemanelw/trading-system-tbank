package com.chernyugov.trading.config;

import com.chernyugov.trading.entity.ExecutionMode;
import com.chernyugov.trading.service.marketdata.MarketCaptureService;
import com.chernyugov.trading.service.journal.JournalRetentionService;
import com.chernyugov.trading.service.marketdata.MarketDataService;
import com.chernyugov.trading.repository.OrderRepository;
import com.chernyugov.trading.service.order.OrderService;
import com.chernyugov.trading.service.tbank.TinkoffOrderGateway;
import com.chernyugov.trading.service.strategy.PairTradingStrategy;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.springframework.boot.ApplicationRunner;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Locale;

@Configuration(proxyBeanMethods = false)
class TerminalConfiguration {
    @Value("${terminal.demo:false}")
    private boolean demo;
    private static final Path OUTPUT = Path.of("market-data");

    @Bean
    JournalRetentionService journalRetention() throws IOException {
        long mib = Long.parseLong(LocalSettings.value("MARKET_DATA_MAX_MIB", "3072"));
        long days = Long.parseLong(LocalSettings.value("MARKET_DATA_RETENTION_DAYS", "7"));
        return new JournalRetentionService(OUTPUT.resolve("rolling"), Duration.ofDays(days), Math.multiplyExact(mib, 1024L * 1024));
    }

    @Bean
    MarketDataService marketDataService() {
        return new MarketDataService();
    }

    @Bean
    MarketCaptureService marketCaptureService(MarketDataService source, JournalRetentionService retention) throws IOException {
        return new MarketCaptureService(OUTPUT,
                (output, instruments, stopping, listener) -> source.record(output, instruments, stopping, listener, retention),
                (output, instruments, stopping, listener) -> source.recordStockFutures(output, instruments, stopping, listener, retention),
                retention, feeBps(), futuresBudget());
    }

    @Bean
    OrderService orderService(MarketCaptureService market) throws IOException {
        ExecutionMode mode = executionMode();
        if (mode == ExecutionMode.PAPER) {
            return new OrderService(mode, "", market, null, null, null, 0);
        }
        if (mode == ExecutionMode.LIVE && !"true".equalsIgnoreCase(LocalSettings.value("TINVEST_ENABLE_LIVE", "false"))) {
            throw new IllegalArgumentException("Режим LIVE требует явного TINVEST_ENABLE_LIVE=true");
        }
        String account = LocalSettings.required("TINVEST_ACCOUNT_ID");
        String token = LocalSettings.required("TINVEST_TRADING_TOKEN");
        String feeBps = mode == ExecutionMode.LIVE ? LocalSettings.required("TINVEST_FEE_BPS")
                : LocalSettings.value("TINVEST_FEE_BPS", "5");
        var strategy = new PairTradingStrategy(budget(), Double.parseDouble(feeBps));
        int entries = Integer.parseInt(LocalSettings.value("TINVEST_MAX_DAILY_ENTRIES", "5"));
        if (entries < 1) {
            throw new IllegalArgumentException("TINVEST_MAX_DAILY_ENTRIES должен быть больше нуля");
        }
        var config = new HikariConfig();
        config.setJdbcUrl(LocalSettings.value("POSTGRES_URL", "jdbc:postgresql://localhost:5432/postgres"));
        config.setUsername(LocalSettings.value("POSTGRES_USER", "postgres"));
        config.setPassword(LocalSettings.value("POSTGRES_PASSWORD", ""));
        config.setPoolName("terminal-orders");
        config.setMaximumPoolSize(4);
        config.setConnectionTimeout(3000);
        var source = new HikariDataSource(config);
        try {
            new ResourceDatabasePopulator(new ClassPathResource("db/terminal-schema.sql")).execute(source);
            return new OrderService(mode, account, market, new OrderRepository(source),
                    new TinkoffOrderGateway(mode, account, token), strategy, entries, Double.parseDouble(feeBps));
        } catch (RuntimeException e) {
            source.close();
            throw e;
        }
    }

    private ExecutionMode executionMode() throws IOException {
        return demo ? ExecutionMode.PAPER :
                ExecutionMode.valueOf(LocalSettings.value("TINVEST_EXECUTION_MODE", "PAPER").toUpperCase(Locale.ROOT));
    }

    private double futuresBudget() throws IOException {
        double base = budget();
        return executionMode() == ExecutionMode.SANDBOX
                ? Double.parseDouble(LocalSettings.value("TINVEST_SANDBOX_FUTURES_MAX_LEG_RUB", Double.toString(base)))
                : base;
    }

    private static double budget() throws IOException {
        return Double.parseDouble(LocalSettings.value("TINVEST_MAX_LEG_RUB", "10000"));
    }

    private static double feeBps() throws IOException {
        return Double.parseDouble(LocalSettings.value("TINVEST_FEE_BPS", "5"));
    }

    @Bean
    ApplicationRunner restoreMarketCapture(MarketCaptureService capture) {
        return args -> {
            if (!demo) capture.restore();
        };
    }
}
