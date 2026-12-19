package com.chernyugov.trading.service.order;

import com.chernyugov.trading.dto.OrderExecutionDto;
import com.chernyugov.trading.dto.OrderExecutionDto.EntryStatsDto;
import com.chernyugov.trading.dto.OrderExecutionDto.OrderRowDto;
import com.chernyugov.trading.dto.OrderExecutionDto.PositionRowDto;
import com.chernyugov.trading.dto.OrderReportDto;
import com.chernyugov.trading.entity.ExecutionMode;
import com.chernyugov.trading.entity.OrderEntity;
import com.chernyugov.trading.entity.OrderLeg;
import com.chernyugov.trading.entity.OrderSide;
import com.chernyugov.trading.entity.OrderStatus;
import com.chernyugov.trading.entity.PairPositionEntity;
import com.chernyugov.trading.entity.PairTradePlan;
import com.chernyugov.trading.entity.PositionPhase;
import com.chernyugov.trading.service.marketdata.MarketCaptureService;
import com.chernyugov.trading.service.marketdata.MarketState;
import com.chernyugov.trading.repository.OrderRepository;
import com.chernyugov.trading.service.risk.OrderBookRiskService;
import com.chernyugov.trading.service.screener.StockFutureScreenerService;
import com.chernyugov.trading.service.screener.PairScreenerService.Assessment;
import com.chernyugov.trading.service.strategy.PairTradingStrategy;
import com.chernyugov.trading.service.strategy.PairTradingStrategy.EntryDecision;
import com.chernyugov.trading.service.strategy.PairTradingStrategy.EntryOutcome;
import io.grpc.StatusRuntimeException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;


