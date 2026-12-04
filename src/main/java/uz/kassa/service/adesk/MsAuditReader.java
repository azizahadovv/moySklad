package uz.kassa.service.adesk;

import com.fasterxml.jackson.databind.JsonNode;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import uz.kassa.service.moysklad.MoySkladClient;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * 🤖 MoySklad hujjati tarixi (audit): kim, qachon, qayerdan (source «app» — odam, «remap-1.2» — API, ya'ni bot).
 * 2026-11-09: korzinadan tiklangan perevodni bot qayta korzinaga tashlagani shu tarixdan isbotlangan; MCP diagnozi
 * («kim o'chirdi», «MoySklad'da qo'lda tahrirlangan») shu yerdan oladi. Vaqt — bot vaqti (Toshkent).
 */
@Component
@RequiredArgsConstructor
public class MsAuditReader {

    /** event: create / update / puttorecyclebin / restorefromrecyclebin / delete …; diff — qisqa (≤ 200 belgi). */
    public record MsAuditEvent(LocalDateTime at, String user, String source, String event, String diff) {}

    private static final int DIFF_MAX = 200;

    private final MoySkladClient ms;

    /** Hujjat tarixi, eng yangisi birinchi. O'qib bo'lmasa — bo'sh ro'yxat. */
    public List<MsAuditEvent> history(String entity, String id) {
        JsonNode root = ms.fetchJson("entity/" + entity + "/" + id + "/audit?limit=100");
        List<MsAuditEvent> out = new ArrayList<>();
        if (root == null) return out;
        for (JsonNode e : root.path("rows")) {
            String diff = e.has("diff") ? e.get("diff").toString() : "";
            if (diff.length() > DIFF_MAX) diff = diff.substring(0, DIFF_MAX - 1) + "…";
            out.add(new MsAuditEvent(ms.dtOf(e, "moment"), e.path("uid").asText(""), e.path("source").asText(""),
                    e.path("eventType").asText(""), diff));
        }
        out.sort(Comparator.comparing(MsAuditEvent::at, Comparator.nullsLast(Comparator.reverseOrder())));
        return out;
    }

    /** MoySklad korrektirovkasi bo'yicha audit hodisasi. type — cashboxadjustment / accountadjustment; entityPath — «entity/…/id». */
    public record MsAdjEvent(String type, String event, String number, LocalDateTime at, String user, String source, String entityPath, String diff,
                             String raw, java.time.LocalDate docDate, Long docSumTiyin, Long oldSumTiyin) {
        public MsAdjEvent(String type, String event, String number, LocalDateTime at, String user, String source, String entityPath, String diff) {
            this(type, event, number, at, user, source, entityPath, diff, "", null, null, null);
        }
        public MsAdjEvent(String type, String event, String number, LocalDateTime at, String user, String source, String entityPath, String diff,
                          String raw) {
            this(type, event, number, at, user, source, entityPath, diff, raw, null, null, null);
        }
    }

    /**
     * Korrektirovkaning audit bo'yicha holati (tur + raqam guruhi): date/sumTiyin — oxirgi hodisadagi hujjat sanasi va summasi;
     * consistent=false — raqam bitta hujjatga ishonchli bog'lanmaydi (ikki yaratish, o'chirilgandan keyin yana hodisa, summa zanjiri
     * uzilgan yoki sana/summa o'qilmagan) — avtomat ishlatmaydi; createdSince — since dan keyin yaratilgan; changeSince — since dan beri
     * summa qanchaga o'zgargani (since null — null).
     */
    public record MsAdjState(String type, String number, java.time.LocalDate date, long sumTiyin, boolean consistent, boolean deleted,
                             boolean createdSince, Long changeSince) {
        public boolean cash() { return "cashboxadjustment".equals(type); }
    }

    public static List<MsAdjState> states(List<MsAdjEvent> events, LocalDateTime since) {
        java.util.Map<String, List<MsAdjEvent>> groups = new java.util.LinkedHashMap<>();
        for (MsAdjEvent e : events) groups.computeIfAbsent(e.type() + "|" + e.number(), k -> new ArrayList<>()).add(e);
        List<MsAdjState> out = new ArrayList<>();
        for (List<MsAdjEvent> g : groups.values()) {
            g.sort(Comparator.comparing(MsAdjEvent::at, Comparator.nullsLast(Comparator.naturalOrder())));
            boolean consistent = true, deleted = false, created = false, createdSince = false, firstAfter = true;
            Long prev = null, before = null, atSince = null;
            java.time.LocalDate date = null;
            for (MsAdjEvent e : g) {
                String ev = e.event();
                boolean del = "delete".equals(ev) || "puttorecyclebin".equals(ev), restore = "restorefromrecyclebin".equals(ev);
                if (deleted && !restore && !del) consistent = false;                       // o'chirilgandan keyin — shu raqamli boshqa hujjat
                if ("create".equals(ev)) { if (created || prev != null) consistent = false; created = true; }
                if (e.oldSumTiyin() != null && prev != null && !e.oldSumTiyin().equals(prev)) consistent = false;   // zanjir uzildi
                if (e.at() == null) consistent = false;
                boolean after = since != null && e.at() != null && e.at().isAfter(since);
                if (after && firstAfter) {
                    firstAfter = false;
                    if ("create".equals(ev)) { createdSince = true; atSince = 0L; }
                    else atSince = before != null ? before : e.oldSumTiyin() != null ? e.oldSumTiyin() : e.docSumTiyin();
                }
                if (e.docDate() != null) date = e.docDate();
                if (e.docSumTiyin() != null) prev = e.docSumTiyin();
                if (!after) before = prev;
                if (del) deleted = true;
                if (restore) deleted = false;
            }
            if (date == null || prev == null) { consistent = false; date = date == null ? java.time.LocalDate.MIN : date; }
            long sum = prev == null ? 0 : prev;
            Long change = since == null ? null : firstAfter ? Long.valueOf(0) : atSince == null ? null : (deleted ? 0 : sum) - atSince;
            MsAdjEvent last = g.get(g.size() - 1);
            out.add(new MsAdjState(last.type(), last.number(), date, sum, consistent, deleted, createdSince, change));
        }
        return out;
    }

    private static final java.util.regex.Pattern INFO = java.util.regex.Pattern.compile(
            "^\\s*от\\s+(\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2})\\s+(-?[0-9][0-9.]*(?:[Ee][+-]?[0-9]+)?)\\s");

    /** additionalInfo «от 2026-10-31 21:59:00 -5.1515521E7 сум» → [sana (Toshkent), tiyin]; o'qilmasa — null'lar. */
    private Object[] parseInfo(String info) {
        java.util.regex.Matcher m = INFO.matcher(info == null ? "" : info + " ");
        if (!m.find()) return new Object[]{null, null};
        try {
            LocalDateTime t = ms.dtOf(com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode().put("m", m.group(1) + ".000"), "m");
            long tiyin = new java.math.BigDecimal(m.group(2)).movePointRight(2).setScale(0, java.math.RoundingMode.HALF_UP).longValueExact();
            return new Object[]{t == null ? null : t.toLocalDate(), t == null ? null : tiyin};
        } catch (RuntimeException ex) {
            return new Object[]{null, null};
        }
    }

    private static Long tiyinOf(JsonNode v) {
        if (v == null || !v.isNumber()) return null;
        try { return v.decimalValue().movePointRight(2).setScale(0, java.math.RoundingMode.HALF_UP).longValueExact(); }
        catch (RuntimeException ex) { return null; }
    }

    /**
     * Korrektirovka hujjatining o'zi (MoySklad bersa). moment — Toshkent vaqti; fields — hujjat maydonlari nomi; refs — havola maydonlari
     * «maydon=tur/id» (yuridik shaxs, hisob — qaysi hisobga tegishli ekani; raw qisqartirilganda ham ko'rinsin); raw — qisqa JSON.
     */
    public record MsAdjDoc(String number, LocalDateTime moment, Long sumTiyin, Boolean applicable, List<String> fields, List<String> refs, String raw) {}

    private static final List<String> ADJ_TYPES = List.of("cashboxadjustment", "accountadjustment");
    private static final int PAGE = 100, MAX_PAGES = 10, RAW_MAX = 1500, DELETE_DIFF_MAX = 4000;

    /**
     * 2026-12-04: MoySklad «Корректировка остатков в кассе / на счете» — JSON API hujjatlar ro'yxatida yo'q, lekin audit'da bor
     * (entityType cashboxadjustment / accountadjustment). since dan beri hodisalar (yaratish, o'zgartirish, o'chirish), vaqt bo'yicha.
     * Yaratish hodisasida diff bo'lmaydi (hujjat sanasi va summasi yo'q) — ular {@link #document} dan yoki o'zgartirish diff'idan olinadi.
     */
    public List<MsAdjEvent> corrections(LocalDateTime since) {
        List<MsAdjEvent> out = new ArrayList<>();
        String from = ms.filterTime(since);
        for (String type : ADJ_TYPES) {
            for (int page = 0; page < MAX_PAGES; page++) {
                String f = java.net.URLEncoder.encode("entityType=" + type + ";moment>=" + from, java.nio.charset.StandardCharsets.UTF_8);
                JsonNode root = ms.fetchJsonQuiet("audit?limit=" + PAGE + "&offset=" + page * PAGE + "&filter=" + f);
                if (root == null) break;
                JsonNode rows = root.path("rows");
                for (JsonNode ctx : rows) {
                    JsonNode ev = ms.fetchJsonQuiet("audit/" + ctx.path("id").asText() + "/events");
                    if (ev == null) continue;
                    for (JsonNode e : ev.path("rows")) {
                        String t = e.path("entityType").asText(type);
                        if (!ADJ_TYPES.contains(t)) continue;
                        String ev2 = e.path("eventType").asText("");
                        // o'chirish hodisasi hujjatning barcha eski maydonlarini beradi (sana, summa) — kesilmasin
                        int max = "delete".equals(ev2) ? DELETE_DIFF_MAX : DIFF_MAX;
                        String diff = e.has("diff") ? e.get("diff").toString() : "";
                        if (diff.length() > max) diff = diff.substring(0, max - 1) + "…";
                        String raw = e.toString();
                        if (raw.length() > RAW_MAX) raw = raw.substring(0, RAW_MAX - 1) + "…";
                        Object[] info = parseInfo(e.path("additionalInfo").asText(""));
                        out.add(new MsAdjEvent(t, ev2, e.path("name").asText(""), ms.dtOf(e, "moment"),
                                e.path("uid").asText(""), e.path("source").asText(""), path(e.path("entity").path("meta").path("href").asText("")), diff, raw,
                                (java.time.LocalDate) info[0], (Long) info[1], tiyinOf(e.path("diff").path("sum").path("oldValue"))));
                    }
                }
                if (rows.size() < PAGE) break;
            }
        }
        out.sort(Comparator.comparing(MsAdjEvent::at, Comparator.nullsLast(Comparator.naturalOrder())));
        return out;
    }

    /** Korrektirovka hujjatini o'qish (hujjat turi API'da hujjatlanmagan — bera olmasa exception, sababi bilan). */
    public MsAdjDoc document(String path) {
        JsonNode j = ms.fetchJsonQuiet(path);
        if (j == null) throw new IllegalStateException("MoySklad javobi bo'sh: " + path);
        List<String> fields = new ArrayList<>(), refs = new ArrayList<>();
        j.fieldNames().forEachRemaining(fields::add);
        for (String f : fields) {
            String href = j.path(f).path("meta").path("href").asText("");
            if (f.equals("meta") || href.isEmpty()) continue;
            String rel = path(href);
            int q = rel.indexOf('?');
            refs.add(f + "=" + (q < 0 ? rel : rel.substring(0, q)).replaceFirst("^entity/", ""));
        }
        String raw = j.toString();
        if (raw.length() > RAW_MAX) raw = raw.substring(0, RAW_MAX - 1) + "…";
        return new MsAdjDoc(j.path("name").asText(""), ms.dtOf(j, "moment"), j.path("sum").isNumber() ? j.path("sum").asLong() : null,
                j.path("applicable").isBoolean() ? j.path("applicable").asBoolean() : null, fields, refs, raw);
    }

    /** «https://api.moysklad.ru/api/remap/1.2/entity/x/id» → «entity/x/id». */
    private static String path(String href) {
        int i = href.indexOf("/1.2/");
        return i < 0 ? href : href.substring(i + 5);
    }

    /** API orqali qilingan (bot) amal. Odam MoySklad oynasida qilgani — «app». */
    public static boolean botSource(MsAuditEvent e) { return "remap-1.2".equals(e.source()); }
}
