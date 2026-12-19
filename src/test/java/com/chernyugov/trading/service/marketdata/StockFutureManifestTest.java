package com.chernyugov.trading.service.marketdata;

import com.chernyugov.trading.entity.FutureContract;
import com.chernyugov.trading.entity.MarketInstrument;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class StockFutureManifestTest {
    @Test
    void restoresExactExpiryAndChecksUidOrderOffline(@TempDir Path dir) throws IOException {
        var contract = new FutureContract("a", 100, new BigDecimal("0.5"), BigDecimal.TEN,
                Instant.parse("2026-12-17T16:00:00Z"));
        var instruments = List.of(new MarketInstrument("a", "STOCK", 10, "rub"),
                new MarketInstrument("b", "FUT", 1, "rub", true, contract));
        StockFutureManifest.write(dir, instruments);
        var config = dir.resolve("configuration.txt");
        Files.writeString(config, "depth=20 instrument_uid=a,b");
        assertEquals(instruments, StockFutureManifest.read(dir));
        Files.writeString(config, "depth=20 instrument_uid=a,c");
        assertThrows(IOException.class, () -> StockFutureManifest.read(dir));
    }
}
