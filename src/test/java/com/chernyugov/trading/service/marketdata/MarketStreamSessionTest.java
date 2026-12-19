package com.chernyugov.trading.service.marketdata;

import com.chernyugov.trading.service.journal.Journal;
import com.chernyugov.trading.service.journal.MarketJournalReport;
import com.google.protobuf.Timestamp;
import io.grpc.Status;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import io.grpc.stub.StreamObserver;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import ru.tinkoff.piapi.contract.v1.InfoSubscription;
import ru.tinkoff.piapi.contract.v1.MarketDataRequest;
import ru.tinkoff.piapi.contract.v1.MarketDataResponse;
import ru.tinkoff.piapi.contract.v1.MarketDataStreamServiceGrpc;
import ru.tinkoff.piapi.contract.v1.OrderBook;
import ru.tinkoff.piapi.contract.v1.OrderBookSubscription;
import ru.tinkoff.piapi.contract.v1.OrderBookType;
import ru.tinkoff.piapi.contract.v1.SubscribeInfoResponse;
import ru.tinkoff.piapi.contract.v1.SubscribeOrderBookResponse;
import ru.tinkoff.piapi.contract.v1.SubscribeTradesResponse;
import ru.tinkoff.piapi.contract.v1.Trade;
import ru.tinkoff.piapi.contract.v1.TradeSourceType;
import ru.tinkoff.piapi.contract.v1.TradeSubscription;
import ru.tinkoff.piapi.contract.v1.TradingStatus;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static ru.tinkoff.piapi.contract.v1.SubscriptionStatus.SUBSCRIPTION_STATUS_SUCCESS;

class MarketStreamSessionTest {
    private static final String UID = "00000000-0000-0000-0000-000000000001";

    @TempDir
    Path directory;

    @Test
    @Timeout(15)
    void reconnectsAndRecordsBooksTradesAndTradingStatus() throws Exception {
        var service = new SimulatedMarket();
        String name = InProcessServerBuilder.generateName();
        var server = InProcessServerBuilder.forName(name).directExecutor().addService(service).build().start();
        var channel = InProcessChannelBuilder.forName(name).directExecutor().build();
        var stopping = new AtomicBoolean();
        var failure = new AtomicReference<Exception>();
        try (var journal = new Journal(directory, 64, 256)) {
            var recorder = new MarketStreamSession(MarketDataStreamServiceGrpc.newStub(channel), journal, List.of(UID));
            Thread control = Thread.ofPlatform().start(() -> {
                try {
                    recorder.run(stopping::get);
                } catch (Exception e) {
                    failure.set(e);
                }
            });
            try {
                assertTrue(service.secondConnection.await(6, TimeUnit.SECONDS));
            } finally {
                stopping.set(true);
                control.join(5_000);
            }
            assertFalse(control.isAlive());
            assertNull(failure.get());
            journal.markStopped("shutdown");
        } finally {
            channel.shutdownNow();
            server.shutdownNow();
        }

        var bookRequests = service.requests.stream().filter(MarketDataRequest::hasSubscribeOrderBookRequest).toList();
        assertEquals(2, bookRequests.size());
        var book = bookRequests.getFirst().getSubscribeOrderBookRequest().getInstruments(0);
        assertEquals(UID, book.getInstrumentId());
        assertEquals(20, book.getDepth());
        assertEquals(OrderBookType.ORDERBOOK_TYPE_EXCHANGE, book.getOrderBookType());
        assertEquals(TradeSourceType.TRADE_SOURCE_EXCHANGE, service.requests.stream()
                .filter(MarketDataRequest::hasSubscribeTradesRequest).findFirst().orElseThrow()
                .getSubscribeTradesRequest().getTradeSource());
        var report = new ByteArrayOutputStream();
        try (var output = new PrintStream(report, true, StandardCharsets.UTF_8)) {
            MarketJournalReport.print(directory, output);
        }
        String summary = report.toString(StandardCharsets.UTF_8);
        assertTrue(summary.contains("connections 2 | interruptions 1"), summary);
        assertTrue(summary.contains("confirmed 6 | rejected 0"), summary);
        assertTrue(summary.contains("books 2"), summary);
        assertTrue(summary.contains("inconsistent 1 | trades 2"), summary);
        assertTrue(summary.contains("statuses 2"), summary);
    }

