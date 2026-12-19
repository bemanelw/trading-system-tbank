package com.chernyugov.trading.service.rebalance;

import org.springframework.stereotype.Component;

import java.io.IOException;
import java.time.LocalDate;
import java.util.Set;

import static com.chernyugov.trading.service.rebalance.MoexIssClient.Release;

/** Confined to the monitor worker. Never advance the cursor after a failed lookup. */
@Component
final class IndexNewsFeed {
    record Update(Release release, LocalDate effective, Set<String> current, Set<String> entrants, String issue) {}

    private final MoexIssClient iss;
    private Release head;
    private Release latest;
    private int incrementalPolls;

    IndexNewsFeed(MoexIssClient iss) { this.iss = iss; }

    Update poll(LocalDate today) throws IOException, InterruptedException {
        var stop = incrementalPolls < 11 ? head : null;
        var page = iss.news(0);
        var first = page.getFirst();
        int offset = 0;
        Release selected = null;
        search: while (true) {
            for (var item : page) {
                if (item.equals(stop)) {
                    selected = latest;
                    break search;
                }
                if (LocalDate.parse(item.published().substring(0,10)).isBefore(today.minusDays(35))) break search;
                if (MoexAnnouncementParser.candidate(item.title())) {
                    selected = item;
                    break search;
                }
            }
            offset += page.size();
            if (offset >= 5000) throw new IOException("Не удалось полностью проверить ленту");
            Thread.sleep(150);
            page = iss.news(offset);
        }
        Update next = selected == null ? null : read(selected, today);
        head = first;
        latest = selected;
        incrementalPolls = stop == null ? 0 : incrementalPolls + 1;
        return next;
    }

    private Update read(Release item, LocalDate today) throws IOException, InterruptedException {
        var html = iss.body(item.id());
        LocalDate effective = null;
        try {
            var decision = MoexAnnouncementParser.parse(html);
            effective = decision.effective();
            if (!effective.isAfter(today)) return null;
            if (effective.isAfter(today.plusDays(60))) throw new IllegalStateException("Проверьте дату пересмотра IMOEX");
            if (decision.additions().isEmpty())
                return new Update(item, effective, Set.of(), Set.of(), null);
            var members = iss.members();
            if (members.date().isBefore(today.minusDays(10)) || members.date().isAfter(today))
                throw new IllegalStateException("Нет актуального состава IMOEX");
            var symbols = MoexAnnouncementParser.resolve(decision.additions(), iss.securities());
            if (symbols.stream().anyMatch(members.symbols()::contains))
                throw new IllegalStateException("Объявление расходится с текущим составом IMOEX");
            return new Update(item, effective, members.symbols(), symbols, null);
        } catch (IllegalStateException ex) {
            return new Update(item, effective, Set.of(), Set.of(), ex.getMessage());
        }
    }
}
