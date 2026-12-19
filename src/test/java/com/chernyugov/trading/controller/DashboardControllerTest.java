package com.chernyugov.trading.controller;

import com.chernyugov.trading.controller.filter.DashboardRequestFilter;
import com.chernyugov.trading.entity.ExecutionMode;
import com.chernyugov.trading.entity.FutureContract;
import com.chernyugov.trading.entity.MarketInstrument;
import com.chernyugov.trading.service.dashboard.DashboardService;
import com.chernyugov.trading.service.marketdata.MarketCaptureService;
import com.chernyugov.trading.service.marketdata.MarketState;
import com.chernyugov.trading.service.order.OrderService;
import com.chernyugov.trading.service.journal.Journal;
import com.chernyugov.trading.service.screener.PairScreenerService;
import com.chernyugov.trading.service.strategy.PaperTradingService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.protobuf.Timestamp;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.context.WebServerApplicationContext;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import ru.tinkoff.piapi.contract.v1.MarketDataResponse;
import ru.tinkoff.piapi.contract.v1.Order;
import ru.tinkoff.piapi.contract.v1.OrderBook;
import ru.tinkoff.piapi.contract.v1.Quotation;
import ru.tinkoff.piapi.contract.v1.Trade;

import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DashboardControllerTest {
    private static final String A = "00000000-0000-0000-0000-000000000001";
    private static final String B = "00000000-0000-0000-0000-000000000002";
    private static final List<MarketInstrument> PAIR = List.of(
            new MarketInstrument(A, "SBER", 1, "rub"),
            new MarketInstrument(B, "SBERP", 1, "rub")
    );
    private static final ObjectMapper JSON = new ObjectMapper();

    @TempDir
    Path output;

    @Test
    @Timeout(20)
    void showsTheSameMessagesItRecordsAndControlsTheSession() throws Exception {
        Files.writeString(output.resolve("settings.properties"), "instruments=SBER,SBERP\ncaptureOnStartup=false\n");
        MarketCaptureService.Capture synthetic = (directory, symbols, stopping, listener) -> {
            var session = Files.createTempDirectory(directory, "session-");
            listener.prepared(session, PAIR);
            listener.connecting(1);
            try (var writer = new Journal(session, 128, 4096)) {
                writer.mark(1, Journal.CONNECTING, "test");
                var trade = MarketDataResponse.newBuilder().setTrade(Trade.newBuilder()
                        .setInstrumentUid(B).setPrice(quotation(101)).setQuantity(7)).build();
                for (var message : List.of(book(A, 100), book(B, 101), trade)) {
                    var time = Journal.Time.now();
                    writer.marketData(1, time, message);
                    listener.message(message, time.utc());
                }
                listener.connected();
                while (!stopping.getAsBoolean()) {
                    Thread.sleep(10);
                }
                writer.markStopped("shutdown");
            }
        };
        MarketCaptureService.Capture stockFutures = (directory, symbols, stopping, listener) -> {
            assertEquals(List.of("SBER", "SBERP"), symbols);
            var lastTrade = Instant.now().plus(Duration.ofDays(5));
            listener.prepared(Files.createTempDirectory(directory, "session-"), List.of(PAIR.get(0), PAIR.get(1),
                    future(A, "fake-sr", "SRH7", lastTrade), future(B, "fake-sp", "SPH7", lastTrade)));
            listener.connecting(1);
            listener.connected();
            while (!stopping.getAsBoolean()) {
                var now = Instant.now();
                for (var message : List.of(book(A, 100, now), book(B, 101, now),
                        book("fake-sr", 1005, now), book("fake-sp", 1015, now))) {
                    listener.message(message, now);
                }
                Thread.sleep(100);
            }
        };
        try (var workspace = new MarketCaptureService(output, synthetic, stockFutures, null, 5, 15_000);
             var orders = new OrderService(ExecutionMode.PAPER, "", workspace, null, null, null, 0);
             var app = new SpringApplicationBuilder(WebFixture.class)
                     .properties("server.port=0", "server.address=127.0.0.1", "spring.main.banner-mode=off")
                     .initializers(context -> {
                         context.getBeanFactory().registerSingleton("marketCaptureService", workspace);
                         context.getBeanFactory().registerSingleton("orderService", orders);
                     }).run();
             var client = HttpClient.newHttpClient()) {
            String url = "http://127.0.0.1:" + ((WebServerApplicationContext) app).getWebServer().getPort();
            var page = client.send(request(url, "/").GET().build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, page.statusCode());
            assertTrue(page.body().contains("Рыночный терминал"));
            assertTrue(page.body().contains("basis-table"));
            assertFalse(page.body().contains("Воспроизвести"));
            assertFalse(page.body().contains("id=\"budget\""));
            assertTrue(page.body().contains("id=\"preferences\""));
            assertTrue(page.body().contains("id=\"pair-inspector\""));
            assertTrue(page.body().contains("role=\"switch\" id=\"toggle-execution\""));
            assertFalse(page.body().contains("scan-stats"));
            var alias = client.send(request(url, "/rebalance.html").GET().build(), HttpResponse.BodyHandlers.ofString());
            assertTrue(alias.body().contains("Скринер IMOEX"));
            assertFalse(alias.body().contains("toggle-execution"));
            var pairs = client.send(request(url, "/pairs.html").GET().build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(page.body(), pairs.body());
            var replay = client.send(request(url, "/history.html").GET().build(), HttpResponse.BodyHandlers.ofString());
            assertTrue(replay.body().contains("Воспроизвести"));
            assertFalse(replay.body().contains("toggle-execution"));
            var tradingStatus = client.send(request(url, "/api/trading/status").GET().build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, tradingStatus.statusCode());
            assertTrue(tradingStatus.body().contains("\"armed\":false"));
            var marketConfig = client.send(request(url, "/api/capture/configured").GET().build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, marketConfig.statusCode());
            assertTrue(marketConfig.body().equals("true") || marketConfig.body().equals("false"));
            assertEquals("nosniff", page.headers().firstValue("X-Content-Type-Options").orElseThrow());
            assertEquals("STOPPED", state(client, url).path("phase").asText());
            assertEquals("PAPER", state(client, url).path("execution").path("mode").asText());

            var configured = send(client, url, "/api/capture/instruments", "{\"instruments\":[\"sberp\",\"sber\"]}");
            assertEquals("STOPPED", configured.path("phase").asText());
            assertEquals("SBERP", configured.path("configured").get(0).asText());
            var settings = Files.readString(output.resolve("settings.properties"));
            assertTrue(settings.contains("instruments=SBERP,SBER"));
            assertTrue(settings.contains("captureOnStartup=false"));

            var rejected = client.send(request(url, "/api/capture/start").header("Origin", "https://example.org")
                    .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString("{}")).build(),
                    HttpResponse.BodyHandlers.discarding());
            assertEquals(403, rejected.statusCode());
            var tooLarge = client.send(request(url, "/api/capture/start").header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(" ".repeat(8193))).build(), HttpResponse.BodyHandlers.discarding());
            assertEquals(413, tooLarge.statusCode());
            send(client, url, "/api/capture/start", "{\"instruments\":[\"SBER\",\"SBERP\"]}");
            awaitPhase(client, url, "LIVE");
            var swapWhileLive = client.send(request(url, "/api/capture/instruments").header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString("{\"instruments\":[\"SBERP\",\"SBER\"]}")).build(),
                    HttpResponse.BodyHandlers.discarding());
            assertEquals(409, swapWhileLive.statusCode());
            var streaming = client.send(request(url, "/api/events?uid=" + B).GET().build(), HttpResponse.BodyHandlers.ofLines());
            assertEquals(200, streaming.statusCode());
            JsonNode snapshot;
            try (var lines = streaming.body()) {
                snapshot = JSON.readTree(lines.findFirst().orElseThrow().substring("data:".length()).stripLeading());
            }
            assertEquals(3, snapshot.path("messages").asLong());
            assertEquals("SBERP", snapshot.path("selected").path("ticker").asText());
            assertEquals(7, snapshot.path("selected").path("trades").get(0).path("lots").asLong());
            assertEquals(1, snapshot.path("selected").path("bids").size());
            var enabled = send(client, url, "/api/paper?uid=" + B, "{\"enabled\":true}");
            assertTrue(enabled.path("paper").path("enabled").asBoolean());
            assertEquals("SBERP", enabled.path("selected").path("ticker").asText());
            assertFalse(send(client, url, "/api/paper", "{\"enabled\":false}").path("paper").path("enabled").asBoolean());
            send(client, url, "/api/capture/stop", "{}");
            awaitPhase(client, url, "STOPPED");
            assertTrue(Files.readString(output.resolve("settings.properties")).contains("captureOnStartup=false"));
            try (var files = Files.list(output.resolve(snapshot.path("session").asText()))) {
                assertTrue(files.anyMatch(file -> file.toString().endsWith(".mdj")));
            }
            String selection = "{\"instruments\":[\"sber\",\"sberp\"],\"stockFutures\":true}";
            var configuredFutures = send(client, url, "/api/capture/instruments", selection);
            assertTrue(configuredFutures.path("stockFutures").asBoolean());
            send(client, url, "/api/capture/start", selection);
            awaitPhase(client, url, "LIVE");
            JsonNode futuresRows = state(client, url).path("stockFutureSignals");
            for (int i = 0; i < 80 && futuresRows.isEmpty(); i++) {
                Thread.sleep(25);
                futuresRows = state(client, url).path("stockFutureSignals");
            }
            assertEquals(2, futuresRows.size());
            assertEquals("SRH7", futuresRows.get(0).path("future").asText());
            assertEquals("SPH7", futuresRows.get(1).path("future").asText());
            assertFalse(futuresRows.get(0).path("signal").asBoolean());
            send(client, url, "/api/capture/stop", "{}");
        }
    }

    private static MarketInstrument future(String share, String uid, String ticker, Instant lastTrade) {
        return new MarketInstrument(uid, ticker, 1, "rub", true,
                new FutureContract(share, 10, BigDecimal.ONE, BigDecimal.valueOf(200), lastTrade));
    }

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration(exclude = DataSourceAutoConfiguration.class)
    @Import({DashboardController.class, MarketDataController.class, OrderController.class, ApiExceptionHandler.class,
            DashboardRequestFilter.class, DashboardService.class, TerminalPageController.class})
    static class WebFixture {}

    @Test
    void entersAndExitsVirtualPairAtTheBookAfterWarmup() {
        var market = new MarketState(PAIR);
        var bot = new PaperTradingService();
        var screener = new PairScreenerService();
        bot.enable(true);
        var start = Instant.parse("2026-01-01T10:00:00Z");
        for (int i = 0; i < 60; i++) {
            tick(bot, screener, market, start.plusSeconds(i), i % 2 == 0 ? 99.98 : 100.02);
        }
        assertNull(bot.view().position());
        tick(bot, screener, market, start.plusSeconds(60), 104);
        var position = bot.view().position();
        assertNotNull(position);
        assertEquals("SBERP", position.longTicker());
        assertEquals("SBER", position.shortTicker());
        tick(bot, screener, market, start.plusSeconds(61), 100);
        assertNull(bot.view().position());
        assertTrue(bot.view().realizedPnl() > 0);
        assertEquals(2, bot.view().actions().size());
    }

    private static void tick(PaperTradingService bot, PairScreenerService screener, MarketState market, Instant time, double price) {
        market.accept(book(A, price, time), time);
        market.accept(book(B, 100, time), time);
        bot.tick(market, screener.evaluate(market, 1, true, time), time);
    }

    private static MarketDataResponse book(String uid, double mid) {
        return book(uid, mid, Instant.now());
    }

    private static MarketDataResponse book(String uid, double mid, Instant time) {
        return MarketDataResponse.newBuilder().setOrderbook(OrderBook.newBuilder().setInstrumentUid(uid).setIsConsistent(true)
                .setTime(Timestamp.newBuilder().setSeconds(time.getEpochSecond()).setNanos(time.getNano()))
                .addBids(Order.newBuilder().setPrice(quotation(mid - 0.01)).setQuantity(1000))
                .addAsks(Order.newBuilder().setPrice(quotation(mid + 0.01)).setQuantity(1000))).build();
    }

    private static Quotation quotation(double price) {
        long nanos = Math.round(price * 1_000_000_000);
        return Quotation.newBuilder().setUnits(nanos / 1_000_000_000).setNano((int) (nanos % 1_000_000_000)).build();
    }

    private static HttpRequest.Builder request(String url, String path) {
        return HttpRequest.newBuilder(URI.create(url + path)).timeout(Duration.ofSeconds(3));
    }

    private static JsonNode state(HttpClient client, String url) throws Exception {
        var response = client.send(request(url, "/api/state").GET().build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode());
        return JSON.readTree(response.body());
    }

    private static void awaitPhase(HttpClient client, String url, String expected) throws Exception {
        for (int i = 0; i < 80; i++) {
            if (state(client, url).path("phase").asText().equals(expected)) {
                return;
            }
            Thread.sleep(25);
        }
        assertEquals(expected, state(client, url).path("phase").asText());
    }

    private static JsonNode send(HttpClient client, String url, String path, String payload) throws Exception {
        var response = client.send(request(url, path).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(payload)).build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode(), response.body());
        return JSON.readTree(response.body());
    }
}
