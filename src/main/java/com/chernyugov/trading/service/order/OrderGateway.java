package com.chernyugov.trading.service.order;

import com.chernyugov.trading.entity.OrderEntity;
import com.chernyugov.trading.entity.PairTradePlan;
public interface OrderGateway extends AutoCloseable {
    boolean canOpen(PairTradePlan plan);
    boolean matchesExposure(PairTradePlan plan, long longSecurities, long shortSecurities);
    BrokerOrderExecution submit(OrderEntity ticket);
    BrokerOrderExecution status(OrderEntity ticket);
    void cancel(OrderEntity ticket);
    @Override void close();
}
