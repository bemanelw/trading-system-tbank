package com.chernyugov.trading.repository;

import com.chernyugov.trading.entity.ExecutionMode;
import com.chernyugov.trading.entity.OrderEntity;
import com.chernyugov.trading.entity.OrderLeg;
import com.chernyugov.trading.entity.OrderSide;
import com.chernyugov.trading.entity.OrderStatus;
import com.chernyugov.trading.entity.PairPositionEntity;
import com.chernyugov.trading.entity.PairTradePlan;
import com.chernyugov.trading.entity.PositionPhase;
import com.chernyugov.trading.service.order.BrokerOrderExecution;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import javax.sql.DataSource;
import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

public final class OrderRepository implements AutoCloseable {
    public record ClosedPair(String longTicker, String shortTicker, Instant openedAt,
                             BigDecimal bought, BigDecimal sold, BigDecimal commission, boolean complete) {}
    private static final long ENGINE_LOCK = 0x54424e4b5f4f5244L;
    private static final RowMapper<OrderEntity> TICKET = (row, index) -> new OrderEntity(row.getObject("id", UUID.class),
            row.getObject("position_id", UUID.class),
            new OrderLeg(row.getString("instrument_uid"), row.getString("ticker"), OrderSide.valueOf(row.getString("side")),
                    row.getLong("lots"), row.getBigDecimal("limit_price"), row.getInt("lot_size"), row.getBoolean("is_future")),
            row.getBoolean("entry"),
            OrderStatus.valueOf(row.getString("status")), row.getLong("filled"), row.getString("broker_id"),
            row.getTimestamp("created_at").toInstant(), row.getBigDecimal("average_price"), row.getBigDecimal("commission"));
    private static final RowMapper<PairPositionEntity> POSITION = (row, index) -> new PairPositionEntity(row.getObject("id", UUID.class),
            ExecutionMode.valueOf(row.getString("mode")), row.getString("account_id"),
            new PairTradePlan(leg(row, "long", OrderSide.BUY), leg(row, "short", OrderSide.SELL), row.getBoolean("long_first")),
            PositionPhase.valueOf(row.getString("phase")), row.getTimestamp("created_at").toInstant());

    private final DataSource dataSource;
    private final JdbcTemplate db;
    private final long lockKey;

    public OrderRepository(DataSource source) {
        this(source, ENGINE_LOCK);
    }

    public OrderRepository(DataSource source, long lockKey) {
        this.lockKey = lockKey;
        dataSource = source;
        db = new JdbcTemplate(source);
        db.setQueryTimeout(3);
    }

    public void exclusively(Runnable action) throws SQLException {
        try (var connection = dataSource.getConnection();
             var lock = connection.prepareStatement("select pg_try_advisory_lock(?)");
             var unlock = connection.prepareStatement("select pg_advisory_unlock(?)")) {
            lock.setLong(1, lockKey);
            lock.setQueryTimeout(3);
            try (var result = lock.executeQuery()) {
                if (!result.next() || !result.getBoolean(1)) {
                    throw new IllegalStateException("Ордерный контур уже работает в другом процессе");
                }
            }
            try {
                action.run();
            } finally {
                unlock.setLong(1, lockKey);
                unlock.setQueryTimeout(3);
                unlock.execute();
            }
        }
    }

    public PairPositionEntity active() {
        return db.query("select * from terminal_position where phase <> 'CLOSED'", POSITION).stream().findFirst().orElse(null);
    }

    public PairPositionEntity create(ExecutionMode mode, String account, PairTradePlan plan) {
        var buy = plan.longLeg();
        var sell = plan.shortLeg();
        return db.queryForObject("""
                insert into terminal_position
                (id, mode, account_id, long_uid, long_ticker, long_lots, long_limit, short_uid, short_ticker,
                 short_lots, short_limit, long_first, short_future, phase)
                values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'OPENING')
                returning *
                """, POSITION, UUID.randomUUID(), mode.name(), account, buy.uid(), buy.ticker(), buy.lots(), buy.limit(),
                sell.uid(), sell.ticker(), sell.lots(), sell.limit(), plan.longFirst(), sell.future());
    }

    public void phase(UUID id, PositionPhase phase) {
        db.update("update terminal_position set phase = ? where id = ?", phase.name(), id);
    }

    public int attemptsToday() {
        return db.queryForObject("""
                select count(*) from terminal_position where created_at >= date_trunc('day', now(), 'Europe/Moscow')
                """, Integer.class);
    }