    @Test
    void recoversCompleteFramesFromPartialSegmentAndRejectsCorruption() throws Exception {
        try (var journal = new Journal(directory, 16, 1024)) {
            journal.mark(1, Journal.CONNECTING, "connecting");
            journal.markStopped("shutdown");
        }
        var segment = directory.resolve("000000000001.mdj");
        var partial = directory.resolve("000000000001.mdj.partial");
        byte[] content = Files.readAllBytes(segment);
        Files.write(partial, Arrays.copyOf(content, content.length - 2));
        try (var reader = new Journal.Reader(partial)) {
            assertEquals(1, reader.next().sequence());
            assertNull(reader.next());
        }
        content[content.length - 1] ^= 1;
        Files.write(segment, content);
        try (var reader = new Journal.Reader(segment)) {
            assertEquals(1, reader.next().sequence());
            assertThrows(IOException.class, reader::next);
        }
    }

    private static final class SimulatedMarket extends MarketDataStreamServiceGrpc.MarketDataStreamServiceImplBase {
        private final AtomicInteger connections = new AtomicInteger();
        private final CopyOnWriteArrayList<MarketDataRequest> requests = new CopyOnWriteArrayList<>();
        private final CountDownLatch secondConnection = new CountDownLatch(1);

        @Override
        public StreamObserver<MarketDataRequest> marketDataStream(StreamObserver<MarketDataResponse> stream) {
            int connection = connections.incrementAndGet();
            return new StreamObserver<>() {
                @Override
                public void onNext(MarketDataRequest request) {
                    requests.add(request);
                    switch (request.getPayloadCase()) {
                        case SUBSCRIBE_ORDER_BOOK_REQUEST -> stream.onNext(MarketDataResponse.newBuilder()
                                .setSubscribeOrderBookResponse(SubscribeOrderBookResponse.newBuilder()
                                        .addOrderBookSubscriptions(OrderBookSubscription.newBuilder()
                                                .setInstrumentUid(UID).setSubscriptionStatus(SUBSCRIPTION_STATUS_SUCCESS)))
                                .build());
                        case SUBSCRIBE_TRADES_REQUEST -> stream.onNext(MarketDataResponse.newBuilder()
                                .setSubscribeTradesResponse(SubscribeTradesResponse.newBuilder()
                                        .addTradeSubscriptions(TradeSubscription.newBuilder()
                                                .setInstrumentUid(UID).setSubscriptionStatus(SUBSCRIPTION_STATUS_SUCCESS)))
                                .build());
                        case SUBSCRIBE_INFO_REQUEST -> {
                            stream.onNext(MarketDataResponse.newBuilder()
                                    .setSubscribeInfoResponse(SubscribeInfoResponse.newBuilder()
                                            .addInfoSubscriptions(InfoSubscription.newBuilder()
                                                    .setInstrumentUid(UID).setSubscriptionStatus(SUBSCRIPTION_STATUS_SUCCESS)))
                                    .build());
                            var now = Instant.now();
                            var time = Timestamp.newBuilder().setSeconds(now.getEpochSecond()).setNanos(now.getNano());
                            stream.onNext(MarketDataResponse.newBuilder().setOrderbook(OrderBook.newBuilder()
                                    .setInstrumentUid(UID).setTime(time).setIsConsistent(connection == 2)).build());
                            stream.onNext(MarketDataResponse.newBuilder().setTrade(Trade.newBuilder()
                                    .setInstrumentUid(UID).setTime(time)).build());
                            stream.onNext(MarketDataResponse.newBuilder().setTradingStatus(TradingStatus.newBuilder()
                                    .setInstrumentUid(UID).setTime(time)).build());
                            if (connection == 1) {
                                stream.onError(Status.UNAVAILABLE.asRuntimeException());
                            } else {
                                secondConnection.countDown();
                            }
                        }
                        default -> { }
                    }
                }

                @Override
                public void onError(Throwable failure) {}

                @Override
                public void onCompleted() {}
            };
        }
    }
}
