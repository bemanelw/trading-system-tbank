package com.chernyugov.trading.service.rebalance;

import com.chernyugov.trading.dto.RebalanceReplayDto;
import com.chernyugov.trading.dto.RebalanceReplayDto.*;
import com.chernyugov.trading.entity.RebalanceEvent;
import com.chernyugov.trading.repository.RebalanceRepository;
import com.chernyugov.trading.service.strategy.IndexRebalanceStrategy;
import com.chernyugov.trading.service.strategy.IndexRebalanceStrategy.Quote;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;

import static com.chernyugov.trading.service.strategy.IndexRebalanceStrategy.POINT_RUB;

/** Pure simulation. No broker, scheduled jobs or shared playback clock. */
@Service
public final class RebalanceReplayService {
    public enum Tariff {
        TRADER(.0005, .0004, .001, .0002), INVESTOR(.003, .001, .001, .0002),
        STRESS(.003, .001, .003, .001);
        final double stockFee, futureFee, stockSlip, futureSlip;
        Tariff(double stockFee, double futureFee, double stockSlip, double futureSlip) {
            this.stockFee = stockFee;
            this.futureFee = futureFee;
            this.stockSlip = stockSlip;
            this.futureSlip = futureSlip;
        }
    }

    private final RebalanceRepository repository;
    private final IndexRebalanceStrategy strategy;

    public RebalanceReplayService(RebalanceRepository repository, IndexRebalanceStrategy strategy) {
        this.repository = repository;
        this.strategy = strategy;
    }

    public List<EventInfo> events() {
        return repository.events().reversed().stream().map(RebalanceReplayService::describe).toList();
    }

    private static EventInfo describe(RebalanceEvent e) {
        return new EventInfo(e.effective(), e.published(), e.entry(), e.exit(),
                e.stocks().stream().map(RebalanceEvent.Stock::ticker).toList(), e.contract(), e.link());
    }

    public RebalanceReplayDto replay(String effective, int budget, Tariff tariff) {
        var e = repository.get(effective);
        var quotes = e.stocks().stream().map(s -> new Quote(s.ticker(), s.lot(), s.price(), s.volume())).toList();
        var plan = strategy.plan(quotes, e.reference(), e.capacity(), budget);
        List<Frame> frames = new ArrayList<>();
        frames.add(new Frame(e.published(), "Биржа объявила включение", 0,0,0,0,0,0,0,0,List.of()));
        if (!plan.executable()) return new RebalanceReplayDto(describe(e), plan, frames);

        var purchases = new ArrayList<Fill>();
        double paid = 0, fees = 0;
        for (var h : plan.holdings()) {
            double price = h.price() * (1 + tariff.stockSlip);
            double cost = h.quantity() * price;
            double fee = cost * tariff.stockFee;
            paid += cost;
            fees += fee;
            purchases.add(new Fill(h.ticker(), "Покупка", h.quantity(), price, fee));
        }
        double stock = plan.nominal() - paid - fees;
        frames.add(new Frame(e.entry()+" 10:59", "Акции куплены", 0,0,stock,0,fees,0,stock,0,purchases));
        int n = plan.contracts();
        double sell = Math.floor(e.sell() * (1 - tariff.futureSlip) * 20) / 20;
        double openFee = sell * n * POINT_RUB * tariff.futureFee;
        double hedge = (sell - e.sell()) * n * POINT_RUB - openFee;
        frames.add(new Frame(e.entry()+" 11:29", "Хедж открыт", 0,0,stock,hedge,fees+openFee,0,stock+hedge,0,
                List.of(new Fill(e.contract(),"Продажа",n,sell,openFee))));

        for (var mark : e.days()) {
            boolean exit = mark.day().equals(e.exit());
            List<Fill> fills = new ArrayList<>();
            double value = 0, dividends = 0, closeFee = 0;
            for (int i=0; i<e.stocks().size(); i++) {
                var asset = e.stocks().get(i);
                long qty = plan.holdings().get(i).quantity();
                double px = mark.stocks().get(i);
                value += qty * px;
                for (var d : asset.dividends().entrySet()) {
                    if (mark.day().compareTo(d.getKey()) >= 0) dividends += qty * d.getValue();
                }
                if (exit) {
                    if (qty > asset.outVolume()/10) throw new IllegalStateException("Нет объёма для выхода из " + asset.ticker());
                    double execution = px * (1 - tariff.stockSlip);
                    double fee = execution * qty * tariff.stockFee;
                    closeFee += fee;
                    fills.add(new Fill(asset.ticker(), "Продажа", qty, execution, fee));
                }
            }
            stock = value * (exit ? 1 - tariff.stockSlip : 1) - paid - fees - closeFee + dividends;
            double cover = mark.future(), coverFee = 0;
            int remainder = 0;
            if (exit) {
                remainder = Math.max(0, n - e.coverCapacity());
                if (remainder > 0) {
                    if (!e.expires()) throw new IllegalStateException("Не хватает объёма для снятия хеджа");
                    cover = (cover * (n - remainder) + e.settlement() * remainder) / n;
                }
                cover = Math.ceil(cover * (1 + tariff.futureSlip) * 20) / 20;
                coverFee = cover * n * POINT_RUB * tariff.futureFee;
                fills.add(new Fill(e.contract(), remainder == 0 ? "Покупка" : "Покупка и экспирация (" + remainder + ")", n, cover, coverFee));
            }
            hedge = (sell - cover) * n * POINT_RUB - openFee - coverFee;
            double gain = 320_000 * (mark.fund() / e.fund() - 1);
            frames.add(new Frame(mark.day() + (exit ? " 17:59" : " · итог дня"), exit ? "Позиция закрыта" : "Позиция открыта",
                    (value/plan.nominal()-1)*100, (mark.index()/e.index()-1)*100, stock, hedge,
                    fees+openFee+closeFee+coverFee, dividends, stock+hedge, gain, fills));
        }
        return new RebalanceReplayDto(describe(e),plan,List.copyOf(frames));
    }
}
