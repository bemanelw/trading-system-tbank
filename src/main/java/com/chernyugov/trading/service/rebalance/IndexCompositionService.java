package com.chernyugov.trading.service.rebalance;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;

/** Display cache only. The strategy always verifies entrants against the exchange independently. */
@Service
public final class IndexCompositionService {
    public record Composition(String date, List<Stock> stocks) {}
    public record Stock(String ticker, String name, String weight) {}

    private final MoexIssClient client;
    private final boolean enabled;
    private Composition cached;
    private Instant retryAt = Instant.MIN;

    IndexCompositionService(MoexIssClient client, @Value("${terminal.monitor:true}") boolean enabled) {
        this.client = client;
        this.enabled = enabled;
    }

    public synchronized Composition current() {
        if (!enabled) throw new IllegalStateException("Доступна только история пересмотров");
        if (Instant.now().isAfter(retryAt)) {
            try {
                cached = client.composition();
                retryAt = Instant.now().plus(Duration.ofMinutes(15));
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Загрузка состава прервана");
            } catch (IOException | RuntimeException ex) {
                retryAt = Instant.now().plusSeconds(60);
                cached = null;
            }
        }
        if (cached == null) throw new IllegalStateException("Мосбиржа не вернула состав индекса");
        return cached;
    }
}
