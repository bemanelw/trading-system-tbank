package com.chernyugov.trading.service.rebalance;

import com.chernyugov.trading.config.LocalSettings;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

import java.time.*;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

@Service
public final class RebalanceMonitor {
    private static final Logger LOG = LoggerFactory.getLogger(RebalanceMonitor.class);
    private static final ZoneId MSK = ZoneId.of("Europe/Moscow");
    private static final Duration NEWS_INTERVAL = Duration.ofMinutes(5);
    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().daemon().name("imoex-news").factory());
    private final IndexNewsFeed feed;
    private final RebalanceScreenerService screener;
    private final boolean enabled;
    private final int budget;
    private volatile Status status;
    private IndexNewsFeed.Update current;
    private Instant checked;
    private Instant retryAt = Instant.MIN;

    public record Status(String state, String message, Long checked, String link, String published,
                         String effective, Set<String> symbols, int budget, Long priced,
                         RebalanceScreenerService.Snapshot quote) {}

    public RebalanceMonitor(IndexNewsFeed feed, RebalanceScreenerService screener,
                            @Value("${terminal.monitor:true}") boolean enabled) throws java.io.IOException {
        this.feed = feed;
        this.screener = screener;
        this.enabled = enabled;
        this.budget = enabled ? Integer.parseInt(LocalSettings.value("IMOEX_BUDGET_RUB","200000")) : 200000;
        if (budget<10000 || budget>200000) throw new IllegalArgumentException("IMOEX_BUDGET_RUB должен быть от 10000 до 200000");
        publish(enabled ? "LOADING" : "OFFLINE", enabled ? "Проверяем публикации Мосбиржи" : "Автономный повтор", null);
    }

    @EventListener(ApplicationReadyEvent.class)
    public void start() {
        if (enabled) worker.scheduleWithFixedDelay(this::tick,0,10,TimeUnit.SECONDS);
    }

    @PreDestroy public void stop() { worker.shutdownNow(); }

    public Status status() {
        Status s = status;
        if (s.quote()!=null && (s.priced()<System.currentTimeMillis()-15_000
                || !LocalDate.parse(s.effective()).isAfter(LocalDate.now(MSK))))
            return new Status("WAITING","Обновляем котировки",s.checked(),s.link(),s.published(),s.effective(),
                    s.symbols(),budget,null,null);
        return s;
    }

    void tick() {
        if (Instant.now().isBefore(retryAt)) return;
        LocalDate today = LocalDate.now(MSK);
        try {
            if (checked==null || checked.plus(NEWS_INTERVAL).isBefore(Instant.now())
                    || current!=null && current.effective()!=null && !current.effective().isAfter(today)) {
                current = feed.poll(today);
                checked = Instant.now();
                if (current==null) publish("IDLE","Нет объявленных пересмотров",null);
                else if (current.issue()!=null) publish("REVIEW",current.issue(),null);
                else if (current.entrants().isEmpty()) publish("UNCHANGED","Новых акций нет",null);
                else publish("PRICING","Получаем стаканы",null);
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return;
        } catch (Exception ex) {
            current = null;
            checked = null;
            publish("ERROR","Не удалось проверить сообщения биржи. Повторим через минуту",null);
            LOG.warn("Ошибка проверки MOEX ISS",ex);
            retryAt = Instant.now().plusSeconds(60);
            return;
        }
        if (current==null || current.entrants().isEmpty()) return;
        try {
            var quote = screener.automatic(current.current(),current.entrants(),current.effective(),budget);
            boolean valid = quote.plan().executable();
            publish(valid ? "PLAN" : "SKIP", valid ? "Расчёт по текущим ценам" : quote.plan().reason(),quote);
        } catch (IllegalArgumentException | IllegalStateException ex) {
            publish("WAITING",ex.getMessage(),null);
        } catch (Exception ex) {
            publish("WAITING","Не удалось получить котировки",null);
            LOG.warn("Ошибка расчёта позиции IMOEX",ex);
        }
    }

    private void publish(String state, String message, RebalanceScreenerService.Snapshot quote) {
        var item = current==null ? null : current.release();
        var next = new Status(state,message,checked==null ? null : checked.toEpochMilli(),
                item==null ? null : item.link(),item==null ? null : item.published(),
                current==null || current.effective()==null ? null : current.effective().toString(),
                current==null ? Set.of() : current.entrants(),budget,quote==null ? null : quote.oldestBookMillis(),quote);
        if (status==null || !status.state().equals(state) || !status.symbols().equals(next.symbols()))
            LOG.info("IMOEX {} {} {} {}",state,next.effective(),next.symbols(),message);
        status=next;
    }
}
