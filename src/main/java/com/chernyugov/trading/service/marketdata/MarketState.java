package com.chernyugov.trading.service.marketdata;

import com.chernyugov.trading.dto.MarketSessionDto.InstrumentSummaryDto;
import com.chernyugov.trading.dto.MarketSessionDto.MarketTradeDto;
import com.chernyugov.trading.dto.MarketSessionDto.OrderBookDto;
import com.chernyugov.trading.dto.MarketSessionDto.PriceLevelDto;
import com.chernyugov.trading.entity.MarketInstrument;
import ru.tinkoff.piapi.contract.v1.MarketDataResponse;
import ru.tinkoff.piapi.contract.v1.OrderBook;
import ru.tinkoff.piapi.contract.v1.Quotation;
import ru.tinkoff.piapi.contract.v1.Trade;

import java.time.Instant;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

public final class MarketState {
    public record Book(OrderBook data, Instant receivedAt) {}

    public static final class InstrumentState {
        private final MarketInstrument instrument;
        private volatile Book book;
        private volatile String status;
        volatile long books;
        volatile long trades;
        private final ArrayDeque<Trade> tape = new ArrayDeque<>();

        InstrumentState(MarketInstrument instrument) {
            this.instrument = instrument;
        }

        public MarketInstrument instrument() { return instrument; }
        public Book book() { return book; }
        public String status() { return status; }

        synchronized void trade(Trade trade) {
            if (tape.size() == 100) {
                tape.removeLast();
            }
            tape.addFirst(trade);
            trades++;
        }

        synchronized List<Trade> recentTrades() {
            return List.copyOf(tape);
        }
    }

    private final List<InstrumentState> ordered;
    private final Map<String, InstrumentState> byUid;
    private volatile long messages;
    private volatile Instant lastReceivedAt;

    public MarketState(List<MarketInstrument> instruments) {
        ordered = instruments.stream().map(InstrumentState::new).toList();
        byUid = ordered.stream().collect(Collectors.toUnmodifiableMap(state -> state.instrument.uid(), Function.identity()));
    }

    public List<InstrumentState> instruments() {
        return ordered;
    }

    public InstrumentState instrument(String uid) { return byUid.get(uid); }
    public long messages() { return messages; }
    public Instant lastReceivedAt() { return lastReceivedAt; }

    public void clearQuotes() {
        ordered.forEach(state -> {
            state.book = null;
            state.status = null;
        });
    }

    public void accept(MarketDataResponse message, Instant receivedAt) {
        messages++;
        lastReceivedAt = receivedAt;
        switch (message.getPayloadCase()) {
            case ORDERBOOK -> {
                var book = message.getOrderbook();
                var state = byUid.get(book.getInstrumentUid());
                if (state != null) {
                    state.book = new Book(book, receivedAt);
                    state.books++;
                }
            }
            case TRADE -> {
                var trade = message.getTrade();
                var state = byUid.get(trade.getInstrumentUid());
                if (state != null) {
                    state.trade(trade);
                }
            }
            case TRADING_STATUS -> {
                var status = message.getTradingStatus();
                var state = byUid.get(status.getInstrumentUid());
                if (state != null) {
                    state.status = status.getTradingStatus().name().replace("SECURITY_TRADING_STATUS_", "");
                }
            }
            default -> { }
        }
    }

    public List<InstrumentSummaryDto> summaries(Instant now) {
        return ordered.stream().map(state -> {
            var book = state.book;
            var instrument = state.instrument;
            return new InstrumentSummaryDto(instrument.uid(), instrument.ticker(), instrument.lot(), state.status, state.books, state.trades,
                    book == null ? null : bestBid(book.data()), book == null ? null : bestAsk(book.data()),
                    book == null ? null : now.toEpochMilli() - book.receivedAt().toEpochMilli(),
                    book == null ? null : book.data().getIsConsistent());
        }).toList();
    }

    public OrderBookDto details(String selected) {
        if (ordered.isEmpty()) {
            return null;
        }
        var state = byUid.getOrDefault(selected == null ? "" : selected, ordered.getFirst());
        var book = state.book;
        return new OrderBookDto(state.instrument.uid(), state.instrument.ticker(),
                book == null ? List.of() : book.data().getBidsList().stream()
                        .map(level -> new PriceLevelDto(price(level.getPrice()), level.getQuantity())).toList(),
                book == null ? List.of() : book.data().getAsksList().stream()
                        .map(level -> new PriceLevelDto(price(level.getPrice()), level.getQuantity())).toList(),
                state.recentTrades().stream().map(trade -> new MarketTradeDto(trade.hasTime() ? time(trade.getTime()) : null,
                        price(trade.getPrice()), trade.getQuantity(), trade.getDirection().name().replace("TRADE_DIRECTION_", ""))).toList(),
                book == null || !book.data().hasTime() ? null : time(book.data().getTime()),
                book == null ? null : book.receivedAt().toString(), book == null ? null : book.data().getIsConsistent());
    }

    public static Double bestBid(OrderBook book) {
        return book.getBidsList().stream().filter(o -> o.getQuantity() > 0).map(o -> price(o.getPrice()))
                .filter(value -> value > 0).max(Double::compare).orElse(null);
    }

    public static Double bestAsk(OrderBook book) {
        return book.getAsksList().stream().filter(o -> o.getQuantity() > 0).map(o -> price(o.getPrice()))
                .filter(value -> value > 0).min(Double::compare).orElse(null);
    }

    public static double price(Quotation price) {
        return price.getUnits() + price.getNano() / 1_000_000_000.0;
    }

    private static String time(com.google.protobuf.Timestamp timestamp) {
        return Instant.ofEpochSecond(timestamp.getSeconds(), timestamp.getNanos()).toString();
    }
}
