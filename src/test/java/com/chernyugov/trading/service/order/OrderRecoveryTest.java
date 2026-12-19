package com.chernyugov.trading.service.order;

import com.chernyugov.trading.entity.ExecutionMode;
import com.chernyugov.trading.entity.OrderEntity;
import com.chernyugov.trading.entity.OrderLeg;
import com.chernyugov.trading.entity.OrderSide;
import com.chernyugov.trading.entity.OrderStatus;
import com.chernyugov.trading.entity.PairTradePlan;
import com.chernyugov.trading.entity.PositionPhase;
import com.chernyugov.trading.service.marketdata.MarketCaptureService;
import com.chernyugov.trading.entity.MarketInstrument;
import com.chernyugov.trading.repository.OrderRepository;
import com.chernyugov.trading.service.strategy.PairTradingStrategy;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import ru.tinkoff.piapi.contract.v1.MarketDataResponse;
import ru.tinkoff.piapi.contract.v1.Order;
import ru.tinkoff.piapi.contract.v1.OrderBook;
import ru.tinkoff.piapi.contract.v1.Quotation;

import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

@Tag("postgres")
class OrderRecoveryTest {
    private static final String LONG = "00000000-0000-0000-0000-000000000001";
    private static final String SHORT = "00000000-0000-0000-0000-000000000002";
    @TempDir Path output;

    @Test
    @Timeout(45)
    void reconcilesAnAmbiguousShortAndClosesOnlyItsConfirmedFillAfterRestart() throws Exception {
        String url = System.getenv("TEST_POSTGRES_URL");
        assumeTrue(url != null && !url.isBlank(), "Set TEST_POSTGRES_URL to run PostgreSQL recovery tests");
        String username = System.getenv().getOrDefault("TEST_POSTGRES_USER", "postgres");
        String password = System.getenv().getOrDefault("TEST_POSTGRES_PASSWORD", "");
        var root = new JdbcTemplate(new DriverManagerDataSource(url, username, password));
        String schema = "terminal_test_" + UUID.randomUUID().toString().replace("-", "");
        root.execute("create schema " + schema);
        try {
            var database = new DriverManagerDataSource(url + (url.contains("?") ? "&" : "?")
                    + "currentSchema=" + schema, username, password);
            new ResourceDatabasePopulator(new ClassPathResource("db/terminal-schema.sql")).execute(database);
            // PostgreSQL advisory locks are shared across schemas in the same database.
            long testLock = UUID.randomUUID().getLeastSignificantBits();
            var beforeRestart = new OrderRepository(database, testLock);
            var plan = new PairTradePlan(new OrderLeg(LONG, "SBER", OrderSide.BUY, 5, new BigDecimal("100.10")),
                    new OrderLeg(SHORT, "SBERP", OrderSide.SELL, 5, new BigDecimal("100.00"), 10), true);
            var position = beforeRestart.create(ExecutionMode.SANDBOX, "test-account", plan);
            assertEquals(1, beforeRestart.attemptsToday());
            var ambiguous = beforeRestart.reserve(position.id(), plan.shortLeg(), true);
            assertEquals(OrderStatus.AWAITING_CONFIRMATION, ambiguous.status());

            var ready = new CountDownLatch(1);
            var gateway = new FakeBroker();
            try (var market = new MarketCaptureService(output, (directory, tickers, stopping, listener) -> {
                listener.prepared(Files.createTempDirectory(directory, "session-"), List.of(
                        new MarketInstrument(LONG, "SBER", 10, "rub", true), new MarketInstrument(SHORT, "SBERP", 10, "rub", true)));
                listener.connecting(1);
                listener.message(book(LONG), Instant.now());
                listener.message(book(SHORT), Instant.now());
                listener.connected();
                ready.countDown();
                while (!stopping.getAsBoolean()) {
                    listener.message(book(LONG), Instant.now());
                    listener.message(book(SHORT), Instant.now());
                    Thread.sleep(30);
                }
            })) {
                market.restore();
                assertTrue(ready.await(5, TimeUnit.SECONDS));
                var afterRestart = new OrderRepository(database, testLock);
                try (var service = new OrderService(ExecutionMode.SANDBOX, "test-account", market, afterRestart,
                        gateway, new PairTradingStrategy(10_000), 5)) {
                    service.advance();
                    assertTrue(gateway.submitted.isEmpty());
                    assertEquals(ambiguous.id(), gateway.lookedUp.id());
                    assertEquals(2, afterRestart.tickets(position.id()).getFirst().filled());

                    service.advance();
                    assertEquals(PositionPhase.CLOSING, afterRestart.active().phase());
                    service.advance();
                    assertEquals(1, gateway.submitted.size());
                    var close = gateway.submitted.getFirst();
                    assertEquals(SHORT, close.leg().uid());
                    assertEquals(OrderSide.BUY, close.leg().side());
                    assertEquals(2, close.leg().lots());
                    assertTrue(!close.entry());
                    service.advance();
                    assertNull(afterRestart.active());
                    assertNotNull(service.view().orders().getFirst().brokerId());
                    assertEquals(0, new BigDecimal("2002.00").compareTo(service.view().orders().getFirst().executedValue()));
                    assertEquals(1, service.view().report().pricedCount());
                    assertEquals(0, new BigDecimal("-2.00").compareTo(service.view().report().net()));

                    new JdbcTemplate(database).update("update terminal_order set lot_size = null where id = ?", ambiguous.id());
                    service.advance();
                    assertEquals(1, service.view().report().pairs().size());
                    assertEquals(0, service.view().report().pricedCount());
                    assertNull(service.view().report().net());
                }
            }
        } finally {
            root.execute("drop schema " + schema + " cascade");
        }
    }

    private static MarketDataResponse book(String uid) {
        var bid = Order.newBuilder().setPrice(Quotation.newBuilder().setUnits(100)).setQuantity(50);
        var ask = Order.newBuilder().setPrice(Quotation.newBuilder().setUnits(100).setNano(100_000_000)).setQuantity(50);
        return MarketDataResponse.newBuilder().setOrderbook(OrderBook.newBuilder().setInstrumentUid(uid).setIsConsistent(true)
                .addBids(bid).addAsks(ask)).build();
    }

    private static final class FakeBroker implements OrderGateway {
        private final List<OrderEntity> submitted = new ArrayList<>();
        private OrderEntity lookedUp;

        @Override public boolean canOpen(PairTradePlan plan) { return true; }
        @Override public boolean matchesExposure(PairTradePlan plan, long longSecurities, long shortSecurities) {
            return longSecurities == 0 && shortSecurities == (submitted.isEmpty() ? -20 : 0);
        }
        @Override public BrokerOrderExecution submit(OrderEntity ticket) {
            submitted.add(ticket);
            return new BrokerOrderExecution(OrderStatus.FILLED, ticket.leg().lots(), "closed", ticket.leg().limit(), BigDecimal.ZERO);
        }
        @Override public BrokerOrderExecution status(OrderEntity ticket) {
            lookedUp = ticket;
            return new BrokerOrderExecution(OrderStatus.CANCELLED, 2, "short-partial", new BigDecimal("100.00"), BigDecimal.ZERO);
        }
        @Override public void cancel(OrderEntity ticket) {}
        @Override public void close() {}
    }
}
