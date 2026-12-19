package com.chernyugov.trading.service.tbank;

import com.chernyugov.trading.entity.ExecutionMode;
import com.chernyugov.trading.entity.OrderEntity;
import com.chernyugov.trading.entity.OrderLeg;
import com.chernyugov.trading.entity.OrderSide;
import com.chernyugov.trading.entity.OrderStatus;
import com.chernyugov.trading.entity.PairTradePlan;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import io.grpc.stub.StreamObserver;
import org.junit.jupiter.api.Test;
import ru.tinkoff.piapi.contract.v1.*;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertFalse;

class TinkoffOrderGatewayTest {
    @Test
    void sendsFuturesInPointsAndReconcilesPositionsAndFillInRubles() throws Exception {
        String name = InProcessServerBuilder.generateName();
        var sent = new AtomicReference<PostOrderRequest>();
        var queried = new AtomicReference<GetOrderStateRequest>();
        var server = InProcessServerBuilder.forName(name).directExecutor().addService(new SandboxServiceGrpc.SandboxServiceImplBase() {
            @Override
            public void postSandboxOrder(PostOrderRequest request, StreamObserver<PostOrderResponse> response) {
                sent.set(request);
                response.onNext(PostOrderResponse.newBuilder().setOrderId("future-order").setLotsRequested(1).setLotsExecuted(1)
                        .setExecutionReportStatus(OrderExecutionReportStatus.EXECUTION_REPORT_STATUS_FILL).build());
                response.onCompleted();
            }

            @Override
            public void getSandboxOrderState(GetOrderStateRequest request, StreamObserver<OrderState> response) {
                queried.set(request);
                response.onNext(OrderState.newBuilder().setOrderId("future-order").setLotsRequested(1).setLotsExecuted(1)
                        .setAveragePositionPrice(MoneyValue.newBuilder().setCurrency("rub").setUnits(10200))
                        .setExecutionReportStatus(OrderExecutionReportStatus.EXECUTION_REPORT_STATUS_FILL).build());
                response.onCompleted();
            }

            @Override
            public void getSandboxPositions(PositionsRequest request, StreamObserver<PositionsResponse> response) {
                response.onNext(PositionsResponse.newBuilder()
                        .addFutures(PositionsFutures.newBuilder().setInstrumentUid("future").setBalance(-1)).build());
                response.onCompleted();
            }

            @Override
            public void getSandboxOrders(GetOrdersRequest request, StreamObserver<GetOrdersResponse> response) {
                response.onNext(GetOrdersResponse.getDefaultInstance());
                response.onCompleted();
            }
        }).build().start();
        var channel = InProcessChannelBuilder.forName(name).directExecutor().build();
        try (var gateway = new TinkoffOrderGateway(ExecutionMode.SANDBOX, "test-account", channel)) {
            var stock = new OrderLeg("stock", "SBER", OrderSide.BUY, 10, BigDecimal.valueOf(100), 10);
            var future = new OrderLeg("future", "SRH6", OrderSide.SELL, 1, BigDecimal.valueOf(20_400), 1, true);
            var pair = new PairTradePlan(stock, future, true);
            assertFalse(gateway.matchesExposure(pair, 0, 0));
            assertTrue(gateway.matchesExposure(pair, 0, -1));
            var ticket = new OrderEntity(UUID.randomUUID(), UUID.randomUUID(), future, true,
                    OrderStatus.AWAITING_CONFIRMATION, 0, null, Instant.now(), null, null);
            assertEquals(OrderStatus.AWAITING_CONFIRMATION, gateway.submit(ticket).status());
            assertEquals(PriceType.PRICE_TYPE_POINT, sent.get().getPriceType());
            var state = gateway.status(ticket);
            assertEquals(PriceType.PRICE_TYPE_CURRENCY, queried.get().getPriceType());
            assertEquals(10_200, state.averagePrice().longValueExact());
            assertEquals(OrderStatus.FILLED, state.status());
        } finally {
            server.shutdownNow();
        }
    }

    @Test
    void submitsSandboxLimitWithDurableIdAndReconcilesByThatId() throws Exception {
        String name = InProcessServerBuilder.generateName();
        var sent = new AtomicReference<PostOrderRequest>();
        var queried = new AtomicReference<GetOrderStateRequest>();
        var server = InProcessServerBuilder.forName(name).directExecutor().addService(new SandboxServiceGrpc.SandboxServiceImplBase() {
            @Override
            public void postSandboxOrder(PostOrderRequest request, StreamObserver<PostOrderResponse> response) {
                sent.set(request);
                response.onNext(PostOrderResponse.newBuilder().setOrderId("exchange-id").setLotsRequested(3).setLotsExecuted(1)
                        .setExecutionReportStatus(OrderExecutionReportStatus.EXECUTION_REPORT_STATUS_PARTIALLYFILL).build());
                response.onCompleted();
            }

            @Override
            public void getSandboxOrderState(GetOrderStateRequest request, StreamObserver<OrderState> response) {
                queried.set(request);
                response.onNext(OrderState.newBuilder().setOrderId("exchange-id").setLotsRequested(3).setLotsExecuted(1)
                        .setExecutionReportStatus(OrderExecutionReportStatus.EXECUTION_REPORT_STATUS_CANCELLED).build());
                response.onCompleted();
            }
        }).build().start();
        var channel = InProcessChannelBuilder.forName(name).directExecutor().build();
        try (var gateway = new TinkoffOrderGateway(ExecutionMode.SANDBOX, "test-account", channel)) {
            var ticket = new OrderEntity(UUID.randomUUID(), UUID.randomUUID(),
                    new OrderLeg("test-uid", "SBER", OrderSide.SELL, 3, new BigDecimal("100.123456789")), true,
                    OrderStatus.AWAITING_CONFIRMATION, 0, null, Instant.now(), null, null);
            assertEquals(OrderStatus.WORKING, gateway.submit(ticket).status());
            assertEquals(ticket.id().toString(), sent.get().getOrderId());
            assertEquals(123456789, sent.get().getPrice().getNano());
            assertEquals(OrderType.ORDER_TYPE_LIMIT, sent.get().getOrderType());
            assertEquals(TimeInForceType.TIME_IN_FORCE_FILL_AND_KILL, sent.get().getTimeInForce());
            assertTrue(sent.get().getConfirmMarginTrade());
            var finalState = gateway.status(ticket);
            assertEquals(OrderStatus.CANCELLED, finalState.status());
            assertEquals(1, finalState.filled());
            assertEquals(ticket.id().toString(), queried.get().getOrderId());
            assertEquals(OrderIdType.ORDER_ID_TYPE_REQUEST, queried.get().getOrderIdType());
        } finally {
            server.shutdownNow();
        }
    }
}
