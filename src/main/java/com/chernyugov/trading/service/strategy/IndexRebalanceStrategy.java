package com.chernyugov.trading.service.strategy;

import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

@Service
public final class IndexRebalanceStrategy {
    public static final int MAX_BUDGET = 200_000;
    public static final double POINT_RUB = 10;
    public record Quote(String ticker, int lot, double price, long shares) {}
    public record Holding(String ticker, int lot, long quantity, double price, double participation) {}
    public record Plan(List<Holding> holdings, double nominal, int contracts, double mismatch,
                       double participation, String grade, String reason) {
        public boolean executable() { return contracts > 0; }
    }

    public List<String> additions(Set<String> current, Set<String> announced) {
        if (current.isEmpty() || announced.isEmpty()) throw new IllegalArgumentException("Нужны оба состава индекса");
        return announced.stream().filter(t -> !current.contains(t)).sorted().toList();
    }

    // Capacity is expressed in contracts after the participation limit.
    public Plan plan(List<Quote> entrants, double future, int capacity, int budget) {
        if (budget < 10_000 || budget > MAX_BUDGET) throw new IllegalArgumentException("Бюджет от 10 до 200 тыс. ₽");
        if (entrants.isEmpty()) return skip("Новых акций нет");
        if (!(future > 0 && Double.isFinite(future)) || capacity <= 0) return skip("Нет ликвидного хеджа");
        if (entrants.stream().map(Quote::ticker).distinct().count() != entrants.size())
            throw new IllegalArgumentException("Повтор тикера");
        var holdings = new ArrayList<Holding>();
        double nominal = 0, peak = 0;
        for (var q : entrants) {
            if (!(q.price > 0 && Double.isFinite(q.price)) || q.shares <= 0 || q.lot <= 0)
                return skip("Нет котировки или объёма " + q.ticker);
            long count = (long) Math.min(q.shares / 10, budget / (entrants.size() * 1.01 * q.price)) / q.lot * q.lot;
            if (count < q.lot) return skip("Не помещается один лот " + q.ticker);
            double participation = (double) count / q.shares;
            peak = Math.max(peak, participation);
            nominal += count * q.price;
            holdings.add(new Holding(q.ticker, q.lot, count, q.price, participation));
        }
        int n = (int) Math.min(capacity, Math.rint(nominal / (POINT_RUB * future)));
        if (n <= 0) return skip("Недостаточно капитала для одного контракта");
        double mismatch = Math.abs(n * POINT_RUB * future / nominal - 1);
        if (mismatch > .30) return skip("Остаточная позиция превышает 30%");
        String grade = peak <= .01 && mismatch <= .05 ? "Топовый"
                : peak <= .03 && mismatch <= .10 ? "Отличный"
                : peak <= .05 && mismatch <= .15 ? "Хороший" : "Базовый";
        return new Plan(List.copyOf(holdings), nominal, n, mismatch, peak, grade,
                String.format(Locale.forLanguageTag("ru"), "Макс. участие %.2f%% · расхождение хеджа %.2f%%",
                        100 * peak, 100 * mismatch));
    }

    private static Plan skip(String reason) {
        return new Plan(List.of(), 0, 0, 0, 0, "Пропуск", reason);
    }
}