    public List<OrderEntity> tickets(UUID id) {
        return db.query("select * from terminal_order where position_id = ? order by created_at, id", TICKET, id);
    }

    public List<OrderEntity> recent(ExecutionMode mode, String account) {
        return db.query("""
                select o.* from terminal_order o join terminal_position p on p.id = o.position_id
                where p.mode = ? and p.account_id = ?
                order by o.created_at desc, o.id limit 40
                """, TICKET, mode.name(), account);
    }

    public List<ClosedPair> closed(ExecutionMode mode, String account, int limit) {
        return db.query("""
                with recent_pairs as (
                    select p.id, p.created_at, p.long_ticker, p.short_ticker
                    from terminal_position p
                    where p.mode = ? and p.account_id = ? and p.phase = 'CLOSED'
                      and exists (select 1 from terminal_order o where o.position_id = p.id and o.filled > 0)
                    order by p.created_at desc, p.id limit ?
                ), instrument_totals as (
                    select o.position_id, o.instrument_uid,
                           sum(o.average_price * o.filled * o.lot_size) filter (where o.side = 'BUY') as bought,
                           sum(o.average_price * o.filled * o.lot_size) filter (where o.side = 'SELL') as sold,
                           sum(o.commission) as commission,
                           sum(case when o.side = 'BUY' then o.filled::numeric else -o.filled::numeric end
                               * o.lot_size) as exposure,
                           bool_and(o.lot_size is not null and o.average_price is not null
                               and o.average_price > 0 and o.commission is not null) as complete
                    from terminal_order o join recent_pairs p on p.id = o.position_id
                    where o.filled > 0
                    group by o.position_id, o.instrument_uid
                )
                select p.long_ticker, p.short_ticker, p.created_at,
                       sum(t.bought) as bought, sum(t.sold) as sold, sum(t.commission) as commission,
                       bool_and(t.complete and t.exposure = 0) as complete
                from recent_pairs p join instrument_totals t on t.position_id = p.id
                group by p.id, p.long_ticker, p.short_ticker, p.created_at
                order by p.created_at desc, p.id
                """, (row, index) -> new ClosedPair(row.getString("long_ticker"), row.getString("short_ticker"),
                row.getTimestamp("created_at").toInstant(), row.getBigDecimal("bought"), row.getBigDecimal("sold"),
                row.getBigDecimal("commission"), row.getBoolean("complete")), mode.name(), account, limit);
    }

    public OrderEntity reserve(UUID position, OrderLeg leg, boolean entry) {
        return db.queryForObject("""
                insert into terminal_order (id, position_id, instrument_uid, ticker, side, lots, limit_price, lot_size,
                                            is_future, entry, status, filled)
                values (?, ?, ?, ?, ?, ?, ?, nullif(?, 0), ?, ?, 'AWAITING_CONFIRMATION', 0)
                returning *
                """, TICKET, UUID.randomUUID(), position, leg.uid(), leg.ticker(), leg.side().name(), leg.lots(),
                leg.limit(), leg.lotSize(), leg.future(), entry);
    }

    public void confirm(OrderEntity order, BrokerOrderExecution actual) {
        if (actual.filled() < order.filled() || actual.filled() > order.leg().lots()
                || actual.status() == OrderStatus.FILLED && actual.filled() != order.leg().lots()) {
            throw new IllegalStateException("Брокер вернул противоречивое количество исполненных лотов");
        }
        db.update("""
                update terminal_order set status = ?, filled = ?, broker_id = coalesce(nullif(?, ''), broker_id),
                average_price = case when filled < ? then ? else coalesce(?, average_price) end,
                commission = case when filled < ? then ? else coalesce(?, commission) end
                where id = ?
                """, actual.status().name(), actual.filled(), actual.brokerId(), actual.filled(),
                actual.averagePrice(), actual.averagePrice(), actual.filled(), actual.commission(), actual.commission(), order.id());
    }

    private static OrderLeg leg(ResultSet row, String prefix, OrderSide side) throws SQLException {
        boolean future = side == OrderSide.SELL && row.getBoolean("short_future");
        return new OrderLeg(row.getString(prefix + "_uid"), row.getString(prefix + "_ticker"), side,
                row.getLong(prefix + "_lots"), row.getBigDecimal(prefix + "_limit"), future ? 1 : 0, future);
    }

    @Override
    public void close() throws Exception {
        if (dataSource instanceof AutoCloseable closeable) {
            closeable.close();
        }
    }
}
