package com.chernyugov.trading.service.rebalance;

import com.chernyugov.trading.repository.RebalanceRepository;
import com.chernyugov.trading.service.strategy.IndexRebalanceStrategy;
import com.chernyugov.trading.service.strategy.IndexRebalanceStrategy.Quote;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.List;
import java.util.Set;

import static com.chernyugov.trading.service.rebalance.RebalanceReplayService.Tariff.*;
import static org.junit.jupiter.api.Assertions.*;

class RebalanceReplayTest {
    private final IndexRebalanceStrategy strategy = new IndexRebalanceStrategy();
    private final RebalanceReplayService service;
    RebalanceReplayTest() throws IOException {
        service = new RebalanceReplayService(new RebalanceRepository(new ObjectMapper()), strategy);
    }

    @Test void reproducesIndependentPythonStudy() {
        double[] expected = {-2390.74,-2528.67,-3429.17,584.95,2255.44,-13611.39,3798.46,7943.44,
                1888.72,6902.09,12075.48,8077.54,8167.53,11271.19,6024.14,14040.92,10542.41};
        var events = service.events().reversed();
        assertEquals(expected.length, events.size());
        for (int i=0; i<expected.length; i++) {
            var e = events.get(i);
            var replay = service.replay(e.effective(), 200000, TRADER);
            assertEquals(expected[i],replay.frames().getLast().pnl(),.01,e.effective());
            assertEquals(0,replay.frames().getFirst().pnl());
            assertTrue(replay.frames().getFirst().fills().isEmpty());
            assertTrue(replay.plan().nominal() <= 200000);
            for (var h : replay.plan().holdings()) {
                assertEquals(0,h.quantity()%h.lot());
                assertTrue(h.participation()<=.10);
            }
            for (var tariff : RebalanceReplayService.Tariff.values()) {
                for (int budget : List.of(50000,100000,200000)) {
                    var r = service.replay(e.effective(),budget,tariff);
                    assertTrue(r.plan().nominal()<=budget);
                    if (r.plan().executable()) {
                        var last=r.frames().getLast();
                        assertEquals(e.tickers().size()+1,last.fills().size());
                        assertEquals(last.pnl(),last.stock()+last.hedge(),.00001);
                    }
                }
            }
        }
    }

    @Test void tariffAndRewind() {
        var r = service.replay("2026-03-20",200000,INVESTOR);
        assertEquals(94,r.plan().holdings().getFirst().quantity());
        assertEquals(7,r.plan().contracts());
        assertEquals(12773.03,r.frames().getLast().pnl(),.01);
        assertEquals(r, service.replay("2026-03-20",200000,INVESTOR));
        assertThrows(IllegalArgumentException.class,()->service.replay("2030-01-01",200000,TRADER));
    }

    @Test void screenerRejectsEmptyOrUnhedgedBaskets() {
        assertEquals(List.of("LENT"),strategy.additions(Set.of("SBER","OLD"),Set.of("LENT","SBER")));
        assertTrue(strategy.additions(Set.of("SBER"),Set.of("SBER")).isEmpty());
        var q = new Quote("LENT",1,2100,2000);
        assertFalse(strategy.plan(List.of(q),2800,0,200000).executable());
        assertFalse(strategy.plan(List.of(q),2800,2,200000).executable());
        assertThrows(IllegalArgumentException.class,()->strategy.plan(List.of(q),2800,20,210000));
        assertFalse(strategy.plan(List.of(new Quote("LENT",10,2100,90)),2800,20,200000).executable());
    }
}
