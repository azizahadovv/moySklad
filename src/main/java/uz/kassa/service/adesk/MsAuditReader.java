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
                             String raw) {
        public MsAdjEvent(String type, String event, String number, LocalDateTime at, String user, String source, String entityPath, String diff) {
            this(type, event, number, at, user, source, entityPath, diff, "");
        }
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
                        out.add(new MsAdjEvent(t, ev2, e.path("name").asText(""), ms.dtOf(e, "moment"),
                                e.path("uid").asText(""), e.path("source").asText(""), path(e.path("entity").path("meta").path("href").asText("")), diff, raw));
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
