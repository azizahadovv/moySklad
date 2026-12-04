package uz.kassa.service.adesk;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import uz.kassa.domain.AdeskLink;
import uz.kassa.repo.AdeskLinkRepo;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * B4 (E2) «🧊 Muzlatish»: Adesk'dagi har hisobning davr boshidagi (01.09 00:00) qoldig'ini tekshirib muzlatish. Muzlatilgach
 * openings() qayta hisoblamaydi — davr ichidagi MoySklad korrektirovkalari endi boshlang'ich qoldiqqa singib ketmaydi
 * (31.10 №00009, 54 580 521: «Касса · 001 NSB» Adesk'da 264 479, MoySklad'da 54 845 000 edi), ular alohida «Корректировка остатков»
 * operatsiyasi bo'lib yoziladi. Ma'lum korrektirovka (sana, raqam) shu yerda kiritiladi — operatsiya o'sha sana va raqam bilan yoziladi.
 * Qiymatlar adesk_link (ACCOUNT) hash'ida turadi (u yerda avval ham oxirgi boshlang'ich qoldiq saqlanardi).
 */
@Service
@RequiredArgsConstructor
public class AdeskOpeningService {

    private final AdeskConfig cfg;
    private final AdeskLinkRepo repo;

    private static final DateTimeFormatter RU = DateTimeFormatter.ofPattern("dd.MM.yyyy");
    private static final Pattern LINE = Pattern.compile("^\\s*(\\d+)\\s*[=:.)-]?\\s*(.+?)\\s*$");

    /** Ekrandagi qator: no — raqam (1 dan), current — hozirgi qiymat (tiyin; null — noma'lum), draft — kiritilgan, hali muzlatilmagan. */
    public record Row(int no, String accountKey, String name, Long current, Long draft) {
        public Long value() { return draft != null ? draft : current; }
    }

    /** Ma'lum korrektirovka: hisob, sana, MoySklad raqami, ishorali summa (tiyin; chiqim — manfiy). */
    public record KnownAdj(String accountKey, LocalDate date, String number, long signedTiyin) {
        public String key() { return "msadj:" + accountKey + ":" + date; }
    }

    /**
     * Muzlatishdan oldingi tekshiruv (2026-11-29 user qo'shimchasi): bog'langan hisoblar qiymatlari jami (sum) MoySklad «Движение денежных
     * средств» hisobotidagi davr boshi «Начальный остаток» jamiga (expected) teng bo'lishi shart; unknown — qiymati noma'lum hisoblar.
     */
    public record TotalCheck(long sum, long expected, int unknown) {
        public boolean ok() { return unknown == 0 && sum == expected; }
        public long diff() { return expected - sum; }
    }

    public TotalCheck checkTotal(long expected) {
        long sum = 0;
        int unknown = 0;
        for (Row r : rows()) {
            if (r.value() == null) unknown++;
            else sum += r.value();
        }
        return new TotalCheck(sum, expected, unknown);
    }

    /** Foydalanuvchi kiritgan summa («137 619 391,46») → tiyin; xato — IllegalArgumentException. */
    public static long parseSum(String s) { return tiyin(s); }

    public boolean frozen() { return cfg.openingFrozen(); }

    /** Bog'langan hisoblar nomi bo'yicha (raqamlar shu tartibda). */
    public List<Row> rows() {
        Map<String, Long> draft = parseDraft(cfg.get(AdeskConfig.OPENING_DRAFT).orElse(""));
        List<AdeskLink> ls = new ArrayList<>();
        for (AdeskLink l : repo.findByKind(AdeskLink.ACCOUNT)) if (AdeskSyncService.linked(l)) ls.add(l);
        ls.sort(Comparator.comparing(l -> l.getName() == null ? l.getMsKey() : l.getName()));
        List<Row> out = new ArrayList<>();
        int i = 0;
        for (AdeskLink l : ls) out.add(new Row(++i, l.getMsKey(), l.getName() == null ? l.getMsKey() : l.getName(), num(l.getHash()), draft.get(l.getMsKey())));
        return out;
    }

    /** «2 = 54 845 000» qatorlari (bir nechta) → hisob kaliti → tiyin. Xato — IllegalArgumentException (foydalanuvchiga ko'rsatiladi). */
    public Map<String, Long> parseOpenings(String text, List<Row> rows) {
        Map<String, Long> out = new LinkedHashMap<>();
        for (String line : text.split("\\R")) {
            if (line.isBlank()) continue;
            Matcher m = LINE.matcher(line);
            if (!m.matches()) throw new IllegalArgumentException("«" + line.trim() + "» — «raqam = summa» shaklida yozing");
            out.put(row(rows, m.group(1)).accountKey(), tiyin(m.group(2)));
        }
        if (out.isEmpty()) throw new IllegalArgumentException("qiymat yo'q");
        return out;
    }

    /** «2 = 31.10.2026 00009 -54 580 521» → ma'lum korrektirovka (chiqim — minus bilan). */
    public KnownAdj parseAdjustment(String text, List<Row> rows) {
        Matcher m = LINE.matcher(text.trim());
        if (!m.matches()) throw new IllegalArgumentException("«raqam = sana № summa» shaklida yozing");
        Row r = row(rows, m.group(1));
        String[] p = m.group(2).trim().split("\\s+", 3);
        if (p.length < 3) throw new IllegalArgumentException("sana, raqam va summa kerak: «31.10.2026 00009 -54 580 521»");
        LocalDate d;
        try { d = LocalDate.parse(p[0], RU); } catch (Exception e) { throw new IllegalArgumentException("sana dd.MM.yyyy bo'lsin"); }
        long t = tiyin(p[2]);   // 2026-12-03: 0 — MoySklad'da o'chirilgan/проведён emas: ro'yxatdan olib tashlanadi (addKnown)
        return new KnownAdj(r.accountKey(), d, p[1].replace("№", "").trim(), t);
    }

