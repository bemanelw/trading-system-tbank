package com.chernyugov.trading.service.marketdata;

import com.chernyugov.trading.service.journal.Journal;
import io.grpc.Context;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import ru.tinkoff.piapi.contract.v1.InfoInstrument;
import ru.tinkoff.piapi.contract.v1.MarketDataRequest;
import ru.tinkoff.piapi.contract.v1.MarketDataResponse;
import ru.tinkoff.piapi.contract.v1.MarketDataStreamServiceGrpc;
import ru.tinkoff.piapi.contract.v1.OrderBookInstrument;
import ru.tinkoff.piapi.contract.v1.OrderBookType;
import ru.tinkoff.piapi.contract.v1.PingDelaySettings;
import ru.tinkoff.piapi.contract.v1.SubscribeInfoRequest;
import ru.tinkoff.piapi.contract.v1.SubscribeOrderBookRequest;
import ru.tinkoff.piapi.contract.v1.SubscribeTradesRequest;
import ru.tinkoff.piapi.contract.v1.SubscriptionStatus;
import ru.tinkoff.piapi.contract.v1.TradeInstrument;
import ru.tinkoff.piapi.contract.v1.TradeSourceType;

import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.BooleanSupplier;

import static ru.tinkoff.piapi.contract.v1.SubscriptionAction.SUBSCRIPTION_ACTION_SUBSCRIBE;

final class MarketStreamSession {
    static final int DEPTH = 20;
    private static final int PING_MILLIS = 5_000;
    private static final long STALL_NANOS = Duration.ofSeconds(20).toNanos();
    private static final long SUBSCRIPTION_TIMEOUT_NANOS = Duration.ofSeconds(20).toNanos();

    private final MarketDataStreamServiceGrpc.MarketDataStreamServiceStub client;
    private final Journal journal;
    private final List<String> instruments;
    private final List<MarketDataRequest> requests;
    private final MarketCaptureListener listener;

    MarketStreamSession(MarketDataStreamServiceGrpc.MarketDataStreamServiceStub client, Journal journal,
                   List<String> instruments) {
        this(client, journal, instruments, new MarketCaptureListener() {});
    }

    MarketStreamSession(MarketDataStreamServiceGrpc.MarketDataStreamServiceStub client, Journal journal,
                   List<String> instruments, MarketCaptureListener listener) {
        this.client = client;
        this.journal = journal;
        this.instruments = List.copyOf(instruments);
        this.listener = listener;
        requests = subscriptionRequests(this.instruments);
    }

    void run(BooleanSupplier stopping) throws InterruptedException {
        long connection = 0;
        long retryMillis = 1_000;
        journal.mark(0, Journal.CONFIGURATION, configuration(instruments));
        while (!stopping.getAsBoolean()) {
            var observer = new Connection(++connection);
            journal.mark(connection, Journal.CONNECTING, "connecting");
            listener.connecting(connection);
            try (var context = Context.current().withCancellation()) {
                try {
                    context.run(() -> {
                        var sender = client.marketDataStream(observer);
                        requests.forEach(sender::onNext);
                    });
                    while (!stopping.getAsBoolean() && !observer.ended.isDone()) {
                        journal.checkWriter();
                        observer.checkHealth();
                        Thread.sleep(100);
                    }
                } finally {
                    observer.stop();
                }
            }
            String reason = observer.ended.getNow("shutdown");
            journal.mark(connection, Journal.DISCONNECTED, reason);
            if (!stopping.getAsBoolean()) {
                listener.disconnected(reason);
                System.err.printf("Market data stream %d disconnected (%s). Reconnecting.%n", connection, reason);
                if (observer.wasStable()) {
                    retryMillis = 1_000;
                }
                long jitter = ThreadLocalRandom.current().nextLong(retryMillis / 4 + 1);
                long retryUntil = System.nanoTime() + Duration.ofMillis(retryMillis + jitter).toNanos();
                while (!stopping.getAsBoolean() && System.nanoTime() < retryUntil) {
                    journal.checkWriter();
                    Thread.sleep(100);
                }
                retryMillis = Math.min(retryMillis * 2, 30_000);
            }
        }
    }

    static String configuration(List<String> uids) {
        return "depth=" + DEPTH + " instrument_uid=" + String.join(",", uids);
    }

