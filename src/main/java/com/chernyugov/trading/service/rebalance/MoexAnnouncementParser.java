package com.chernyugov.trading.service.rebalance;

import javax.swing.text.html.HTMLEditorKit;
import javax.swing.text.html.parser.ParserDelegator;
import java.io.IOException;
import java.io.StringReader;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.ResolverStyle;
import java.util.*;
import java.util.regex.Pattern;

/** Read the explicit IMOEX decision only. Other indices and watch lists are not signals. */
final class MoexAnnouncementParser {
    record Issuer(String name, boolean preferred) {}
    record Decision(LocalDate effective, List<Issuer> additions) {}
    record Security(String ticker, String name, String shortName, String type) {}

    private static final DateTimeFormatter RUSSIAN = DateTimeFormatter.ofPattern("d MMMM uuuu", Locale.forLanguageTag("ru"))
            .withResolverStyle(ResolverStyle.STRICT);
    private static final Pattern DATE = Pattern.compile("(?:действовать|действующие|вступят в силу) с (\\d{1,2} [а-я]+ \\d{4})");
    private static final Pattern SUBJECT = Pattern.compile("(?:баз[ауые] расчета|состав) индекса мосбиржи(?: и индекса ртс)? ");
    private static final Pattern END = Pattern.compile("\\.(?=\\s|$)|,? (?:тогда как|при этом|и исключения|и исключение|а также исключения) ");
    private static final Pattern ACTION = Pattern.compile("^(?:изменится за счет включения|войдут|войдет|будут включены|будет включена) ");
    private static final Pattern COMPANY = Pattern.compile("^(обыкновенн\\p{L}*|привилегированн\\p{L}*) акци\\p{L}* (.+)$");
    private static final Pattern SEPARATOR = Pattern.compile("(?:,\\s*| и | а также )(?=(?:обыкновенн|привилегированн|мкпао |пао |ао ))");

    static boolean candidate(String title) {
        String s = normalize(title);
        return s.contains("индекс") && (s.contains("индексов акций") || s.contains("индексов московской биржи")
                || s.contains("индекс мосбиржи") || s.contains("индекса мосбиржи и индекса ртс")
                || s.endsWith("индекса мосбиржи"))
                && s.matches(".*(?:баз|состав|пересмотр|включ|войд|вход|измен|исключ|покин|вступ).*");
    }

    static Decision parse(String html) throws IOException {
        var buffer = new StringBuilder();
        new ParserDelegator().parse(new StringReader(html), new HTMLEditorKit.ParserCallback() {
            @Override public void handleText(char[] data, int pos) { buffer.append(data).append(' '); }
        }, true);
        String text = normalize(buffer.toString()).replace(" .", ".");
        var date = DATE.matcher(text);
        var subject = SUBJECT.matcher(text);
        if (!date.find() || !subject.find()) throw unclear();
        var effective = LocalDate.parse(date.group(1), RUSSIAN);
        String rest = text.substring(subject.end());
        if (rest.startsWith("останется без изменений") || rest.startsWith("не изменится")
                || rest.startsWith("покинут ") || rest.startsWith("покинет ")
                || rest.startsWith("изменится за счет исключения ") && !rest.split("\\. ",2)[0].contains("включен"))
            return new Decision(effective, List.of());
        var action = ACTION.matcher(rest);
        if (!action.find()) throw unclear();
        var end = END.matcher(rest);
        if (!end.find()) throw unclear();
        String names = rest.substring(action.end(), end.start());
        if (names.contains("исключ") || names.contains("ожидани") || names.contains("индекс")) throw unclear();
        var result = new ArrayList<Issuer>();
        Boolean preferred = null;
        for (String part : SEPARATOR.split(names)) {
            var company = COMPANY.matcher(part);
            if (company.matches()) {
                preferred = company.group(1).startsWith("привилег");
                part = company.group(2);
            }
            if (preferred == null || key(part).isEmpty()) throw unclear();
            result.add(new Issuer(part, preferred));
        }
        if (result.isEmpty() || result.size()>10) throw unclear();
        return new Decision(effective, List.copyOf(result));
    }

    static Set<String> resolve(List<Issuer> additions, List<Security> market) {
        Set<String> symbols = new TreeSet<>();
        for (var issuer : additions) {
            var matches = new TreeSet<String>();
            String name = key(issuer.name());
            for (var item : market) {
                if (!item.type().equals(issuer.preferred() ? "2" : "1")) continue;
                if (key(item.name()).equals(name) || key(item.shortName()).equals(name))
                    matches.add(item.ticker());
            }
            if (matches.size()!=1 || !symbols.add(matches.first()))
                throw new IllegalStateException("Нет однозначного тикера TQBR для " + issuer.name());
        }
        return Set.copyOf(symbols);
    }

    private static String key(String name) {
        return normalize(name).replaceAll("[^а-яa-z0-9]+", " ")
                .replaceAll("(?U)\\b(?:мкпао|пао|оао|ао|ап|группа)\\b","").replace(" ", "");
    }
    private static String normalize(String s) {
        return s.toLowerCase(Locale.ROOT).replace('ё','е').replaceAll("[\\s\\p{Z}]+"," ").strip();
    }
    private static IllegalStateException unclear() {
        return new IllegalStateException("Не удалось однозначно разобрать решение по IMOEX. Проверьте публикацию биржи");
    }
}
