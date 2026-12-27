package uz.kassa.service.adesk;

import uz.kassa.domain.AdeskLink;
import uz.kassa.service.adesk.AdeskMsReader.MsOrg;

import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 📒 Bitta sinxron yurishi holati: keshlar (MoySklad ma'lumotnomalari, Adesk id xaritalari, bog'lanishlar),
 * hisoblagichlar, jarayon matni va to'xtatish bayrog'i. Bitta oqimda ishlatiladi; panel faqat o'qiydi.
 */
public class AdeskRun {

    public final boolean full;
    public final LocalDateTime startedAt;
    /** Yurish boshlangan lahza — shu yurishda yozilgan bog'lanishlar «yangi» hisoblanadi (Adesk ro'yxatida hali ko'rinmasa ham tiklanmaydi). */
    public final java.time.Instant startedInstant = java.time.Instant.now();
    private final AtomicBoolean stop;

    public volatile String stage = "boshlanmoqda";
    public volatile String progress = "";

    /* MoySklad ma'lumotnomalari */
    public Map<String, String> currencies = Map.of();
    public List<MsOrg> orgs = List.of();
    public Map<String, String> expenseItems = Map.of();   // id → nom
    public Map<String, String> employees = Map.of();      // id → ism
    /** Davr boshidan bugungacha BARCHA pul hujjatlari (to'liq yurishda bir marta o'qiladi; boshlang'ich qoldiq ham shundan). */
    public List<AdeskMsReader.MsMoneyDoc> allMoney;
    /** allMoney bilan bir suratda o'qilgan joriy qoldiqlar (boshlang'ich qoldiq hisobi uchun). */
    public Map<String, Long> balances;

    /* MoySklad → Adesk id */
    public final Map<String, Long> orgLe = new HashMap<>();          // orgId → legal entity
    public final Map<String, Long> account = new HashMap<>();        // "<orgId>:<acc|CASH>" → bank account
    public final Map<Long, String> accountByAd = new HashMap<>();    // bank account → kalit
    public final Map<String, Long> catIn = new HashMap<>();          // statya nomi → id (kirim)
    public final Map<String, Long> catOut = new HashMap<>();         // statya nomi → id (chiqim)
    /** B5: adesk_cat_map — MoySklad statyasi (expenseItem id) → Adesk statyasi id; faqat yaratishda ishlatiladi. */
    public final Map<String, Long> catTable = new HashMap<>();
    /** B7: «Розничный покупатель» Adesk id (yurish ichida bir marta aniqlanadi). */
    public Long retailBuyer;
    /** 2026-11-30: MoySklad'da o'zgargan Adesk-manbali hujjat — ommaviy bo'lsa tasdiq kutadi (raqam, hujjat turi, «eski → yangi»). */
    public record MsFix(String number, String document, List<String> changes) {}
    public final List<MsFix> msFixPending = Collections.synchronizedList(new ArrayList<>());
    /** B8: yurishda yuz bergan xodim xatosi voqealari — AdeskRunner kunlik hisobotgacha navbatga (adesk.staffQueue) yozadi. */
    public final List<StaffIssue> staffEvents = Collections.synchronizedList(new ArrayList<>());
    public Long stockLe;
    /** Operatsiyalar yoziladigan Adesk proyekti (null — proyektsiz). */
    public Long projectId;
    /** Adesk'dagi operatsiyalar izoh|hisob|summa|sana → id (dangasa; mavjud operatsiyani qayta bog'lash uchun). */
    public Map<String, Long> existingTx;
    /** 🤖 MCP «resync»: faqat shu MoySklad hujjatlari (id → entity); null — oddiy yurish. Kursor, restore, reverse tegilmaydi. */
    public Map<String, String> only;

    /* bog'lanishlar keshi: kind → (msKey → link) */
    private final Map<String, Map<String, AdeskLink>> links = new HashMap<>();

    /* hisoblagichlar va izohlar */
    public final Map<String, Integer> stats = new ConcurrentHashMap<>();
    public final List<String> notes = Collections.synchronizedList(new ArrayList<>());
    public volatile String fatal;
    public volatile boolean staleDb;
    /** MoySklad 403 bergan bo'limlar (cashin, demand, counterparty …): faqat ular to'xtadi, kursori joyida, bog'lanishlari o'chirilmaydi. */
    public final Set<String> forbidden = ConcurrentHashMap.newKeySet();
    /** Pul hujjatlari to'liq o'qilmadi (403) — boshlang'ich qoldiq hisoblanmaydi, Adesk'dagi qiymat o'zgartirilmaydi. */
    public volatile boolean openingsBlocked;
    /** B2.7: chegaradan ko'p o'chirish — bajarilmadi, tasdiq kerak: kind (MONEY/COMMIT) → {rejadagi soni, chegara}. */
    public final Map<String, int[]> massDelete = new ConcurrentHashMap<>();
    /** B4: qoldiq va hujjatlar bir suratda o'qildi (o'qish davomida pul harakati bo'lmadi) — korrektirovka faqat shunda yoziladi. */
    public volatile boolean snapshotStable;
    /** B4: shu yurishda Adesk'ka yozilgan YANGI korrektirovkalar (SuperAdmin'ga aytiladi; tiklanganlar emas). */
    public record AdjNote(String account, java.time.LocalDate date, long signedTiyin, String number) {}
    public final List<AdjNote> adjustmentsWritten = Collections.synchronizedList(new ArrayList<>());
    /** B3: kunlik solishtirish hisoboti haqiqatan yuborildi (REPORT_SENT faqat shunda yoziladi). */
    public volatile boolean reportSent;
    /** Shu yurishda ishlatilgan ommaviy o'chirish tasdiqlari (kind). */
    public final Set<String> approvalsUsed = ConcurrentHashMap.newKeySet();

    public AdeskRun(boolean full, LocalDateTime startedAt, AtomicBoolean stop) {
        this.full = full;
        this.startedAt = startedAt;
        this.stop = stop;
    }

    public boolean stopped() { return stop.get() || fatal != null; }

    public void inc(String key) { inc(key, 1); }
    public void inc(String key, int n) { if (n != 0) stats.merge(key, n, Integer::sum); }
    public int get(String key) { return stats.getOrDefault(key, 0); }

    /** 31.08 (davr boshi) yozuvlari o'zgargani: Adesk boshlang'ich kapitalni o'zi yangilamaydi — «Собрать заново» gacha Активы − Пассивы shuncha siljiydi. */
    private long capital;
    private final List<String> capitalWhy = new ArrayList<>();
    public synchronized void capital(String why, long tiyin) {
        if (tiyin == 0) return;
        capital += tiyin;
        capitalWhy.add(why);
    }
    public synchronized long capital() { return capital; }
    public synchronized List<String> capitalWhy() { return List.copyOf(capitalWhy); }

    /** 🟰 Balansni buzadigan, bot o'zi tuzatmaydigan holatlar — SuperAdmin'ga bir marta aytiladi. */
    public final List<String> levelWarnings = Collections.synchronizedList(new ArrayList<>());

    public void note(String s) { if (notes.size() < 40) notes.add(s); }

    public Map<String, AdeskLink> links(String kind) { return links.get(kind); }
    public void putLinks(String kind, Map<String, AdeskLink> m) { links.put(kind, m); }
    public boolean hasLinks(String kind) { return links.containsKey(kind); }
}
