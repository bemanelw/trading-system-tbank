package com.chernyugov.trading.service.marketdata;

import com.chernyugov.trading.entity.FutureContract;
import com.chernyugov.trading.entity.MarketInstrument;
import ru.tinkoff.piapi.contract.v1.Future;
import ru.tinkoff.piapi.contract.v1.GetFuturesMarginRequest;
import ru.tinkoff.piapi.contract.v1.InstrumentIdType;
import ru.tinkoff.piapi.contract.v1.InstrumentRequest;
import ru.tinkoff.piapi.contract.v1.InstrumentStatus;
import ru.tinkoff.piapi.contract.v1.InstrumentsRequest;
import ru.tinkoff.piapi.contract.v1.InstrumentsServiceGrpc.InstrumentsServiceBlockingStub;
import ru.tinkoff.piapi.contract.v1.MoneyValue;

import java.math.BigDecimal;
import java.math.MathContext;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

final class StockFutureDirectory {
    private StockFutureDirectory() {}

    static List<MarketInstrument> resolve(InstrumentsServiceBlockingStub client, List<String> tickers,
                                          BooleanSupplier stopping) {
        var catalog = client.withDeadlineAfter(10, TimeUnit.SECONDS).futures(InstrumentsRequest.newBuilder()
                .setInstrumentStatus(InstrumentStatus.INSTRUMENT_STATUS_BASE).build()).getInstrumentsList();
        var instruments = new ArrayList<MarketInstrument>(tickers.size() * 2);
        var cutoff = Instant.now().plusSeconds(86_400);
        for (String ticker : tickers) {
            if (stopping.getAsBoolean()) return List.of();
            var share = client.withDeadlineAfter(5, TimeUnit.SECONDS).shareBy(InstrumentRequest.newBuilder()
                    .setIdType(InstrumentIdType.INSTRUMENT_ID_TYPE_TICKER).setClassCode("TQBR").setId(ticker).build())
                    .getInstrument();
            if (share.getPositionUid().isBlank() || share.getLot() <= 0 || !share.getCurrency().equalsIgnoreCase("rub")
                    || !share.getApiTradeAvailableFlag()) {
                throw new IllegalArgumentException("Недоступна рублёвая акция TQBR " + ticker);
            }
            var contract = catalog.stream()
                    .filter(row -> row.getBasicAssetPositionUid().equals(share.getPositionUid())
                            && row.getCurrency().equalsIgnoreCase("rub") && row.getApiTradeAvailableFlag()
                            && row.getBuyAvailableFlag() && row.getSellAvailableFlag() && row.getLot() == 1
                            && physicalDelivery(row.getFuturesType())
                            && row.hasLastTradeDate() && lastTrade(row).isAfter(cutoff))
                    .min(Comparator.comparing(StockFutureDirectory::lastTrade))
                    .orElseThrow(() -> new IllegalArgumentException("Не найден подходящий срочный фьючерс на " + ticker));
            int shares = BookLiquidity.decimal(contract.getBasicAssetSize()).intValueExact();
            if (shares <= 0 || shares % share.getLot() != 0) {
                throw new IllegalArgumentException("Один контракт " + contract.getTicker() + " не кратен лоту акции");
            }
            var margin = client.withDeadlineAfter(5, TimeUnit.SECONDS).getFuturesMargin(
                    GetFuturesMarginRequest.newBuilder().setInstrumentId(contract.getUid()).build());
            var step = BookLiquidity.decimal(margin.getMinPriceIncrement());
            var stepRub = BookLiquidity.decimal(margin.getMinPriceIncrementAmount());
            var sellMargin = amount(margin.getInitialMarginOnSell());
            if (step.signum() <= 0 || stepRub.signum() <= 0 || sellMargin.signum() <= 0) {
                throw new IllegalArgumentException("Некорректные параметры фьючерса " + contract.getTicker());
            }
            instruments.add(new MarketInstrument(share.getUid(), ticker, share.getLot(), share.getCurrency(),
                    share.getShortEnabledFlag()));
            instruments.add(new MarketInstrument(contract.getUid(), contract.getTicker(), 1, contract.getCurrency(),
                    true, new FutureContract(share.getUid(), shares, stepRub.divide(step, MathContext.DECIMAL64),
                    sellMargin, lastTrade(contract))));
        }
        return List.copyOf(instruments);
    }

    private static BigDecimal amount(MoneyValue amount) {
        return BigDecimal.valueOf(amount.getUnits()).add(BigDecimal.valueOf(amount.getNano(), 9));
    }

    private static boolean physicalDelivery(String type) {
        return type.equalsIgnoreCase("physical_delivery") || type.equalsIgnoreCase("DELIVERY_TYPE_PHYSICAL_DELIVERY");
    }

    private static Instant lastTrade(Future future) {
        return Instant.ofEpochSecond(future.getLastTradeDate().getSeconds(), future.getLastTradeDate().getNanos());
    }
}
