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

    /** API orqali qilingan (bot) amal. Odam MoySklad oynasida qilgani — «app». */
    public static boolean botSource(MsAuditEvent e) { return "remap-1.2".equals(e.source()); }
}
