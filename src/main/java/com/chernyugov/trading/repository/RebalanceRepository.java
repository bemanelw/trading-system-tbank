package com.chernyugov.trading.repository;

import com.chernyugov.trading.entity.RebalanceEvent;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Repository;

import java.io.IOException;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Repository
public class RebalanceRepository {
    private final Map<String, RebalanceEvent> archive = new LinkedHashMap<>();

    public RebalanceRepository(ObjectMapper mapper) throws IOException {
        try (var stream = new ClassPathResource("rebalance/events.json").getInputStream()) {
            for (var event : mapper.readValue(stream, RebalanceEvent[].class)) {
                validate(event);
                if (archive.putIfAbsent(event.effective(), event) != null)
                    throw new IOException("Повтор пересмотра " + event.effective());
            }
        }
    }

    private static void validate(RebalanceEvent e) throws IOException {
        LocalDate first = LocalDate.parse(e.entry());
        LocalDate end = LocalDate.parse(e.exit());
        if (!first.isAfter(LocalDate.parse(e.published().substring(0, 10))) || !first.isBefore(end)
                || !end.isBefore(LocalDate.parse(e.effective())) || e.stocks().isEmpty()
                || e.days().isEmpty() || !e.days().getLast().day().equals(e.exit())
                || !e.link().matches("https://www.moex.com/n[0-9]+") || e.fund() <= 0 || e.index() <= 0)
            throw new IOException("Некорректное событие " + e.effective());
        LocalDate previous = first.minusDays(1);
        for (var m : e.days()) {
            var day = LocalDate.parse(m.day());
            if (!day.isAfter(previous) || m.stocks().size() != e.stocks().size()
                    || m.stocks().stream().anyMatch(price -> price <= 0)
                    || m.future() <= 0 || m.fund() <= 0 || m.index() <= 0)
                throw new IOException("Некорректная сессия " + m.day());
            previous = day;
        }
    }

    public List<RebalanceEvent> events() { return List.copyOf(archive.values()); }

    public RebalanceEvent get(String effective) {
        var event = archive.get(effective);
        if (event == null) throw new IllegalArgumentException("Пересмотр отсутствует в архиве");
        return event;
    }
}
