package com.chernyugov.trading.service.rebalance;

import com.chernyugov.trading.config.LocalSettings;
import com.chernyugov.trading.service.marketdata.MarketState;
import com.chernyugov.trading.service.strategy.IndexRebalanceStrategy;
import com.chernyugov.trading.service.strategy.IndexRebalanceStrategy.Quote;
import com.chernyugov.trading.service.tbank.TinkoffGrpcChannelFactory;
import io.grpc.StatusRuntimeException;
import org.springframework.stereotype.Service;
import ru.tinkoff.piapi.contract.v1.*;

import java.io.IOException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;

@Service
public final class RebalanceScreenerService {
    public record Request(Set<String> current, Set<String> announced, String effective, String contract, int budget) {}
    public record Snapshot(List<String> added, String contract, double bid, IndexRebalanceStrategy.Plan plan,
                           long oldestBookMillis) {}
    private static final ZoneId MSK = ZoneId.of("Europe/Moscow");
    private final IndexRebalanceStrategy strategy;

    public RebalanceScreenerService(IndexRebalanceStrategy strategy) { this.strategy = strategy; }

    public Snapshot scan(Request input) throws IOException {
        return scan(input, false);
    }

    Snapshot automatic(Set<String> current, Set<String> entrants, LocalDate effective, int budget) throws IOException {
        var proposed = new java.util.HashSet<>(current);
        proposed.addAll(entrants);
        return scan(new Request(current, proposed, effective.toString(), null, budget), true);
    }

    private Snapshot scan(Request input, boolean autoContract) throws IOException {
        validate(input.current());
        validate(input.announced());
        var added = strategy.additions(input.current(), input.announced());
        if (added.isEmpty()) return new Snapshot(added, "", 0, strategy.plan(List.of(), 0, 0, input.budget()), 0);
        if (added.size()>10) throw new IllegalArgumentException("Проверьте составы, больше 10 новых акций");
        var today = LocalDate.now(MSK);
        LocalDate effective;
        try {
            effective = LocalDate.parse(input.effective() == null ? "" : input.effective());
        } catch (java.time.DateTimeException e) {
            throw new IllegalArgumentException("Укажите дату вступления состава в силу");
        }
        if (!effective.isAfter(today)) throw new IllegalArgumentException("Для прошедших событий используйте архив");
        if (!autoContract && (input.contract()==null || !input.contract().matches("MM[HMUZ][0-9]")))
            throw new IllegalArgumentException("Укажите тикер мини-фьючерса на IMOEX");
        String token = LocalSettings.required("TINVEST_READ_ONLY_TOKEN");
        var channel = TinkoffGrpcChannelFactory.create(false, token, "trading-system-tbank-index").build();
        try {
            var directory = InstrumentsServiceGrpc.newBlockingStub(channel).withDeadlineAfter(15, TimeUnit.SECONDS);
            var market = MarketDataServiceGrpc.newBlockingStub(channel).withDeadlineAfter(20, TimeUnit.SECONDS);
            var contract = autoContract ? nearest(directory.futures(InstrumentsRequest.newBuilder()
                    .setInstrumentStatus(InstrumentStatus.INSTRUMENT_STATUS_BASE).build()).getInstrumentsList(), effective)
                    : directory.futureBy(byTicker(input.contract(), "SPBFUT")).getInstrument();
            var lastTrade = Instant.ofEpochSecond(contract.getLastTradeDate().getSeconds()).atZone(MSK).toLocalDate();
            if (!contract.getSellAvailableFlag() || contract.getLot()!=1 || lastTrade.isBefore(effective.minusDays(1)))
                throw new IllegalArgumentException("Проверьте доступность и срок контракта");
            var quotes = new ArrayList<Quote>();
            long oldest = Long.MAX_VALUE;
            for (String ticker : added) {
                var asset = directory.shareBy(byTicker(ticker, "TQBR")).getInstrument();
                if (!asset.getApiTradeAvailableFlag() || !asset.getBuyAvailableFlag() || !"rub".equalsIgnoreCase(asset.getCurrency()))
                    throw new IllegalArgumentException("Покупка недоступна для " + ticker);
                var book = book(market, asset.getUid(), ticker);
                oldest = Math.min(oldest, book.getOrderbookTs().getSeconds());
                var ask = book.getAsks(0);
                quotes.add(new Quote(ticker, asset.getLot(), MarketState.price(ask.getPrice()),
                        Math.multiplyExact(ask.getQuantity(), asset.getLot())));
            }
            var future = book(market, contract.getUid(), contract.getTicker());
            oldest = Math.min(oldest, future.getOrderbookTs().getSeconds());
            long age = Instant.now().getEpochSecond() - oldest;
            if (age > 15 || age < -2) throw new IllegalStateException("Данные устарели. Нужны стаканы не старше 15 секунд");
            var bid = future.getBids(0);
            double price = MarketState.price(bid.getPrice());
            return new Snapshot(added, contract.getTicker(), price, strategy.plan(quotes, price,
                    Math.toIntExact(bid.getQuantity()/10), input.budget()), oldest*1000);
        } catch (StatusRuntimeException e) {
            throw new IllegalStateException("Т-Инвестиции · " + e.getStatus().getCode() + ". Проверьте тикеры и токен чтения");
        } finally {
            channel.shutdownNow();
        }
    }

    static Future nearest(List<Future> catalog, LocalDate effective) {
        return catalog.stream().filter(f->f.getTicker().matches("MM[HMUZ][0-9]") && f.getLot()==1
                        && f.getClassCode().equals("SPBFUT") && f.getCurrency().equalsIgnoreCase("rub")
                        && f.getApiTradeAvailableFlag() && f.getSellAvailableFlag() && f.getBuyAvailableFlag()
                        && f.hasLastTradeDate() && !Instant.ofEpochSecond(f.getLastTradeDate().getSeconds())
                        .atZone(MSK).toLocalDate().isBefore(effective.minusDays(1)))
                .min(Comparator.comparingLong(f->f.getLastTradeDate().getSeconds()))
                .orElseThrow(()->new IllegalStateException("Нет доступного мини-фьючерса до даты выхода"));
    }

    private static void validate(Set<String> symbols) {
        if (symbols==null || symbols.size()>100 || symbols.stream().anyMatch(t -> t==null || !t.matches("[A-Z0-9]{1,12}")))
            throw new IllegalArgumentException("Ожидается до 100 тикеров в каждом составе");
    }

    private static InstrumentRequest byTicker(String ticker, String board) {
        return InstrumentRequest.newBuilder().setIdType(InstrumentIdType.INSTRUMENT_ID_TYPE_TICKER)
                .setId(ticker).setClassCode(board).build();
    }

    private static GetOrderBookResponse book(MarketDataServiceGrpc.MarketDataServiceBlockingStub client,
                                             String uid, String ticker) {
        var b = client.getOrderBook(GetOrderBookRequest.newBuilder().setInstrumentId(uid).setDepth(1).build());
        if (!b.hasOrderbookTs() || b.getOrderbookTs().getSeconds()>Instant.now().getEpochSecond()+2
                || b.getBidsCount()==0 || b.getAsksCount()==0
                || MarketState.price(b.getBids(0).getPrice()) >= MarketState.price(b.getAsks(0).getPrice()))
            throw new IllegalStateException("Нет двустороннего стакана " + ticker);
        return b;
    }
}
