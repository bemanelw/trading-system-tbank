package com.chernyugov.trading.service.journal;

import com.google.protobuf.Timestamp;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.tinkoff.piapi.contract.v1.MarketDataResponse;
import ru.tinkoff.piapi.contract.v1.Order;
import ru.tinkoff.piapi.contract.v1.OrderBook;
import ru.tinkoff.piapi.contract.v1.Quotation;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertTrue;

class LeadLagReportTest {
    @TempDir Path session;

    @Test
    void comparesGroupsUsingOnlyQuotesAvailableAtEntryAndExit() throws Exception {
        Files.writeString(session.resolve("configuration.txt"), "depth=20 instrument_uid=leader,follower");
        long start = System.nanoTime();
        try (var journal = new Journal(session, 32, 1_048_576)) {
            write(journal, start, 0, "leader", 10_000, 10_002, 100, 500);
            write(journal, start, 0, "follower", 10_000, 10_002, 100, 500);
            write(journal, start, 2, "leader", 10_000, 10_002, 250, 350);
            write(journal, start, 4, "leader", 10_000, 10_002, 400, 200);
            write(journal, start, 8, "leader", 10_000, 10_002, 500, 100);
            write(journal, start, 9, "follower", 10_000, 10_002, 100, 500);
            write(journal, start, 10, "leader", 10_010, 10_012, 500, 100);
            write(journal, start, 12, "follower", 10_032, 10_034, 500, 100);
            write(journal, start, 20, "leader", 10_010, 10_012, 500, 100);
            write(journal, start, 20, "follower", 10_032, 10_034, 500, 100);
            write(journal, start, 22, "leader", 10_010, 10_012, 500, 100);
        }

        var buffer = new ByteArrayOutputStream();
        LeadLagReport.print(session, 5, new PrintStream(buffer));
        String report = buffer.toString();
        assertTrue(report.contains("Candidates with OFI confirmation 1 | without 0"), report);
        assertTrue(report.contains("10s confirmed   complete 1 | direction 1 | profitable 1"), report);
        assertTrue(report.contains("30s confirmed   complete 0"), report);
    }

    private static void write(Journal journal, long start, int seconds, String instrument,
                              int bid, int ask, long bidSize, long askSize) {
        var time = Instant.parse("2026-01-01T10:00:00Z").plusSeconds(seconds);
        var book = OrderBook.newBuilder().setInstrumentUid(instrument).setIsConsistent(true)
                .setTime(Timestamp.newBuilder().setSeconds(time.getEpochSecond()))
                .addBids(order(bid, bidSize)).addAsks(order(ask, askSize));
        journal.marketData(1, new Journal.Time(time, start + seconds * 1_000_000_000L),
                MarketDataResponse.newBuilder().setOrderbook(book).build());
    }

    private static Order order(int cents, long size) {
        return Order.newBuilder().setPrice(Quotation.newBuilder().setUnits(cents / 100)
                .setNano(cents % 100 * 10_000_000)).setQuantity(size).build();
    }
}