    public void saveDraft(Map<String, Long> m) {
        Map<String, Long> all = parseDraft(cfg.get(AdeskConfig.OPENING_DRAFT).orElse(""));
        all.putAll(m);
        StringJoiner sj = new StringJoiner(";");
        all.forEach((k, v) -> sj.add(k + "=" + v));
        cfg.set(AdeskConfig.OPENING_DRAFT, sj.toString());
    }

    public void clearDraft() { cfg.set(AdeskConfig.OPENING_DRAFT, ""); }

    /**
     * Ma'lum korrektirovka qo'shiladi (o'sha hisob va sana bo'lsa — almashtiriladi). Summa 0 — ro'yxatdan olib tashlanadi: keyingi to'liq
     * sinxron Adesk'dagi yozuvni ham o'chiradi (MoySklad qoldig'i tasdiqlasa).
     */
    public void addKnown(KnownAdj k) {
        List<KnownAdj> all = new ArrayList<>(known());
        all.removeIf(x -> x.key().equals(k.key()));
        if (k.signedTiyin() != 0) all.add(k);
        cfg.set(AdeskConfig.KNOWN_ADJ, formatKnown(all));
    }

    /** adesk.knownAdj qiymati: «hisobKaliti|yyyy-MM-dd|raqam|±tiyin;…» (summa 0 — yozilmaydi). */
    public static String formatKnown(List<KnownAdj> all) {
        StringJoiner sj = new StringJoiner(";");
        for (KnownAdj x : all) if (x.signedTiyin() != 0) sj.add(x.accountKey() + "|" + x.date() + "|" + x.number() + "|" + x.signedTiyin());
        return sj.toString();
    }

    public List<KnownAdj> known() { return parseKnown(cfg.get(AdeskConfig.KNOWN_ADJ).orElse("")); }

    public static List<KnownAdj> parseKnown(String raw) {
        List<KnownAdj> out = new ArrayList<>();
        if (raw == null) return out;
        for (String part : raw.split(";")) {
            String[] p = part.trim().split("\\|");
            if (p.length != 4) continue;
            try { out.add(new KnownAdj(p[0], LocalDate.parse(p[1]), p[2], Long.parseLong(p[3]))); } catch (Exception ignored) { }
        }
        return out;
    }

    /** Muzlatish: har bog'langan hisob uchun qiymat (kiritilgani yoki hozirgisi) hash'ga yoziladi, adesk.openingFrozen=1. Soni qaytadi. */
    public int freeze() {
        int n = 0;
        Map<String, Long> draft = parseDraft(cfg.get(AdeskConfig.OPENING_DRAFT).orElse(""));
        for (AdeskLink l : repo.findByKind(AdeskLink.ACCOUNT)) {
            if (!AdeskSyncService.linked(l)) continue;
            Long v = draft.containsKey(l.getMsKey()) ? draft.get(l.getMsKey()) : num(l.getHash());
            if (v == null) continue;   // qiymati noma'lum — keyingi to'liq sinxron hisoblaydi va o'sha muzlaydi
            l.setHash(String.valueOf(v));
            l.setUpdatedAt(Instant.now());
            repo.save(l);
            n++;
        }
        cfg.set(AdeskConfig.OPENING_FROZEN, "1");
        clearDraft();
        return n;
    }

    /** Muzlatishni bekor qilish: keyingi to'liq sinxron boshlang'ich qoldiqni avvalgidek qayta hisoblaydi. */
    public void unfreeze() { cfg.set(AdeskConfig.OPENING_FROZEN, "0"); }

    /* ==================== yordamchilar ==================== */

    private static Row row(List<Row> rows, String no) {
        int i;
        try { i = Integer.parseInt(no.trim()); } catch (NumberFormatException e) { throw new IllegalArgumentException("hisob raqami noto'g'ri: " + no); }
        if (i < 1 || i > rows.size()) throw new IllegalArgumentException(i + "-raqamli hisob yo'q (1–" + rows.size() + ")");
        return rows.get(i - 1);
    }

    /** «54 845 000», «-54 580 521», «1 500 000,50» → tiyin. */
    static long tiyin(String s) {
        String t = s.replace(" ", "").replace(" ", "").replace("_", "").replace(',', '.').trim();
        try { return new BigDecimal(t).movePointRight(2).setScale(0, java.math.RoundingMode.HALF_UP).longValueExact(); }
        catch (Exception e) { throw new IllegalArgumentException("«" + s.trim() + "» — summa emas"); }
    }

    private static Long num(String s) {
        try { return s == null || s.isBlank() ? null : Long.parseLong(s.trim()); } catch (NumberFormatException e) { return null; }
    }

    private static Map<String, Long> parseDraft(String raw) {
        Map<String, Long> m = new LinkedHashMap<>();
        for (String p : raw.split(";")) {
            int eq = p.lastIndexOf('=');
            if (eq <= 0) continue;
            try { m.put(p.substring(0, eq).trim(), Long.parseLong(p.substring(eq + 1).trim())); } catch (NumberFormatException ignored) { }
        }
        return m;
    }
}
