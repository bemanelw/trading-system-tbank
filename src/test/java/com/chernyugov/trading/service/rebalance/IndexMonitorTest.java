package com.chernyugov.trading.service.rebalance;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.protobuf.Timestamp;
import org.junit.jupiter.api.Test;
import ru.tinkoff.piapi.contract.v1.Future;

import java.time.*;
import java.util.*;

import static com.chernyugov.trading.service.rebalance.MoexAnnouncementParser.*;
import static org.junit.jupiter.api.Assertions.*;

class IndexMonitorTest {
    private static final String HEADER="<p>Базы будут действовать с 20 марта 2026 года.</p>";
    private static final String INDEX="База расчета Индекса <b>МосБиржи</b> и Индекса РТС ";
    private static final String LENT=HEADER+INDEX+"изменится за счет включения обыкновенных акций МКПАО «Лента».";
    private static final Security COMPANY=new Security("LENT","Лента МКПАО ао","Лента ао","1");

    @Test void onlyAnnouncedEntrants() throws Exception {
        assertTrue(candidate("Московская биржа включит акции Ленты в Индекс МосБиржи"));
        assertTrue(candidate("Об изменении баз расчета индексов акций"));
        assertFalse(candidate("О базе расчета Индекса МосБиржи IPO"));
        assertEquals(Set.of("LENT"),resolve(parse(LENT).additions(),List.of(COMPANY)));
        assertEquals(LocalDate.of(2026,3,20),parse(LENT).effective());
        var none=parse(HEADER+INDEX+"останется без изменений. В базу расчета Индекса широкого рынка войдут акции ПАО КАМАЗ.");
        assertTrue(none.additions().isEmpty());
        assertTrue(parse(HEADER+INDEX+"покинут обыкновенные акции МКПАО Лента.").additions().isEmpty());
        assertThrows(IllegalStateException.class,()->parse(HEADER+"В лист ожидания Индекса МосБиржи войдут акции Ленты."));
    }

    @Test void severalIssuersAndExclusions() throws Exception {
        var d=parse(HEADER+"В базу расчёта Индекса МосБиржи и Индекса РТС войдут обыкновенные акции МКПАО «Озон», "
                +"обыкновенные акции ПАО «ДОМ.РФ» и обыкновенные акции МКПАО «ЦИАН», тогда как акции Юнипро покинут индекс.");
        assertEquals(Set.of("OZON","DOMRF","CNRU"),resolve(d.additions(),List.of(new Security("OZON","МКПАО Озон","","1"),
                new Security("DOMRF","ПАО ДОМ.РФ","","1"),new Security("CNRU","МКПАО Циан","","1"))));
        assertThrows(IllegalStateException.class,()->resolve(d.additions(),List.of(COMPANY)));
        assertThrows(IllegalStateException.class,()->resolve(parse(LENT).additions(),
                List.of(COMPANY,new Security("OTHER","Лента","","1"))));
    }

    @Test void selectsNearestTradableQuarterCoveringExit() {
        var early=future("MMH6","2026-03-19"); var next=future("MMM6","2026-06-18");
        assertEquals(early,RebalanceScreenerService.nearest(List.of(next,early),LocalDate.parse("2026-03-20")));
        assertEquals(next,RebalanceScreenerService.nearest(List.of(early,next),LocalDate.parse("2026-03-21")));
        assertThrows(IllegalStateException.class,()->RebalanceScreenerService.nearest(List.of(
                early.toBuilder().setSellAvailableFlag(false).build(),early.toBuilder().setTicker("MXH6").build()),
                LocalDate.parse("2026-03-20")));
    }
    private static Future future(String ticker,String date) {
        return Future.newBuilder().setTicker(ticker).setClassCode("SPBFUT").setLot(1).setCurrency("rub")
                .setBuyAvailableFlag(true).setSellAvailableFlag(true).setApiTradeAvailableFlag(true)
                .setLastTradeDate(Timestamp.newBuilder().setSeconds(LocalDate.parse(date).atStartOfDay(ZoneOffset.UTC).toEpochSecond())).build();
    }

    @Test void rechecksEditsAndExpiresSignal() throws Exception {
        class Iss extends MoexIssClient {
            String content=LENT;
            Iss() throws Exception { super(new ObjectMapper()); }
            @Override List<Release> news(int offset) {
                return List.of(new Release(97955,"Московская биржа включит акции Ленты в Индекс МосБиржи","2026-02-27 08:36:00",""));
            }
            @Override String body(long id) { return content; }
            @Override Members members(){ return new Members(LocalDate.parse("2026-03-02"),Set.of("GAZP")); }
            @Override List<Security> securities(){return List.of(COMPANY);}
        }
        var iss=new Iss();
        var feed=new IndexNewsFeed(iss);
        var date=LocalDate.parse("2026-03-03");
        assertEquals(Set.of("LENT"),feed.poll(date).entrants());
        iss.content=HEADER+INDEX+"останется без изменений.";
        assertTrue(feed.poll(date).entrants().isEmpty());
        iss.content=HEADER+INDEX+"формируется.";
        assertNotNull(feed.poll(date).issue());
        iss.content=LENT;
        assertNull(feed.poll(LocalDate.parse("2026-03-20")));
    }
}
