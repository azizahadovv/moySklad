package uz.kassa.service.adesk;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/**
 * B8 (E13): xodim xatosi — hujjatni kiritgan/o'zgartirgan xodimga va SuperAdmin'ga (AdeskStaffNotifier). entity/msId — MoySklad
 * hujjati (xodim audit/egasi bo'yicha topiladi); bo'lmasa (Adesk tomoni) — faqat SuperAdmin. adOrigin — hujjat Adesk'da kiritilgan
 * (egasi bot tokeni xodimi — egaga qaralmaydi). Matnlar avtomatik xabar qatlamida — kirill.
 */
public record StaffIssue(String type, String entity, String msId, String number, LocalDate date, String what, String todo, boolean adOrigin) {

    /** ehtimoliy dublikat (bir to'lov ikki tizimda). */
    public static final String DUP = "DUP";
    /** Adesk operatsiyasi davr boshidan oldin. */
    public static final String AD_BEFORE = "AD_BEFORE";
    /** Adesk operatsiyasi bog'lanmagan hisobda. */
    public static final String AD_UNLINKED_ACC = "AD_UNLINKED_ACC";
    /** Adesk'da qo'lda ochilgan hisob. */
    public static final String AD_NEW_ACC = "AD_NEW_ACC";
    /** MoySklad kassa korrektirovkasi (B4). */
    public static final String MS_ADJ = "MS_ADJ";
    /** MoySklad'da statya o'zgardi (B5 — Adesk'ka ko'chmaydi). */
    public static final String MS_CAT = "MS_CAT";
    /** Adesk'da kiritilgan hujjat MoySklad'da o'zgartirildi (B6 — Adesk bo'yicha qaytarildi). */
    public static final String AD_IN_MS = "AD_IN_MS";
    /** juftsiz perevod. */
    public static final String TR_UNPAIRED = "TR_UNPAIRED";
    /** «Перемещение», oluvchi o'z firmamiz emas. */
    public static final String TR_NONFIRM = "TR_NONFIRM";

    public boolean msDoc() { return entity != null && !entity.isBlank() && msId != null && !msId.isBlank(); }

    static final int QUEUE_MAX = 300;

    /** Navbat (settings): har voqea bir qator, maydonlar «|» bilan. */
    public static String format(List<StaffIssue> list) {
        StringBuilder sb = new StringBuilder();
        for (StaffIssue i : list) {
            if (sb.length() > 0) sb.append('\n');
            sb.append(c(i.type())).append('|').append(c(i.entity())).append('|').append(c(i.msId())).append('|').append(c(i.number())).append('|')
              .append(i.date() == null ? "" : i.date().toString()).append('|').append(c(i.what())).append('|').append(c(i.todo())).append('|')
              .append(i.adOrigin() ? '1' : '0');
        }
        return sb.toString();
    }

    public static List<StaffIssue> parse(String raw) {
        List<StaffIssue> out = new ArrayList<>();
        if (raw == null || raw.isBlank()) return out;
        for (String line : raw.split("\n")) {
            String[] p = line.split("\\|", -1);
            if (p.length < 8 || p[0].isBlank()) continue;
            LocalDate d = null;
            try { if (!p[4].isBlank()) d = LocalDate.parse(p[4]); } catch (Exception ignored) { }
            out.add(new StaffIssue(p[0], n(p[1]), n(p[2]), p[3], d, p[5], p[6], "1".equals(p[7])));
        }
        return out;
    }

    /** Navbatga qo'shish: eng eskisi tushib qoladi (cheksiz o'smasin). */
    public static String append(String raw, List<StaffIssue> add) {
        List<StaffIssue> l = parse(raw);
        l.addAll(add);
        while (l.size() > QUEUE_MAX) l.remove(0);
        return format(l);
    }

    private static String c(String s) { return s == null ? "" : s.replace('|', '/').replace('\n', ' ').replace('\r', ' '); }

    private static String n(String s) { return s == null || s.isBlank() ? null : s; }
}
