package com.chernyugov.trading.service.tbank;

import com.chernyugov.trading.entity.ExecutionMode;
import com.chernyugov.trading.entity.OrderEntity;
import com.chernyugov.trading.entity.OrderLeg;
import com.chernyugov.trading.entity.OrderSide;
import com.chernyugov.trading.entity.OrderStatus;
import com.chernyugov.trading.entity.PairTradePlan;
import com.chernyugov.trading.service.order.BrokerOrderExecution;
import com.chernyugov.trading.service.marketdata.BookLiquidity;
import com.chernyugov.trading.service.order.OrderGateway;
import io.grpc.ManagedChannel;
import ru.tinkoff.piapi.contract.v1.*;

import java.math.BigDecimal;
import java.util.concurrent.TimeUnit;


public final class TinkoffOrderGateway implements OrderGateway {
    private final ManagedChannel channel;
    private final String account;
    private final boolean sandbox;

    public TinkoffOrderGateway(ExecutionMode mode, String account, String token) {
        this(mode, account, channel(mode, token));
    }

    TinkoffOrderGateway(ExecutionMode mode, String account, ManagedChannel channel) {
        this.account = account;
        sandbox = mode == ExecutionMode.SANDBOX;
        this.channel = channel;
    }

    private static ManagedChannel channel(ExecutionMode mode, String token) {
        if (mode == ExecutionMode.PAPER) {
            throw new IllegalArgumentException("Режим PAPER работает без брокерских заявок");
        }
        return TinkoffGrpcChannelFactory.create(mode == ExecutionMode.SANDBOX, token, "trading-system-tbank")
                .disableRetry().build();
    }

    @Override
    public boolean canOpen(PairTradePlan plan) {
        return matchesExposure(plan, 0, 0)
                && limit(plan.longLeg()).getBuyLimits().getBuyMaxLots() >= plan.longLeg().lots()
                && limit(plan.shortLeg()).getSellMarginLimits().getSellMaxLots() >= plan.shortLeg().lots();
    }

    @Override
    public boolean matchesExposure(PairTradePlan plan, long longSecurities, long shortSecurities) {
        var positionsRequest = PositionsRequest.newBuilder().setAccountId(account).build();
        var positions = sandbox ? sandbox().getSandboxPositions(positionsRequest)
                : OperationsServiceGrpc.newBlockingStub(channel).withDeadlineAfter(3, TimeUnit.SECONDS).getPositions(positionsRequest);
        if (positions.getLimitsLoadingInProgress()) return false;
        long actualLong = 0;
        long actualShort = 0;
        for (var balance : positions.getSecuritiesList()) {
            if (inPair(plan, balance.getInstrumentUid()) && (balance.getExchangeBlocked() || balance.getBlocked() != 0)) {
                return false;
            }
            if (balance.getInstrumentUid().equals(plan.longLeg().uid())) {
                actualLong += balance.getBalance();
            } else if (balance.getInstrumentUid().equals(plan.shortLeg().uid())) {
                if (plan.shortLeg().future()) return false;
                actualShort += balance.getBalance();
            }
        }
        for (var balance : positions.getFuturesList()) {
            if (inPair(plan, balance.getInstrumentUid()) && balance.getBlocked() != 0) {
                return false;
            }
            if (plan.shortLeg().future() && balance.getInstrumentUid().equals(plan.shortLeg().uid())) {
                actualShort += balance.getBalance();
            } else if (inPair(plan, balance.getInstrumentUid())) {
                return false;
            }
        }
        if (actualLong != longSecurities || actualShort != shortSecurities) {
            return false;
        }
        var ordersRequest = GetOrdersRequest.newBuilder().setAccountId(account).build();
        var orders = sandbox ? sandbox().getSandboxOrders(ordersRequest) : live().getOrders(ordersRequest);
        return orders.getOrdersList().stream().noneMatch(row -> inPair(plan, row.getInstrumentUid()));
    }

    @Override
    public BrokerOrderExecution submit(OrderEntity ticket) {
        var leg = ticket.leg();
        var request = PostOrderRequest.newBuilder().setAccountId(account).setOrderId(ticket.id().toString())
                .setInstrumentId(leg.uid()).setQuantity(leg.lots()).setPrice(BookLiquidity.quotation(leg.limit()))
                .setDirection(leg.side() == OrderSide.BUY ? OrderDirection.ORDER_DIRECTION_BUY : OrderDirection.ORDER_DIRECTION_SELL)
                .setOrderType(OrderType.ORDER_TYPE_LIMIT).setTimeInForce(TimeInForceType.TIME_IN_FORCE_FILL_AND_KILL)
                .setPriceType(leg.future() ? PriceType.PRICE_TYPE_POINT : PriceType.PRICE_TYPE_UNSPECIFIED)
                .setConfirmMarginTrade(ticket.entry() && leg.side() == OrderSide.SELL).build();
        var response = sandbox ? sandbox().postSandboxOrder(request) : live().postOrder(request);
        validate(ticket, response.getOrderRequestId(), response.getInstrumentUid(), response.getLotsRequested());
        if (leg.future() && response.getLotsExecuted() > 0) {
            return new BrokerOrderExecution(OrderStatus.AWAITING_CONFIRMATION, response.getLotsExecuted(),
                    response.getOrderId(), null, null);
        }
        return new BrokerOrderExecution(status(response.getExecutionReportStatus()), response.getLotsExecuted(), response.getOrderId(),
                response.getLotsExecuted() > 0 && response.hasExecutedOrderPrice() ? positivePrice(response.getExecutedOrderPrice()) : null,
                response.hasExecutedCommission() ? money(response.getExecutedCommission()) : null);
    }