    private static List<MarketDataRequest> subscriptionRequests(List<String> instruments) {
        var books = SubscribeOrderBookRequest.newBuilder().setSubscriptionAction(SUBSCRIPTION_ACTION_SUBSCRIBE);
        var trades = SubscribeTradesRequest.newBuilder().setSubscriptionAction(SUBSCRIPTION_ACTION_SUBSCRIBE)
                .setTradeSource(TradeSourceType.TRADE_SOURCE_EXCHANGE);
        var info = SubscribeInfoRequest.newBuilder().setSubscriptionAction(SUBSCRIPTION_ACTION_SUBSCRIBE);
        for (String uid : instruments) {
            books.addInstruments(OrderBookInstrument.newBuilder().setInstrumentId(uid).setDepth(DEPTH)
                    .setOrderBookType(OrderBookType.ORDERBOOK_TYPE_EXCHANGE));
            trades.addInstruments(TradeInstrument.newBuilder().setInstrumentId(uid));
            info.addInstruments(InfoInstrument.newBuilder().setInstrumentId(uid));
        }
        return List.of(
                MarketDataRequest.newBuilder().setPingSettings(
                        PingDelaySettings.newBuilder().setPingDelayMs(PING_MILLIS)).build(),
                MarketDataRequest.newBuilder().setSubscribeOrderBookRequest(books).build(),
                MarketDataRequest.newBuilder().setSubscribeTradesRequest(trades).build(),
                MarketDataRequest.newBuilder().setSubscribeInfoRequest(info).build()
        );
    }

    private final class Connection implements StreamObserver<MarketDataResponse> {
        private final long id;
        private final long started = System.nanoTime();
        private final CompletableFuture<String> ended = new CompletableFuture<>();
        private final Set<String> pendingBooks = new HashSet<>(instruments);
        private final Set<String> pendingTrades = new HashSet<>(instruments);
        private final Set<String> pendingInfo = new HashSet<>(instruments);
        private volatile long lastMessage = started;
        private volatile boolean subscribed;
        private boolean accepting = true;

        private Connection(long id) {
            this.id = id;
        }

        @Override
        public synchronized void onNext(MarketDataResponse message) {
            var time = Journal.Time.now();
            if (!accepting || ended.isDone()) {
                return;
            }
            lastMessage = time.monotonicNanos();
            try {
                journal.marketData(id, time, message);
                switch (message.getPayloadCase()) {
                    case SUBSCRIBE_ORDER_BOOK_RESPONSE ->
                            message.getSubscribeOrderBookResponse().getOrderBookSubscriptionsList()
                                    .forEach(s -> confirm(pendingBooks, "book", s.getInstrumentUid(), s.getSubscriptionStatus()));
                    case SUBSCRIBE_TRADES_RESPONSE ->
                            message.getSubscribeTradesResponse().getTradeSubscriptionsList()
                                    .forEach(s -> confirm(pendingTrades, "trades", s.getInstrumentUid(), s.getSubscriptionStatus()));
                    case SUBSCRIBE_INFO_RESPONSE ->
                            message.getSubscribeInfoResponse().getInfoSubscriptionsList()
                                    .forEach(s -> confirm(pendingInfo, "status", s.getInstrumentUid(), s.getSubscriptionStatus()));
                    default -> { }
                }
                if (!subscribed && pendingBooks.isEmpty() && pendingTrades.isEmpty() && pendingInfo.isEmpty()) {
                    subscribed = true;
                    listener.connected();
                }
                listener.message(message, time.utc());
            } catch (RuntimeException e) {
                ended.completeExceptionally(e);
            }
        }

        private void confirm(Set<String> pending, String kind, String uid, SubscriptionStatus status) {
            switch (status) {
                case SUBSCRIPTION_STATUS_SUCCESS -> pending.remove(uid);
                case SUBSCRIPTION_STATUS_INTERNAL_ERROR, SUBSCRIPTION_STATUS_TOO_MANY_REQUESTS,
                        SUBSCRIPTION_STATUS_LIMIT_IS_EXCEEDED -> ended.complete(kind + " subscription: " + status);
                default -> throw new IllegalStateException(kind + " subscription rejected for " + uid + ": " + status);
            }
        }

        @Override
        public synchronized void onError(Throwable failure) {
            if (!accepting) {
                return;
            }
            Status.Code code = Status.fromThrowable(failure).getCode();
            switch (code) {
                case UNAUTHENTICATED, PERMISSION_DENIED, INVALID_ARGUMENT, UNIMPLEMENTED, FAILED_PRECONDITION ->
                        ended.completeExceptionally(new IllegalStateException("Market data API rejected the request: " + code));
                default -> ended.complete(code.name());
            }
        }

        @Override
        public synchronized void onCompleted() {
            if (accepting) {
                ended.complete("server closed stream");
            }
        }

        synchronized void stop() {
            accepting = false;
        }

        void checkHealth() {
            long now = System.nanoTime();
            if (!subscribed && now - started > SUBSCRIPTION_TIMEOUT_NANOS) {
                ended.complete("subscription confirmations timed out");
            } else if (now - lastMessage > STALL_NANOS) {
                ended.complete("no market data or heartbeat");
            }
        }

        boolean wasStable() {
            return subscribed && System.nanoTime() - started >= Duration.ofSeconds(30).toNanos();
        }
    }
}