public final class OrderService implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(OrderService.class);
    private static final Duration OPENING_TIMEOUT = Duration.ofSeconds(15);
    private static final Duration HOLD_TIMEOUT = Duration.ofMinutes(5);
    private static final Duration SANDBOX_CHECK_WAIT = Duration.ofSeconds(60);
    private static final int MAX_EXIT_ATTEMPTS = 3;

    private final ExecutionMode mode;
    private final String account;
    private final MarketCaptureService market;
    private final OrderRepository repo;
    private final OrderGateway gateway;
    private final PairTradingStrategy strategy;
    private final double feeBps;
    private final int maxDailyEntries;
    private boolean armed;
    private boolean closeRequested;
    private Instant sandboxCheckUntil;
    private Instant nextEntryCheck = Instant.MIN;
    private Instant nextCancel = Instant.MIN;
    private Instant nextStatus = Instant.MIN;
    private UUID lastStatusId;
    private MarketState entrySession;
    private Instant lastCheckedAt;
    private long checkedEntries;
    private long aboveThreshold;
    private long blockedByCosts;
    private String lastCandidate;
    private Double expectedGross;
    private Double entryCosts;
    private String message = "Брокерские заявки выключены";
    private volatile OrderExecutionDto view;

    public OrderService(ExecutionMode mode, String account, MarketCaptureService market, OrderRepository repo, OrderGateway gateway,
                        PairTradingStrategy strategy, int maxDailyEntries) {
        this(mode, account, market, repo, gateway, strategy, maxDailyEntries, 5);
    }

    public OrderService(ExecutionMode mode, String account, MarketCaptureService market, OrderRepository repo, OrderGateway gateway,
                        PairTradingStrategy strategy, int maxDailyEntries, double feeBps) {
        this.mode = mode;
        this.account = account;
        this.market = market;
        this.repo = repo;
        this.gateway = gateway;
        this.strategy = strategy;
        this.feeBps = feeBps;
        this.maxDailyEntries = maxDailyEntries;
        view = new OrderExecutionDto(mode, false, message, null, List.of(), false, OrderReportDto.EMPTY, entryStats());
    }

    public OrderExecutionDto view() { return view; }

    public synchronized void arm(boolean enabled) {
        brokerMode();
        if (enabled && view.unresolved()) {
            throw new IllegalStateException("Сначала нужна сверка с брокером");
        }
        if (enabled && market.tradingInput().stockFutures() && mode != ExecutionMode.SANDBOX) {
            throw new IllegalStateException("Заявки по связке акция — фьючерс доступны в SANDBOX");
        }
        armed = enabled;
        sandboxCheckUntil = null;
        message = enabled ? "Входы разрешены, ожидание сигнала" : "Новые входы остановлены";
        refreshMessage();
    }

    public synchronized void requestSandboxCheck() {
        if (mode != ExecutionMode.SANDBOX) {
            throw new IllegalStateException("Проверка исполнения доступна только в SANDBOX");
        }
        if (market.tradingInput().stockFutures()) {
            throw new IllegalStateException("Для связки акция — фьючерс используйте вход по сигналу");
        }
        if (sandboxCheckUntil != null || view.unresolved() || view.position() != null) {
            throw new IllegalStateException("Дождитесь завершения текущей проверки или закрытия пары");
        }
        sandboxCheckUntil = Instant.now().plus(SANDBOX_CHECK_WAIT);
        nextEntryCheck = Instant.MIN;
        armed = true;
        message = "Проверка SANDBOX · ожидаем свежие стаканы для одного лота на сторону";
        refreshMessage();
    }

    public synchronized void requestClose() {
        brokerMode();
        armed = false;
        closeRequested = true;
        message = "Запрошено закрытие по подтверждённым исполнениям";
        refreshMessage();
    }

    public synchronized void confirmFlat() {
        brokerMode();
        armed = false;
        refreshMessage();
        try {
            repo.exclusively(() -> {
                var position = repo.active();
                if (position == null) {
                    return;
                }
                if (position.mode() != mode || !position.account().equals(account)
                        || repo.tickets(position.id()).stream().anyMatch(row -> !row.status().terminal())) {
                    throw new IllegalStateException("Сначала сверим незавершённые заявки на исходном счёте");
                }
                if (!gateway.matchesExposure(position.plan(), 0, 0)) {
                    throw new IllegalStateException("На счёте ещё есть позиции или активные заявки по этой паре");
                }
                repo.phase(position.id(), PositionPhase.CLOSED);
                closeRequested = false;
                message = "Закрытие на стороне брокера подтверждено сверкой";
                snapshot();
            });
        } catch (java.sql.SQLException | StatusRuntimeException e) {
            throw new IllegalStateException("Сверка временно недоступна");
        }
    }

    public synchronized void configurePair(List<String> instruments) throws IOException {
        configurePair(instruments, false);
    }

    public synchronized void configurePair(List<String> instruments, boolean stockFutures) throws IOException {
        if (repo != null && repo.active() != null) {
            throw new IllegalStateException("Сменить инструменты можно после закрытия брокерской позиции");
        }
        if (armed) {
            throw new IllegalStateException("Сначала выключите автоторговлю");
        }
        market.configurePair(instruments, stockFutures);
    }

    public synchronized void stopCapture() throws IOException {
        if (repo != null && repo.active() != null) {
            throw new IllegalStateException("Сначала закройте брокерскую позицию и дождитесь сверки заявок");
        }
        armed = false;
        sandboxCheckUntil = null;
        message = "Новые входы остановлены";
        refreshMessage();
        market.stop();
        LOG.info("Entry checks for capture: checked={}, aboveThreshold={}, blockedByCosts={}, lastCandidate={}",
                checkedEntries, aboveThreshold, blockedByCosts, lastCandidate);
    }

    private void brokerMode() {
        if (mode == ExecutionMode.PAPER) {
            throw new IllegalStateException("Для брокерских заявок настройте SANDBOX или LIVE в .env");
        }
    }

    private void refreshMessage() {
        var old = view;
        view = new OrderExecutionDto(mode, armed, message, old.position(), old.orders(), old.unresolved(), old.report(), entryStats());
    }

    @Scheduled(fixedDelay = 1000)
    public synchronized void advance() {
        if (repo == null) {
            return;
        }
        try {
            repo.exclusively(() -> {
                var active = repo.active();
                if (active != null && (active.mode() != mode || !active.account().equals(account))) {
                    armed = false;
                    message = "Открытая запись относится к другому контуру или счёту. Восстановите его настройки для сверки";
                } else {
                    act(active, Instant.now());
                }
                snapshot();
            });
        } catch (StatusRuntimeException e) {
            armed = false;
            message = "Брокер не подтвердил операцию · " + e.getStatus().getCode();
            reloadAfterError();
        } catch (Exception e) {
            armed = false;
            message = "Ордерный контур приостановлен · " + e.getClass().getSimpleName();
            LOG.warn("Order loop failed: {}", e.getClass().getSimpleName());
            reloadAfterError();
        }
    }

    private void reloadAfterError() {
        try {
            snapshot();
        } catch (RuntimeException ignored) {
            var old = view;
            view = new OrderExecutionDto(mode, false, message, old.position(), old.orders(), true, old.report(), entryStats());
        }
    }

    private void act(PairPositionEntity active, Instant now) {
        var input = market.tradingInput();
        if (input.market() != null && input.market() != entrySession) {
            entrySession = input.market();
            lastCheckedAt = null;
            checkedEntries = 0;
            aboveThreshold = 0;
            blockedByCosts = 0;
            lastCandidate = null;
            expectedGross = null;
            entryCosts = null;
        }
        if (sandboxCheckUntil != null && (!armed || active != null && active.phase() == PositionPhase.CLOSING)) {
            sandboxCheckUntil = null;
            armed = false;
        }
        if (active == null) {
            if (sandboxCheckUntil != null && !now.isBefore(sandboxCheckUntil)) {
                sandboxCheckUntil = null;
                armed = false;
                message = "Проверка SANDBOX завершена. Подходящие стаканы не появились за минуту";
            }
            if (closeRequested) {
                closeRequested = false;
                message = "Брокерская позиция закрыта";
            }
            enter(input, now);
            return;
        }
        var tickets = repo.tickets(active.id());
        var unsettled = tickets.stream().filter(ticket -> !ticket.status().terminal()).findFirst().orElse(null);
        if (unsettled != null) {
            reconcile(unsettled, now);
            return;
        }
        if (closeRequested || active.phase() == PositionPhase.OPENING
                && (!armed || Duration.between(active.createdAt(), now).compareTo(OPENING_TIMEOUT) > 0)) {
            repo.phase(active.id(), PositionPhase.CLOSING);
            closeRequested = false;
            return;
        }
        switch (active.phase()) {
            case OPENING -> openLegs(active, tickets, input, now);
            case OPEN -> {
                if (sandboxCheckUntil != null) {
                    sandboxCheckUntil = null;
                    armed = false;
                    repo.phase(active.id(), PositionPhase.CLOSING);
                    message = "Тестовый вход исполнен, закрываем пару";
                    return;
                }
                var assessment = input.assessment();
                boolean converged = matchesPair(active, input.market()) && assessment != null && assessment.fresh()
                        && PairTradingStrategy.recent(assessment, now) && assessment.score() != null
                        && (active.plan().longFirst() ? assessment.score() >= -0.5 : assessment.score() <= 0.5);
                boolean stopLoss;
                if (active.plan().shortLeg().future()) {
                    var net = input.connected()
                            ? StockFutureScreenerService.liquidationNet(input.market(), active.plan(), tickets, now, feeBps) : null;
                    converged = net != null && StockFutureScreenerService.profitable(net, tickets);
                    var leg = active.plan().longLeg();
                    var state = input.market() == null ? null : input.market().instrument(leg.uid());
                    stopLoss = net != null && state != null
                            && net <= -0.005 * leg.limit().doubleValue() * leg.lots() * state.instrument().lot();
                } else {
                    stopLoss = input.connected() && belowLossLimit(active, input.market(), now);
                }
                if (converged || stopLoss || Duration.between(active.createdAt(), now).compareTo(HOLD_TIMEOUT) >= 0) {
                    repo.phase(active.id(), PositionPhase.CLOSING);
                    message = stopLoss ? "Сработал лимит потерь" : converged
                            ? "Спред сошёлся, закрытие позиции" : "Истёк лимит времени позиции";
                }
            }
            case CLOSING -> closeLegs(active, tickets, input, now);
            case CLOSED -> { }
        }
    }

    private void enter(MarketCaptureService.TradingInput input, Instant now) {
        if (!armed || now.isBefore(nextEntryCheck)) {
            return;
        }
        boolean sandboxCheck = sandboxCheckUntil != null;
        if (!input.connected()) {
            if (!sandboxCheck) {
                message = "Ожидаем подключение рыночного потока";
            }
            return;
        }
        var assessment = input.assessment();
        PairTradePlan plan;
        if (input.stockFutures()) {
            if (mode != ExecutionMode.SANDBOX) {
                armed = false;
                message = "Заявки по связке акция — фьючерс доступны в SANDBOX";
                return;
            }
            if (sandboxCheck) {
                sandboxCheckUntil = null;
                armed = false;
                message = "Для связки акция — фьючерс используйте вход по сигналу";
                return;
            }
            var candidate = input.futures().stream().filter(row -> row.plan() != null
                    && StockFutureScreenerService.canEnter(input.market(), row.plan(), now)).findFirst().orElse(null);
            plan = candidate == null ? null : candidate.plan();
            message = candidate == null ? "Ожидаем сигнал по акции и фьючерсу"
                    : candidate.row().stock() + " / " + candidate.row().future() + " · сигнал";
        } else if (sandboxCheck) {
            plan = strategy.sandboxCheckEntry(input.market(), assessment == null || assessment.score() == null
                    || assessment.score() < 0, now);
        } else {
            var decision = strategy.evaluateEntry(input.market(), assessment, now);
            rememberDecision(assessment, decision, now);
            message = decision.outcome().description();
            plan = decision.plan();
        }
        if (plan == null) {
            return;
        }
        nextEntryCheck = now.plusSeconds(10);
        if (repo.attemptsToday() >= maxDailyEntries) {
            sandboxCheckUntil = null;
            armed = false;
            message = "Достигнут дневной лимит входов";
            if (!sandboxCheck) {
                lastCandidate = message;
            }
            return;
        }
        if (!gateway.canOpen(plan)) {
            if (sandboxCheck) {
                sandboxCheckUntil = null;
                armed = false;
            }
            message = "Брокерский лимит или существующие позиции и заявки блокируют вход";
            if (!sandboxCheck) {
                lastCandidate = message;
            }
            return;
        }
        repo.create(mode, account, plan);
        message = "План пары сохранён, ожидаем свежий стакан для первой заявки";
    }

    private void rememberDecision(Assessment assessment, EntryDecision decision, Instant now) {
        if (assessment == null || !assessment.fresh() || assessment.score() == null
                || !PairTradingStrategy.recent(assessment, now)
                || assessment.evaluatedAt().equals(lastCheckedAt)) {
            return;
        }
        lastCheckedAt = assessment.evaluatedAt();
        checkedEntries++;
        if (Math.abs(assessment.score()) < 2) {
            return;
        }
        aboveThreshold++;
        if (decision.outcome() == EntryOutcome.ENTRY_COSTS) {
            blockedByCosts++;
        }
        lastCandidate = decision.outcome().description();
        expectedGross = decision.expectedGross();
        entryCosts = decision.costs();
    }

    private EntryStatsDto entryStats() {
        return new EntryStatsDto(checkedEntries, aboveThreshold, blockedByCosts, lastCandidate, expectedGross, entryCosts);
    }

    private void openLegs(PairPositionEntity pair, List<OrderEntity> tickets, MarketCaptureService.TradingInput input, Instant now) {
        var sell = pair.plan().shortLeg();
        var buy = pair.plan().longLeg();
        if (tickets.stream().anyMatch(ticket -> ticket.entry() && ticket.filled() != ticket.leg().lots())) {
            armed = false;
            repo.phase(pair.id(), PositionPhase.CLOSING);
            message = "Неполный вход. Закрываем только подтверждённый остаток";
            return;
        }
        if (tickets.size() == 2) {
            repo.phase(pair.id(), PositionPhase.OPEN);
            message = "Обе стороны пары подтверждены брокером";
            return;
        }
        if (!input.connected() || !matchesPair(pair, input.market())) {
            return;
        }
        if (tickets.isEmpty()) {
            var refreshed = sell.future() ? input.futures().stream()
                    .map(StockFutureScreenerService.Assessment::plan)
                    .filter(plan -> plan != null && plan.shortLeg().uid().equals(sell.uid())
                            && plan.longLeg().uid().equals(buy.uid()))
                    .findFirst().orElse(null)
                    : sandboxCheckUntil != null
                    ? strategy.sandboxCheckEntry(input.market(), pair.plan().longFirst(), now)
                    : strategy.entry(input.market(), input.assessment(), now);
            if (refreshed == null || refreshed.longFirst() != pair.plan().longFirst()
                    || refreshed.longLeg().lots() < buy.lots() || refreshed.shortLeg().lots() < sell.lots()) {
                repo.phase(pair.id(), PositionPhase.CLOSING);
                message = "Сигнал изменился до отправки первой заявки";
                return;
            }
        } else {
            int lot = input.market().instrument(sell.uid()).instrument().lot();
            if (lot <= 0 || !gateway.matchesExposure(pair.plan(), 0, -Math.multiplyExact(sell.lots(), lot))) {
                message = "Ожидаем подтверждения короткой стороны перед второй заявкой";
                return;
            }
        }
        OrderLeg planned = tickets.isEmpty() ? sell : buy;
        var current = OrderBookRiskService.price(input.market(), planned.uid(), planned.side(), planned.lots(), now);
        if (current == null) {
            return;
        }
        boolean acceptable = planned.side() == OrderSide.BUY ? current.limit().compareTo(planned.limit()) <= 0
                : current.limit().compareTo(planned.limit()) >= 0;
        if (!acceptable) {
            repo.phase(pair.id(), PositionPhase.CLOSING);
            message = "Цена вышла за пределы плана пары";
            return;
        }
        // The account lookup can outlive the quote used for the first check.
        var fresh = market.tradingInput();
        if (fresh.connected() && matchesPair(pair, fresh.market())) {
            var checkedAt = Instant.now();
            if (sell.future() && tickets.isEmpty() && !StockFutureScreenerService.canEnter(fresh.market(), pair.plan(), checkedAt)) {
                return;
            }
            var quote = OrderBookRiskService.price(fresh.market(), current.uid(), current.side(), current.lots(), checkedAt);
            if (quote != null && (quote.side() == OrderSide.BUY ? quote.limit().compareTo(planned.limit()) <= 0
                    : quote.limit().compareTo(planned.limit()) >= 0)) {
                submit(pair, quote, true);
            }
        }
    }

    private void closeLegs(PairPositionEntity pair, List<OrderEntity> tickets, MarketCaptureService.TradingInput input, Instant now) {
        var shortLeg = pair.plan().shortLeg();
        var longLeg = pair.plan().longLeg();
        long shortExposure = exposure(tickets, shortLeg.uid());
        long longExposure = exposure(tickets, longLeg.uid());
        if (shortExposure > 0 || longExposure < 0) {
            armed = false;
            throw new IllegalStateException("Обнаружен неожиданный знак остатка");
        }
        if (shortExposure == 0 && longExposure == 0) {
            if (tickets.stream().anyMatch(ticket -> ticket.filled() > 0) && !gateway.matchesExposure(pair.plan(), 0, 0)) {
                message = "Подтверждаем нулевой остаток на счёте";
                return;
            }
            repo.phase(pair.id(), PositionPhase.CLOSED);
            message = "Брокерская позиция закрыта";
            return;
        }
        if (!input.connected()) {
            message = "Для закрытия остатка ожидаем свежие рыночные данные";
            return;
        }
        var market = input.market();
        var buyState = market == null ? null : market.instrument(longLeg.uid());
        var sellState = market == null ? null : market.instrument(shortLeg.uid());
        if (buyState == null || sellState == null || buyState.instrument().lot() <= 0 || sellState.instrument().lot() <= 0) {
            message = "Для закрытия нужны оба тикера пары в активном потоке";
            return;
        }
        if (!gateway.matchesExposure(pair.plan(), Math.multiplyExact(longExposure, buyState.instrument().lot()),
                Math.multiplyExact(shortExposure, sellState.instrument().lot()))) {
            message = "Сверка остатка с брокером · автоматическое закрытие приостановлено";
            return;
        }
        if (closeLeg(pair, tickets, market, shortLeg, shortExposure, now)) {
            return;
        }
        closeLeg(pair, tickets, market, longLeg, longExposure, now);
    }

    private static boolean belowLossLimit(PairPositionEntity position, MarketState market, Instant now) {
        var buy = position.plan().longLeg();
        var sell = position.plan().shortLeg();
        var exitLong = OrderBookRiskService.price(market, buy.uid(), OrderSide.SELL, buy.lots(), now);
        var exitShort = OrderBookRiskService.price(market, sell.uid(), OrderSide.BUY, sell.lots(), now);
        if (exitLong == null || exitShort == null) {
            return false;
        }
        double longUnits = (double) buy.lots() * market.instrument(buy.uid()).instrument().lot();
        double shortUnits = (double) sell.lots() * market.instrument(sell.uid()).instrument().lot();
        double gross = buy.limit().doubleValue() * longUnits + sell.limit().doubleValue() * shortUnits;
        double estimatedChange = exitLong.limit().subtract(buy.limit()).doubleValue() * longUnits
                + sell.limit().subtract(exitShort.limit()).doubleValue() * shortUnits;
        return estimatedChange <= -gross * 0.005;
    }

    private boolean closeLeg(PairPositionEntity pair, List<OrderEntity> tickets, MarketState market, OrderLeg entry, long exposure, Instant now) {
        if (exposure == 0) {
            return false;
        }
        var attempts = tickets.stream().filter(ticket -> !ticket.entry() && ticket.leg().uid().equals(entry.uid())).toList();
        if (attempts.size() >= MAX_EXIT_ATTEMPTS) {
            armed = false;
            message = "Лимит попыток закрытия · проверьте подтверждённый остаток на счёте";
            return false;
        }
        if (!attempts.isEmpty() && now.isBefore(attempts.getLast().createdAt().plusSeconds(3))) {
            return false;
        }
        var close = OrderBookRiskService.price(market, entry.uid(), exposure > 0 ? OrderSide.SELL : OrderSide.BUY, Math.abs(exposure), Instant.now());
        if (close == null) {
            message = "Закрытие ожидает подходящий стакан · " + entry.ticker();
            return false;
        }
        submit(pair, close, false);
        return true;
    }

    private void submit(PairPositionEntity pair, OrderLeg leg, boolean entry) {
        var ticket = repo.reserve(pair.id(), leg, entry);
        // The durable ID is allocated before any RPC. An ambiguous reply is reconciled, never resent.
        repo.confirm(ticket, gateway.submit(ticket));
    }

    private void reconcile(OrderEntity order, Instant now) {
        if (order.id().equals(lastStatusId) && now.isBefore(nextStatus)) {
            return;
        }
        lastStatusId = order.id();
        nextStatus = now.plusSeconds(now.isAfter(order.createdAt().plusSeconds(10)) ? 5 : 1);
        var state = gateway.status(order);
        repo.confirm(order, state);
        if (!state.status().terminal() && state.brokerId() != null && !state.brokerId().isBlank()
                && now.isAfter(order.createdAt().plusSeconds(3)) && !now.isBefore(nextCancel)) {
            nextCancel = now.plusSeconds(5);
            gateway.cancel(new OrderEntity(order.id(), order.positionId(), order.leg(), order.entry(), state.status(),
                    state.filled(), state.brokerId(), order.createdAt(), state.averagePrice(), state.commission()));
        }
        message = state.status().terminal() ? "Состояние заявки сверено" : "Ожидаем окончательный результат заявки";
    }

    private void snapshot() {
        var active = repo.active();
        var orders = repo.recent(mode, account);
        var openOrders = active == null ? List.<OrderEntity>of() : repo.tickets(active.id());
        PositionRowDto position = active == null ? null : new PositionRowDto(active.id().toString(), active.phase(),
                active.plan().longLeg().ticker(), exposure(openOrders, active.plan().longLeg().uid()),
                active.plan().shortLeg().ticker(), exposure(openOrders, active.plan().shortLeg().uid()));
        boolean blocked = active != null && (active.mode() != mode || !active.account().equals(account)
                || openOrders.stream().anyMatch(row -> !row.status().terminal()));
        var report = OrderReportingService.report(repo.closed(mode, account, 20));
        view = new OrderExecutionDto(mode, armed, message, position, orders.stream().map(row -> new OrderRowDto(row.id().toString(),
                row.leg().ticker(), row.leg().side(), row.entry(), row.leg().lots(), row.filled(), row.leg().limit(),
                row.status(), row.brokerId(), row.createdAt().toString(), row.averagePrice(),
                OrderReportingService.executedValue(row), row.commission(), row.leg().future())).toList(), blocked, report, entryStats());
    }

    private static boolean matchesPair(PairPositionEntity position, MarketState market) {
        if (position.plan().shortLeg().future()) {
            var future = market == null ? null : market.instrument(position.plan().shortLeg().uid());
            return future != null && future.instrument().future() != null
                    && future.instrument().future().shareUid().equals(position.plan().longLeg().uid())
                    && market.instrument(position.plan().longLeg().uid()) != null;
        }
        return market != null && market.instruments().size() >= 2
                && market.instruments().get(0).instrument().uid().equals(
                        (position.plan().longFirst() ? position.plan().longLeg() : position.plan().shortLeg()).uid())
                && market.instruments().get(1).instrument().uid().equals(
                        (position.plan().longFirst() ? position.plan().shortLeg() : position.plan().longLeg()).uid());
    }

    private static long exposure(List<OrderEntity> tickets, String uid) {
        return tickets.stream().filter(ticket -> ticket.leg().uid().equals(uid)).mapToLong(ticket ->
                ticket.leg().side() == OrderSide.BUY ? ticket.filled() : -ticket.filled()).sum();
    }

    @Override
    public synchronized void close() throws Exception {
        armed = false;
        if (gateway != null) {
            gateway.close();
        }
        if (repo != null) {
            repo.close();
        }
    }
}