    @Override
    public BrokerOrderExecution status(OrderEntity ticket) {
        var query = GetOrderStateRequest.newBuilder().setAccountId(account);
        if (ticket.leg().future()) query.setPriceType(PriceType.PRICE_TYPE_CURRENCY);
        if (ticket.brokerId() == null) {
            query.setOrderId(ticket.id().toString()).setOrderIdType(OrderIdType.ORDER_ID_TYPE_REQUEST);
        } else {
            query.setOrderId(ticket.brokerId()).setOrderIdType(OrderIdType.ORDER_ID_TYPE_EXCHANGE);
        }
        var state = sandbox ? sandbox().getSandboxOrderState(query.build()) : live().getOrderState(query.build());
        validate(ticket, state.getOrderRequestId(), state.getInstrumentUid(), state.getLotsRequested());
        return new BrokerOrderExecution(status(state.getExecutionReportStatus()), state.getLotsExecuted(), state.getOrderId(),
                state.getLotsExecuted() > 0 && state.hasAveragePositionPrice() ? positivePrice(state.getAveragePositionPrice()) : null,
                state.hasExecutedCommission() ? money(state.getExecutedCommission()) : null);
    }

    private static void validate(OrderEntity ticket, String requestId, String uid, long lots) {
        if (!requestId.isBlank() && !ticket.id().toString().equals(requestId)
                || !uid.isBlank() && !ticket.leg().uid().equals(uid)
                || lots != 0 && lots != ticket.leg().lots()) {
            throw new IllegalStateException("Ответ брокера не совпадает с сохранённой заявкой");
        }
    }

    @Override
    public void cancel(OrderEntity ticket) {
        var request = CancelOrderRequest.newBuilder().setAccountId(account).setOrderId(ticket.brokerId())
                .setOrderIdType(OrderIdType.ORDER_ID_TYPE_EXCHANGE).build();
        if (sandbox) {
            sandbox().cancelSandboxOrder(request);
        } else {
            live().cancelOrder(request);
        }
    }

    private GetMaxLotsResponse limit(OrderLeg leg) {
        var request = GetMaxLotsRequest.newBuilder().setAccountId(account).setInstrumentId(leg.uid())
                .setPrice(BookLiquidity.quotation(leg.limit())).build();
        return sandbox ? sandbox().getSandboxMaxLots(request) : live().getMaxLots(request);
    }

    private SandboxServiceGrpc.SandboxServiceBlockingStub sandbox() {
        return SandboxServiceGrpc.newBlockingStub(channel).withDeadlineAfter(3, TimeUnit.SECONDS);
    }

    private OrdersServiceGrpc.OrdersServiceBlockingStub live() {
        return OrdersServiceGrpc.newBlockingStub(channel).withDeadlineAfter(3, TimeUnit.SECONDS);
    }

    private static OrderStatus status(OrderExecutionReportStatus reported) {
        return switch (reported) {
            case EXECUTION_REPORT_STATUS_FILL -> OrderStatus.FILLED;
            case EXECUTION_REPORT_STATUS_CANCELLED -> OrderStatus.CANCELLED;
            case EXECUTION_REPORT_STATUS_REJECTED -> OrderStatus.REJECTED;
            case EXECUTION_REPORT_STATUS_NEW, EXECUTION_REPORT_STATUS_PARTIALLYFILL -> OrderStatus.WORKING;
            default -> OrderStatus.AWAITING_CONFIRMATION;
        };
    }

    private static BigDecimal money(MoneyValue value) {
        return BigDecimal.valueOf(value.getUnits()).add(BigDecimal.valueOf(value.getNano(), 9));
    }

    private static BigDecimal positivePrice(MoneyValue value) {
        BigDecimal price = money(value);
        return price.signum() > 0 ? price : null;
    }

    private static boolean inPair(PairTradePlan pair, String uid) {
        return pair.longLeg().uid().equals(uid) || pair.shortLeg().uid().equals(uid);
    }

    @Override
    public void close() {
        channel.shutdownNow();
    }
}
