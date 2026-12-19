package com.chernyugov.trading.service.rebalance;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Component;

import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.security.KeyStore;
import java.security.cert.CertificateFactory;
import java.time.Duration;
import java.time.LocalDate;
import java.util.*;

@Component
class MoexIssClient {
    record Release(long id, String title, String published, String modified) {
        String link() { return "https://www.moex.com/n" + id; }
    }
    record Members(LocalDate date, Set<String> symbols) {}
    private final ObjectMapper json;
    private final HttpClient http;

    MoexIssClient(ObjectMapper json) throws Exception {
        this.json = json;
        var store = KeyStore.getInstance(KeyStore.getDefaultType());
        store.load(null);
        try (var root = getClass().getResourceAsStream("/tinvest/russian-trusted-root-ca.pem")) {
            store.setCertificateEntry("moex", CertificateFactory.getInstance("X.509").generateCertificate(root));
        }
        var trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        trust.init(store);
        var ssl = SSLContext.getInstance("TLS");
        ssl.init(null, trust.getTrustManagers(), null);
        this.http = HttpClient.newBuilder().sslContext(ssl).connectTimeout(Duration.ofSeconds(6)).build();
    }

    List<Release> news(int offset) throws IOException, InterruptedException {
        var rows=table("sitenews.json?start="+offset,"sitenews");
        var news=new ArrayList<Release>();
        for(var item:rows) {
            var r=new Release(Long.parseLong(item.get("id")), item.get("title"), item.get("published_at"), item.get("modified_at"));
            if (r.id()<=0 || r.title()==null || r.published()==null) throw invalid();
            news.add(r);
        }
        if(news.isEmpty()) throw invalid();
        return news;
    }

    String body(long id) throws IOException, InterruptedException {
        var rows=table("sitenews/"+id+".json?iss.only=content","content");
        if(rows.size()!=1 || !Long.toString(id).equals(rows.getFirst().get("id"))) throw invalid();
        return Objects.requireNonNull(rows.getFirst().get("body"));
    }

    Members members() throws IOException, InterruptedException {
        var data = composition();
        var symbols = new TreeSet<String>();
        for (var stock : data.stocks()) symbols.add(stock.ticker());
        return new Members(LocalDate.parse(data.date()),Set.copyOf(symbols));
    }

    IndexCompositionService.Composition composition() throws IOException, InterruptedException {
        var rows=table("statistics/engines/stock/markets/index/analytics/IMOEX.json?limit=100","analytics");
        if(rows.size()<10 || rows.size()>=100) throw invalid();
        var date=LocalDate.parse(rows.getFirst().get("tradedate"));
        var symbols=new TreeSet<String>();
        var stocks = new ArrayList<IndexCompositionService.Stock>();
        for(var row:rows) {
            if(!"IMOEX".equals(row.get("indexid")) || !date.toString().equals(row.get("tradedate"))
                    || !symbols.add(row.get("ticker"))) throw invalid();
            stocks.add(new IndexCompositionService.Stock(row.get("ticker"), row.get("shortnames"), row.get("weight")));
        }
        return new IndexCompositionService.Composition(date.toString(),List.copyOf(stocks));
    }

    List<MoexAnnouncementParser.Security> securities() throws IOException, InterruptedException {
        var rows=table("engines/stock/markets/shares/boards/TQBR/securities.json?iss.only=securities"
                + "&securities.columns=SECID,SHORTNAME,SECNAME,SECTYPE","securities");
        return rows.stream().map(row->new MoexAnnouncementParser.Security(row.get("SECID"),row.get("SECNAME"),
                row.get("SHORTNAME"),row.get("SECTYPE"))).toList();
    }

    private List<Map<String,String>> table(String path,String block) throws IOException, InterruptedException {
        var request=HttpRequest.newBuilder(URI.create("https://iss.moex.com/iss/"+path+"&iss.meta=off"))
                .timeout(Duration.ofSeconds(12)).header("Accept","application/json").GET().build();
        var response=http.send(request,HttpResponse.BodyHandlers.ofByteArray());
        if(response.statusCode()!=200) throw new IOException("MOEX ISS HTTP "+response.statusCode());
        JsonNode table=json.readTree(response.body()).path(block);
        var columns=table.path("columns");
        if(!columns.isArray() || !table.path("data").isArray()) throw invalid();
        var result=new ArrayList<Map<String,String>>();
        for(var line:table.path("data")) {
            if(!line.isArray() || line.size()!=columns.size()) throw invalid();
            var row=new HashMap<String,String>();
            for(int i=0;i<columns.size();i++) row.put(columns.get(i).asText(),line.get(i).asText(""));
            result.add(row);
        }
        return result;
    }

    private static IOException invalid() {return new IOException("Некорректный ответ MOEX ISS");}
}
