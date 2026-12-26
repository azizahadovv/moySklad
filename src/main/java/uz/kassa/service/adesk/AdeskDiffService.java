package uz.kassa.service.adesk;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import uz.kassa.domain.AdeskLink;
import uz.kassa.repo.AdeskLinkRepo;
import uz.kassa.service.adesk.AdeskClient.AdCommit;
import uz.kassa.service.adesk.AdeskClient.AdTx;
import uz.kassa.service.adesk.AdeskMsReader.MsGoodsDoc;
import uz.kassa.service.adesk.AdeskMsReader.MsMoneyDoc;
import uz.kassa.service.adesk.MsAuditReader.MsAuditEvent;
import uz.kassa.service.moysklad.MoySkladClient;

import java.time.*;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static uz.kassa.domain.AdeskLink.*;

/**
 * 🤖 Hujjat darajasidagi Adesk ↔ MoySklad solishtirish va har farqning sababi (spec §3 G1–G2, §6) — MCP vositalari va
 * tuzatishlar uchun YAGONA moslash qoidasi. 2026-11-09 da tashqi skript bilan tekshirilgan tartib:
 *  1) bog'lanish jadvali (adesk_link MONEY/COMMIT); 2) MoySklad izohidagi «[Adesk #N]»; 3) Adesk izohidagi
 *  «MS <hujjat> №<raqam>» (perevod legida «→ <hujjat> №<raqam>»), eng yaxshi nomzod — sana (+2) va summa (+3) mos.
 * Adesk'ning o'zi pul operatsiyasidan yaratgan начисления (isShipment=false) solishtirilmaydi. MoySklad'da проведён
 * bo'lmagan yoki 0 so'mlik hujjat — qoida bo'yicha o'tmaydi (sanaladi, farq emas). Summalar tiyinda, kurs bo'yicha so'mda.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class AdeskDiffService {

    public enum DiffKind { MS_ONLY, ADESK_ONLY, AMOUNT_OR_DATE, DUPLICATE, NOT_COUNTED_IN_MS }

    /** fixAction: resync | remove_adesk_record | relink | align | link_account | run_sync | wait | manual. */
    public record Diff(DiffKind kind, String entity, String msId, String msNumber, LocalDate msDate, Long msTiyin,
                       List<Long> adeskIds, LocalDate adDate, Long adTiyin, String account, String counterparty,
                       String cause, String evidence, String fixAction, ObjectNode fixTarget) {}

    /** preparing — katta davr fonda hisoblanmoqda (diffs — oldingi natija yoki bo'sh). */
    public record DiffReport(LocalDate from, LocalDate to, Instant builtAt, int msDocs, int matched, List<Diff> diffs,
                             Map<String, Integer> notTransferredByRule, boolean preparing) {}

    static final int MAX_LOOKUPS = 30;
    static final Duration CACHE_TTL = Duration.ofMinutes(10);
    static final Duration FRESH = Duration.ofMinutes(15);
    private static final JsonNodeFactory JN = JsonNodeFactory.instance;
    private static final DateTimeFormatter DT = DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm");
    private static final DateTimeFormatter D = DateTimeFormatter.ofPattern("dd.MM.yyyy");
    private static final Map<String, String> RU = new LinkedHashMap<>();
    static {
        for (String e : List.of("cashin", "cashout", "paymentin", "paymentout", "demand", "supply", "salesreturn", "purchasereturn",
                "retaildemand", "retailsalesreturn"))
            RU.put(e, AdeskSyncService.ruName(e));
    }
    private static final Pattern MONEY_REF = Pattern.compile("(?:MS |→ )(Приходный ордер|Расходный ордер|Входящий платёж|Исходящий платёж) №([^\\s·→…]+)");
    private static final Pattern GOODS_HEAD = Pattern.compile("^MS (Отгрузка|Приёмка|Возврат покупателя|Возврат поставщику|Розничная продажа|Розничный возврат) №(\\S+)$");
    private static final Pattern AD_MARK = Pattern.compile("\\[Adesk #(\\d+)");
    private static final Pattern DUP_MARK = Pattern.compile("\\[Adesk #\\d+.* · MS ");

    private final AdeskConfig cfg;
    private final AdeskClient ad;
    private final AdeskMsReader msr;
    private final AdeskLinkRepo repo;
    private final MsAuditReader audit;
    private final MoySkladClient ms;

    /** Hozirgi vaqt (bot vaqti) — testda almashtiriladi. */
    Supplier<LocalDateTime> now = this::zoneNow;
    /**
     * 2026-12-03: har fon ishi o'z oqimida (avval bitta oqim edi — osilgan ish bot qayta ishga tushguncha hamma keyingi davrlarni
     * to'sardi). Bir vaqtda faqat bitta fon ishi: {@link #job}.
     */
    private final ExecutorService bg = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "adesk-diff");
        t.setDaemon(true);
        return t;
    });

    private LocalDateTime zoneNow() { return LocalDateTime.now(cfg.zone()); }

    @PreDestroy
    void shutdown() { bg.shutdownNow(); }

    /* ==================== kesh va fon ishi ==================== */

    /** HTTP so'rov fon ishini shuncha kutadi (ms); ulgurmasa — «tayyorlanmoqda» qaytadi, hisob fonda davom etadi. */
    volatile long waitMs = 45_000;

    /** ≤ shuncha kunlik davr so'rovning o'zida hisoblanadi (fon ishisiz). */
    static final long SYNC_DAYS = 31;
    static final int CACHE_SIZE = 8;

    /** Fon ishining holati (MCP javobida ko'rsatiladi). */
    public record JobState(LocalDate from, LocalDate to, Instant startedAt, Instant finishedAt, String stage, String error, boolean running) {}

    /** Fon ishi shundan uzoq yursa — osilgan deb bekor qilinadi va so'ralgan davr uchun yangisi boshlanadi. */
    volatile Duration maxRun = Duration.ofMinutes(10);

    /** Natijalar davr bo'yicha («from|to»), oxirgi {@value #CACHE_SIZE} tasi (avval bitta katak edi — davrlar navbatlashsa qayta hisoblanardi). */
    private final Map<String, DiffReport> cache = Collections.synchronizedMap(new LinkedHashMap<>(16, 0.75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<String, DiffReport> e) { return size() > CACHE_SIZE; }
    });

    private static final class Job {
        final LocalDate from, to;
        final Instant startedAt = Instant.now();
        volatile Future<?> future;
        volatile String stage = "boshlandi";
        volatile Instant finishedAt;
        volatile String error;
        volatile boolean cancelled;
        Job(LocalDate from, LocalDate to) { this.from = from; this.to = to; }
        boolean running() { return finishedAt == null; }
        boolean is(LocalDate f, LocalDate t) { return from.equals(f) && to.equals(t); }
        JobState state() { return new JobState(from, to, startedAt, finishedAt, stage, error, running()); }
    }

    /** Joriy yoki oxirgi fon ishi. */
    private volatile Job job;

    /** ≤31 kunlik davr: hozir so'rov ichida hisoblanayotganlari (davr bo'yicha). */
    private final Map<String, java.util.concurrent.CompletableFuture<DiffReport>> inflight = new java.util.concurrent.ConcurrentHashMap<>();

    /** Joriy yoki oxirgi fon ishining holati; bo'lmasa null. */
    public JobState job() {
        Job j = job;
        return j == null ? null : j.state();
    }

    /**
     * 10 daqiqalik kesh (davr bo'yicha). ≤{@value #SYNC_DAYS} kun — so'rovning o'zida hisoblanadi, xato bo'lsa exception.
     * Kattarog'i — fon ishida (bir vaqtda bitta): so'rov uni waitMs kutadi, ulgurmasa preparing=true. Boshqa davr hisoblanayotgan
     * bo'lsa — kutmaydi, darhol preparing (qaysi davr ekani {@link #job()} da). Fon ishi yiqilsa — keyingi so'rov xatoni oladi
     * (refresh=true yoki 10 daqiqadan keyin qayta boshlanadi). maxRun dan uzoq yurgan ish bekor qilinadi.
     */
    public DiffReport cachedOrRefresh(LocalDate from, LocalDate to, boolean refresh) {
        String key = from + "|" + to;
        DiffReport c = cache.get(key);
        if (c != null && !refresh && fresh(c)) return c;
        if (ChronoUnit.DAYS.between(from, to) + 1 <= SYNC_DAYS) {
            // shu davr hozir hisoblanayotgan bo'lsa — o'sha natija kutiladi (mijoz qayta urinsa ikkinchi to'liq hisob boshlanmaydi)
            java.util.concurrent.CompletableFuture<DiffReport> mine = new java.util.concurrent.CompletableFuture<>();
            java.util.concurrent.CompletableFuture<DiffReport> other = inflight.putIfAbsent(key, mine);
            if (other != null) {
                try { return other.join(); }
                catch (java.util.concurrent.CompletionException | java.util.concurrent.CancellationException e) {
                    throw new IllegalStateException("Solishtirish bajarilmadi: " + msg(e.getCause() != null ? e.getCause() : e));
                }
            }
            try {
                DiffReport r = compute(from, to);
                cache.put(key, r);
                mine.complete(r);
                return r;
            } catch (RuntimeException e) {
                mine.completeExceptionally(e);
                log.warn("Adesk solishtirish ({} – {}): {}", from, to, e.toString());
                throw new IllegalStateException("Solishtirish bajarilmadi: " + msg(e), e);
            } finally {
                inflight.remove(key, mine);
            }
        }
        Job j;
        synchronized (this) {
            j = job;
            if (j != null && j.running() && Duration.between(j.startedAt, Instant.now()).compareTo(maxRun) > 0) {
                j.cancelled = true;
                if (j.future != null) j.future.cancel(true);
                j.error = "vaqt tugadi (" + maxRun.toSeconds() + " s dan ortiq) — bekor qilindi";
                j.stage = "bekor qilindi";
                j.finishedAt = Instant.now();
                log.warn("Adesk solishtirish ({} – {}) osilib qoldi — bekor qilindi", j.from, j.to);
                // shu davrni so'ragan odam xatoni oladi (pastda); boshqa davr — o'z ishini boshlaydi
            }
            if (j != null && j.running() && !j.is(from, to)) return preparing(from, to, c);   // boshqa davr — kutmaydi
            if (j != null && !j.running() && j.is(from, to) && j.error != null && !refresh
                    && Duration.between(j.finishedAt, Instant.now()).compareTo(CACHE_TTL) <= 0)
                throw new IllegalStateException("Solishtirish bajarilmadi: " + j.error);
            if (j == null || !j.running()) j = start(from, to);
        }
        try {
            j.future.get(waitMs, TimeUnit.MILLISECONDS);
        } catch (java.util.concurrent.TimeoutException | java.util.concurrent.CancellationException e) {
            return preparing(from, to, c);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return preparing(from, to, c);
        } catch (java.util.concurrent.ExecutionException e) {
            throw new IllegalStateException("Solishtirish bajarilmadi: " + msg(e.getCause()));
        }
        if (j.error != null) throw new IllegalStateException("Solishtirish bajarilmadi: " + j.error);
        DiffReport done = cache.get(key);
        return done != null ? done : preparing(from, to, c);
    }

    private Job start(LocalDate from, LocalDate to) {
        Job j = new Job(from, to);
        job = j;
        j.future = bg.submit(() -> {
            try {
                DiffReport r = compute(from, to, s -> j.stage = s);
                if (!j.cancelled) cache.put(from + "|" + to, r);
            } catch (Throwable e) {   // Error ham — aks holda iz qolmaydi
                if (!j.cancelled) {
                    j.error = msg(e);
                    log.warn("Adesk solishtirish ({} – {}): {}", from, to, e.toString());
                }
            } finally {
                if (!j.cancelled) {
                    j.stage = j.error == null ? "tugadi" : "xato";
                    j.finishedAt = Instant.now();
                }
            }
        });
        return j;
    }

    private static boolean fresh(DiffReport c) {
        return c.builtAt() != null && Duration.between(c.builtAt(), Instant.now()).compareTo(CACHE_TTL) <= 0;
    }

    /** Oldingi natija (shu davr bo'lsa) yoki bo'sh — preparing=true bilan. */
    private static DiffReport preparing(LocalDate from, LocalDate to, DiffReport c) {
        if (c != null) return new DiffReport(c.from(), c.to(), c.builtAt(), c.msDocs(), c.matched(), c.diffs(), c.notTransferredByRule(), true);
        return new DiffReport(from, to, null, 0, 0, List.of(), Map.of(), true);
    }

    private static String msg(Throwable e) {
        return e == null ? "noma'lum xato" : e.getMessage() != null ? e.getMessage() : e.toString();
    }

    /** Testlar uchun: joriy fon ishi tugashini kutadi. */
    void awaitBackground() throws Exception {
        Job j = job;
        if (j != null && j.future != null) j.future.get(2, TimeUnit.MINUTES);
    }

    /* ==================== solishtirish ==================== */

    /** MoySklad hujjati yoki Adesk yozuvi (umumiy ko'rinish). */
    private record Doc(String id, String entity, String number, LocalDate date, long tiyin, boolean ok, String desc,
                       String agentType, String agentId, String accountKey, LocalDateTime updated, boolean money) {}

    private record Ad(long id, boolean commit, boolean income, long tiyin, LocalDate date, String desc, Long accountId,
                      String accountName, boolean transfer, Long pairedId, boolean shipment) {
        String key() { return (commit ? "c:" : "t:") + id; }
    }

    public DiffReport compute(LocalDate from, LocalDate to) { return compute(from, to, st -> { }); }

    /** stage — fon ishining joriy bosqichi (MCP javobida ko'rinadi). */
    DiffReport compute(LocalDate from, LocalDate to, java.util.function.Consumer<String> stage) {
        stage.accept("MoySklad pul hujjatlari");
        Map<String, String> cur = msr.currencies();
        List<Doc> docs = new ArrayList<>();
        Map<String, Integer> rule = new TreeMap<>();
        Set<String> off = cfg.offAccounts();
        for (MsMoneyDoc d : msr.moneyDocs(from, to, null, cur))
            if (off.contains(d.accountKey())) rule.merge("hisob uzilgan", 1, Integer::sum);   // 🚫 uzilgan hisob — sinxron ataylab yubormaydi
            else docs.add(new Doc(d.id(), d.entity(), d.number(), d.date(), d.sumTiyin(), d.applicable() && d.sumTiyin() > 0, d.description(),
                    d.agentType(), d.agentId(), d.accountKey(), d.updated(), true));
        stage.accept("MoySklad tovar hujjatlari");
        for (String e : AdeskMsReader.goodsEntities(cfg.retail()).keySet()) {   // B7: chakana — sozlama yoqiq bo'lsa
            List<MsGoodsDoc> gd;
            try { gd = msr.goodsDocsLite(e, from, to); }
            catch (uz.kassa.service.moysklad.MsAuthException ex) {
                if (!ex.forbidden()) throw ex;
                rule.merge("403: " + AdeskSyncService.ruName(e) + " ўқилмади", 1, Integer::sum);   // qolganlari solishtiriladi
                continue;
            }
            for (MsGoodsDoc d : gd)
                docs.add(new Doc(d.id(), d.entity(), d.number(), d.date(), d.sumTiyin(), d.applicable() && d.sumTiyin() > 0, d.description(),
                        d.agentType(), d.agentId(), null, d.updated(), false));
        }
        stage.accept("Adesk operatsiyalari");
        List<Ad> ads = new ArrayList<>();
        for (AdTx t : ad.transactions(from, to))
            if (!t.planned()) ads.add(new Ad(t.id(), false, t.income(), Math.abs(t.signedTiyin()), t.date(), nz(t.description()), t.accountId(),
                    nz(t.accountName()), t.transfer(), t.pairedId(), true));
        stage.accept("Adesk majburiyatlari");
        // 2026-12-03: «Faqat summa» rejimidagi xaridor qaytarishi pozitsiyasiz — Adesk unga isShipment=false beradi. Bot bog'lagan yozuv
        // hujjat sifatida olinadi (avval 79 ta qaytarish «Adesk'da o'chirilgan» deb ko'rsatilardi); bog'lanmagan isShipment=false —
        // Adesk pul operatsiyasidan o'zi yaratgani — avvalgidek olinmaydi.
        Set<Long> botCommits = new HashSet<>();
        for (AdeskLink l : repo.findByKind(COMMIT)) if (linked(l)) botCommits.add(l.getAdeskId());
        Set<Long> debts = new HashSet<>();   // 💳 boshlang'ich qarz / qarz korrektirovkasi — tovar hujjati emas
        for (AdeskLink l : repo.findByKind(DEBT)) if (linked(l)) debts.add(l.getAdeskId());
        for (AdeskLink l : repo.findByKind(STOCK)) if (linked(l) && !l.getMsKey().startsWith(AdeskStockDocService.LOSS)) debts.add(l.getAdeskId());   // 📦 оприходование
        for (AdCommit c : ad.commitments(from, to))
            if (debts.contains(c.id())) continue;
            else if (c.shipment() || botCommits.contains(c.id())) ads.add(new Ad(c.id(), true, c.type() == 1 || AdeskSyncService.tiyin(c.amount()) < 0,   // manfiy otgruzka — qaytarish
                    Math.abs(AdeskSyncService.tiyin(c.amount())), c.date(), nz(c.description()), null, "",
                    false, null, true));

        stage.accept("solishtirish");
        Ctx x = new Ctx();
        for (AdeskLink l : repo.findByKind(MONEY)) x.money.put(l.getMsKey(), l);
        for (AdeskLink l : repo.findByKind(COMMIT)) x.commit.put(l.getMsKey(), l);
        for (AdeskLink l : repo.findByKind(ACCOUNT)) if (linked(l)) { x.accName.put(l.getMsKey(), nz(l.getName())); x.adAcc.add(l.getAdeskId()); }
        for (AdeskLink l : repo.findByKind(ADJUST)) if (linked(l)) x.adjust.add(l.getAdeskId());
        Map<String, Ad> adByKey = new LinkedHashMap<>();
        ads.forEach(a -> adByKey.put(a.key(), a));
        Map<String, List<Ad>> pairs = new HashMap<>();
        Set<String> used = new HashSet<>();

        // 1. bog'lanish jadvali
        for (Doc d : docs) {
            AdeskLink l = x.link(d);
            if (!linked(l)) continue;
            Ad a = adByKey.get((d.money() ? "t:" : "c:") + l.getAdeskId());
            if (a != null && used.add(a.key())) pairs.computeIfAbsent(d.id(), k -> new ArrayList<>()).add(a);
        }
        // 2. MoySklad izohidagi «[Adesk #N]» (Adesk'da kiritilgan hujjat)
        for (Doc d : docs) {
            if (!d.money() || pairs.containsKey(d.id())) continue;
            Long n = mark(d.desc());
            Ad a = n == null ? null : adByKey.get("t:" + n);
            if (a != null && used.add(a.key())) pairs.computeIfAbsent(d.id(), k -> new ArrayList<>()).add(a);
        }
        // 3. Adesk izohidagi «MS <hujjat> №<raqam>»
        Map<String, List<Doc>> byNum = new HashMap<>();
        for (Doc d : docs) byNum.computeIfAbsent(d.entity() + "|" + d.number(), k -> new ArrayList<>()).add(d);
        for (Ad a : ads) {
            if (used.contains(a.key())) continue;
            String[] ref = ref(a);
            if (ref == null) continue;
            List<Doc> cands = byNum.getOrDefault(ref[0] + "|" + ref[1], List.of());
            Doc best = best(cands.stream().filter(d -> !pairs.containsKey(d.id())).toList(), a);
            if (best == null) best = best(cands, a);
            if (best == null) continue;
            pairs.computeIfAbsent(best.id(), k -> new ArrayList<>()).add(a);
            used.add(a.key());
        }

        // natija
        List<Diff> diffs = new ArrayList<>();
        int msDocs = 0, matched = 0;
        for (Doc d : docs) {
            List<Ad> got = pairs.getOrDefault(d.id(), List.of());
            if (!d.ok()) {
                if (got.isEmpty()) rule.merge(d.tiyin() <= 0 ? "0 so'm" : "проведён emas", 1, Integer::sum);
                else diffs.add(notCounted(d, got));
                continue;
            }
            msDocs++;
            if (got.isEmpty()) { diffs.add(msOnly(x, d)); continue; }
            matched++;
            Ad keep = got.get(0);
            AdeskLink l = x.link(d);
            if (got.size() > 1) {
                for (Ad a : got) if (linked(l) && l.getAdeskId() == a.id()) keep = a;
                diffs.add(duplicate(x, d, got, keep));
            }
            if (keep.tiyin() != d.tiyin() || !Objects.equals(keep.date(), d.date())) diffs.add(amountOrDate(x, d, keep, l));
        }
        Set<String> done = new HashSet<>();
        for (Ad a : ads) {
            if (used.contains(a.key()) || done.contains(a.key())) continue;
            if (!a.commit() && x.adjust.contains(a.id())) continue;   // B4: korrektirovka — MoySklad qoldig'idan, farq emas
            List<Ad> group = new ArrayList<>(List.of(a));
            if (a.transfer() && a.pairedId() != null) {
                Ad p = adByKey.get("t:" + a.pairedId());
                if (p != null && !used.contains(p.key())) group.add(p);
            }
            group.forEach(g -> done.add(g.key()));
            diffs.add(adeskOnly(x, group));
        }
        if (Objects.equals(from, cfg.start())) diffs.addAll(preStartDuplicates(x, from));
        return new DiffReport(from, to, Instant.now(), msDocs, matched, diffs, rule, false);
    }

    static final int PRE_DAYS = 366;

    /**
     * 2026-12-03: davr boshidan oldingi bog'lanmagan Adesk operatsiyasi MoySklad hujjatini (izohdagi «MS … №N», summa, sana) takrorlasa —
     * DUPLICATE farq va o'chirish taklifi. MS hujjati davr boshidagi qoldiqda allaqachon bor — Adesk'da summa ikki marta sanalgan
     * (29.08 «Зарплата… MS Расходный ордер №02046 (қўлда киритилди)», 1 500 000).
     */
    private List<Diff> preStartDuplicates(Ctx x, LocalDate from) {
        List<Diff> out = new ArrayList<>();
        List<AdTx> pre;
        try { pre = ad.transactions(from.minusDays(PRE_DAYS), from.minusDays(1)); }
        catch (AdeskHttp.AdeskException e) { if (e.fatal) throw e; return out; }
        Set<Long> linkedMoney = new HashSet<>();
        for (AdeskLink l : x.money.values()) if (linked(l)) linkedMoney.add(l.getAdeskId());
        for (AdTx t : pre) {
            if (t.planned() || t.transfer() || t.date() == null || !t.date().isBefore(from) || linkedMoney.contains(t.id())) continue;
            if (!x.canLookup()) break;
            Optional<MsMoneyDoc> m = preStartTwin(msr, t);
            if (m.isEmpty()) continue;
            MsMoneyDoc d = m.get();
            ObjectNode target = JN.objectNode();
            target.withArray("transactions").add(t.id());
            out.add(new Diff(DiffKind.DUPLICATE, d.entity(), d.id(), d.number(), d.date(), d.sumTiyin(), List.of(t.id()), t.date(),
                    Math.abs(t.signedTiyin()), nz(t.accountName()), "",
                    "Davr boshidan (" + from.format(D) + ") oldingi Adesk operatsiyasi MoySklad " + RU.getOrDefault(d.entity(), d.entity()) + " №"
                            + d.number() + " ni takrorlaydi — u " + from.format(D) + " boshlang'ich qoldig'ida allaqachon bor, Adesk'da summa ikki marta "
                            + "sanalgan. Adesk yozuvi o'chiriladi",
                    "", "remove_adesk_record", target));
        }
        return out;
    }

    /** Adesk izohidagi «MS <pul hujjati> №N» bo'yicha MoySklad hujjati — o'tkazilgan, summa (tiyin) va sana mos bo'lsa. O'qilmasa — bo'sh. */
    static Optional<MsMoneyDoc> preStartTwin(AdeskMsReader msr, AdTx t) {
        Matcher mt = MONEY_REF.matcher(t.description() == null ? "" : t.description());
        if (!mt.find() || t.date() == null) return Optional.empty();
        String entity = null;
        for (var e : RU.entrySet()) if (e.getValue().equals(mt.group(1))) entity = e.getKey();
        if (entity == null) return Optional.empty();
        long abs = Math.abs(t.signedTiyin());
        try {
            for (AdeskMsReader.MsDocRef r : msr.findByNumber(entity, mt.group(2))) {
                if (r.date() != null && !r.date().equals(t.date())) continue;
                Optional<MsMoneyDoc> d = msr.moneyDoc(entity, r.id());
                if (d.isPresent() && d.get().applicable() && d.get().sumTiyin() == abs && t.date().equals(d.get().date())) return d;
            }
        } catch (RuntimeException e) {
            return Optional.empty();   // o'qilmadi — dublikat deb aytilmaydi
        }
        return Optional.empty();
    }

    /** Diagnoz uchun umumiy holat: bog'lanishlar, hisoblar, tashqi so'rovlar soni (≤ MAX_LOOKUPS). */
    private final class Ctx {
        final Map<String, AdeskLink> money = new HashMap<>(), commit = new HashMap<>();
        final Map<String, String> accName = new HashMap<>();
        final Set<Long> adAcc = new HashSet<>();
        /** B4: bot yozgan «Корректировка остатков» operatsiyalari — «Adesk'da qo'lda» farq emas. */
        final Set<Long> adjust = new HashSet<>();
        int lookups = 0;

        AdeskLink link(Doc d) { return (d.money() ? money : commit).get(d.id()); }

        AdeskLink byAdeskId(Ad a) {
            for (AdeskLink l : (a.commit() ? commit : money).values())
                if (l.getAdeskId() != null && l.getAdeskId() == a.id() && !SKIP.equals(l.getStatus())) return l;
            return null;
        }

        boolean canLookup() { return lookups++ < MAX_LOOKUPS; }

        List<MsAuditEvent> history(String entity, String id) {
            if (!canLookup()) return List.of();
            try { return audit.history(entity, id); }
            catch (Exception e) { return List.of(); }
        }

        String counterparty(Doc d) {
            if (d.agentId() == null || d.agentId().isBlank() || d.agentType() == null || d.agentType().isBlank() || !canLookup()) return "";
            try {
                JsonNode j = ms.fetchJson("entity/" + d.agentType() + "/" + d.agentId());
                return j == null ? "" : j.path("name").asText("");
            } catch (Exception e) { return ""; }
        }
    }

    /* ==================== diagnoz (spec §6) ==================== */

    private Diff msOnly(Ctx x, Doc d) {
        AdeskLink l = x.link(d);
        Long n = d.money() ? mark(d.desc()) : null;
        String acc = d.accountKey() == null ? "" : x.accName.getOrDefault(d.accountKey(), "");
        String cause, action, ev = linkEvidence(l);
        ObjectNode target = docsTarget(d);
        if (fresh(d.updated())) {
            cause = "MoySklad'da yaqinda (" + d.updated().format(DT) + ") o'zgargan — sinxron navbatda (10 daqiqagacha)";
            action = "wait";
        } else if (l != null && ERROR.equals(l.getStatus())) {
            cause = "Adesk rad etgan: " + nz(l.getError());
            boolean acct = nz(l.getError()).contains("bog'lanmagan") && d.accountKey() != null;
            action = acct ? "link_account" : "resync";
            if (acct) target = JN.objectNode().put("msAccountKey", d.accountKey());
        } else if (!d.money() && "organization".equals(d.agentType()) && "demand".equals(d.entity())) {
            cause = "Kontragent o'rnida firmaning o'zi — Adesk majburiyati kontragentsiz bo'lmaydi. MoySklad'da xaridorni tanlang";
            action = "manual";
        } else if (n != null) {
            cause = "Adesk'da kiritilgan (Adesk #" + n + "), Adesk'da o'chirilgan va MoySklad'da tiklangan — Adesk'da qayta yaratiladi";
            action = "resync";
        } else if (linked(l)) {
            cause = "Adesk'dagi yozuv #" + l.getAdeskId() + " topilmadi (Adesk'da o'chirilgan) — qayta yuboriladi";
            action = "resync";
        } else if (d.money() && d.accountKey() != null && !x.accName.containsKey(d.accountKey())) {
            cause = "MoySklad hisobi Adesk hisobiga bog'lanmagan — hujjat Adesk'ka yuborilmaydi";
            action = "link_account";
            target = JN.objectNode().put("msAccountKey", d.accountKey());
        } else {
            cause = "Adesk'ka hali yuborilmagan, sababi aniqlanmadi";
            action = "resync";
        }
        return new Diff(DiffKind.MS_ONLY, d.entity(), d.id(), d.number(), d.date(), d.tiyin(), List.of(), null, null, acc,
                x.counterparty(d), cause, ev, action, target);
    }

    private Diff adeskOnly(Ctx x, List<Ad> group) {
        Ad a = group.get(0);
        List<Long> ids = group.stream().map(Ad::id).toList();
        ObjectNode remove = JN.objectNode();
        ids.forEach(i -> remove.withArray(a.commit() ? "commitments" : "transactions").add(i));
        AdeskLink l = x.byAdeskId(a);
        String[] ref = ref(a);
        String cause, ev = "", action = "remove_adesk_record";
        ObjectNode target = remove;
        if (l != null && l.getMsType() != null && !x.canLookup()) {
            cause = "MoySklad hujjati tekshirilmadi (bir so'rovda ko'pi bilan " + MAX_LOOKUPS + " ta tekshiruv) — davrni qisqartirib qayta so'rang";
            action = "manual";
            target = JN.objectNode();
        } else if (l != null && l.getMsType() != null) {
            String what = RU.getOrDefault(l.getMsType(), l.getMsType()) + " " + nz(l.getName());
            Optional<?> doc = Optional.empty();
            boolean applicable = false, unread = false;
            LocalDate date = null;
            try {
                if (a.commit()) {
                    Optional<MsGoodsDoc> g = msr.goodsDoc(l.getMsType(), l.getMsKey());
                    doc = g;
                    applicable = g.map(MsGoodsDoc::applicable).orElse(false);
                    date = g.map(MsGoodsDoc::date).orElse(null);
                } else {
                    Optional<MsMoneyDoc> m = msr.moneyDoc(l.getMsType(), l.getMsKey());
                    doc = m;
                    applicable = m.map(MsMoneyDoc::applicable).orElse(false);
                    date = m.map(MsMoneyDoc::date).orElse(null);
                }
            } catch (Exception e) {
                ev = String.valueOf(e.getMessage());
                unread = true;
            }
            if (unread) {
                cause = "MoySklad'dan " + what + " o'qilmadi — o'chirilgan deb hisoblanmaydi, keyinroq qayta tekshiring";
                action = "manual";
                target = JN.objectNode();
            } else if (doc.isEmpty()) cause = "MoySklad'da " + what + " yo'q (o'chirilgan) — Adesk'da qolgan";
            else if (!applicable) {
                MsAuditEvent t = x.history(l.getMsType(), l.getMsKey()).stream()
                        .filter(e -> e.event().equals("puttorecyclebin") || e.event().equals("delete")).findFirst().orElse(null);
                cause = "MoySklad'da " + what + (t != null ? " korzinaga o'tkazilgan" : " проведён emas") + " — Adesk'da qolgan";
                if (t != null) ev = who(t) + " · korzinaga o'tkazgan";
            } else {
                cause = "MoySklad'da " + what + " sanasi " + (date == null ? "?" : date.format(D)) + " — solishtirish davridan tashqarida";
                action = "resync";
                target = JN.objectNode();
                target.withArray("docs").addObject().put("entity", l.getMsType()).put("id", l.getMsKey());
            }
        } else if (ref != null) {
            cause = "MoySklad'da topilmadi: " + RU.get(ref[0]) + " №" + ref[1] + " (o'chirilgan yoki raqami o'zgargan)";
        } else if (DUP_MARK.matcher(a.desc()).find()) {
            cause = "Bot nusxasi: MoySklad'dan qaytgan dublikat";
        } else if (a.commit()) {
            cause = "Adesk'da qo'lda kiritilgan начисление — MoySklad hujjati yo'q";
            action = "manual";
        } else {
            Ad off = group.stream().filter(g -> g.accountId() != null && !x.adAcc.contains(g.accountId())).findFirst().orElse(null);
            String kind = a.transfer() ? "perevod" : "operatsiya";
            if (off != null) {
                cause = "«" + off.accountName() + "» hisobi MoySklad hisobiga bog'lanmagan — Adesk'da kiritilgan " + kind + " MoySklad'ga yozilmaydi";
                action = "link_account";
                target = JN.objectNode().put("adeskAccountId", off.accountId()).put("adeskAccountName", off.accountName());
            } else if (!cfg.reverse()) {
                cause = "Adesk'da qo'lda kiritilgan " + kind + "; ↩️ Adesk → MoySklad o'chiq — MoySklad'ga yozilmaydi";
                action = "manual";
            } else {
                cause = "Adesk'da qo'lda kiritilgan " + kind + " — ↩️ Adesk → MoySklad uni MoySklad'ga yozadi (2 daqiqagacha)";
                action = "wait";
            }
        }
        long sum = group.stream().filter(g -> !g.income() || group.size() == 1).mapToLong(Ad::tiyin).findFirst().orElse(a.tiyin());
        return new Diff(DiffKind.ADESK_ONLY, null, null, null, null, null, ids, a.date(), sum, a.accountName(), "", cause, ev, action, target);
    }

    private Diff amountOrDate(Ctx x, Doc d, Ad a, AdeskLink l) {
        String what = (a.tiyin() != d.tiyin() ? "summa" : "") + (a.tiyin() != d.tiyin() && !Objects.equals(a.date(), d.date()) ? " va " : "")
                + (!Objects.equals(a.date(), d.date()) ? "sana" : "");
        boolean adOrigin = (l != null && FROM_AD.equals(l.getOrigin())) || (d.money() && mark(d.desc()) != null);
        String cause, ev = "", action;
        ObjectNode target;
        if (fresh(d.updated())) {
            cause = what + " farq: MoySklad'da yaqinda (" + d.updated().format(DT) + ") o'zgargan — sinxron navbatda";
            action = "wait";
            target = docsTarget(d);
        } else if (adOrigin) {
            MsAuditEvent e = x.history(d.entity(), d.id()).stream()
                    .filter(h -> h.event().equals("update") && !MsAuditReader.botSource(h)).findFirst().orElse(null);
            cause = what + " farq: Adesk'da kiritilgan hujjat MoySklad'da qo'lda o'zgartirilgan — bot MoySklad tahririni Adesk'ka o'tkazmaydi";
            if (e != null) ev = who(e) + " · " + e.diff();
            action = "align";
            target = JN.objectNode().put("entity", d.entity()).put("msId", d.id()).put("direction", "adesk_to_ms");
        } else {
            cause = what + " farq: MoySklad'da keyin o'zgargan, Adesk'ka yetmagan";
            action = "resync";
            target = docsTarget(d);
        }
        return new Diff(DiffKind.AMOUNT_OR_DATE, d.entity(), d.id(), d.number(), d.date(), d.tiyin(), List.of(a.id()), a.date(), a.tiyin(),
                d.accountKey() == null ? "" : x.accName.getOrDefault(d.accountKey(), ""), "", cause, ev, action, target);
    }

    private Diff duplicate(Ctx x, Doc d, List<Ad> got, Ad keep) {
        ObjectNode target = JN.objectNode();
        for (Ad a : got) if (a != keep) target.withArray(a.commit() ? "commitments" : "transactions").add(a.id());
        return new Diff(DiffKind.DUPLICATE, d.entity(), d.id(), d.number(), d.date(), d.tiyin(), got.stream().map(Ad::id).toList(), keep.date(),
                keep.tiyin(), "", "", "Bitta MoySklad hujjatiga Adesk'da " + got.size() + " ta yozuv — ortiqchasi o'chiriladi (#" + keep.id() + " qoladi)",
                "", "remove_adesk_record", target);
    }

    private Diff notCounted(Doc d, List<Ad> got) {
        ObjectNode target = JN.objectNode();
        for (Ad a : got) target.withArray(a.commit() ? "commitments" : "transactions").add(a.id());
        return new Diff(DiffKind.NOT_COUNTED_IN_MS, d.entity(), d.id(), d.number(), d.date(), d.tiyin(), got.stream().map(Ad::id).toList(),
                got.get(0).date(), got.get(0).tiyin(), "", "",
                "MoySklad'da " + (d.tiyin() <= 0 ? "0 so'm" : "проведён emas") + ", lekin Adesk'da hali bor", "", "remove_adesk_record", target);
    }

    /* ==================== yordamchilar ==================== */

    private boolean fresh(LocalDateTime updated) { return updated != null && updated.isAfter(now.get().minus(FRESH)); }

    private static ObjectNode docsTarget(Doc d) {
        ObjectNode t = JN.objectNode();
        t.withArray("docs").addObject().put("entity", d.entity()).put("id", d.id());
        return t;
    }

    private static String linkEvidence(AdeskLink l) {
        if (l == null) return "bog'lanish yo'q";
        return "bog'lanish: " + l.getStatus() + (l.getAdeskId() == null ? "" : " · Adesk #" + l.getAdeskId()) + " · " + l.getOrigin()
                + (l.getError() == null ? "" : " · " + l.getError());
    }

    private static String who(MsAuditEvent e) {
        return e.user() + " · " + (e.at() == null ? "?" : e.at().format(DT)) + (MsAuditReader.botSource(e) ? " (bot)" : "");
    }

    static Long mark(String desc) {
        Matcher m = AD_MARK.matcher(desc == null ? "" : desc);
        return m.find() ? Long.parseLong(m.group(1)) : null;
    }

    /** Adesk izohidagi MoySklad hujjati: [entity, raqam] yoki null. Pul — yo'nalishi mos (kirim ↔ kirim hujjati). */
    private static String[] ref(Ad a) {
        if (a.commit()) {
            Matcher m = GOODS_HEAD.matcher(a.desc().split(" · ")[0].trim());
            return m.matches() ? new String[]{entityOf(m.group(1)), m.group(2)} : null;
        }
        Matcher m = MONEY_REF.matcher(a.desc());
        while (m.find()) {
            String e = entityOf(m.group(1));
            boolean income = e.equals("cashin") || e.equals("paymentin");
            if (income == a.income()) return new String[]{e, m.group(2)};
        }
        return null;
    }

    private static String entityOf(String ru) {
        for (var e : RU.entrySet()) if (e.getValue().equals(ru)) return e.getKey();
        return ru;
    }

    private static Doc best(List<Doc> cands, Ad a) {
        Doc best = null;
        int bs = -1;
        for (Doc d : cands) {
            int s = (Objects.equals(d.date(), a.date()) ? 2 : 0) + (d.tiyin() == a.tiyin() ? 3 : 0);
            if (s > bs) { bs = s; best = d; }
        }
        return best;
    }

    private static boolean linked(AdeskLink l) { return AdeskSyncService.linked(l); }

    private static String nz(String s) { return s == null ? "" : s; }
}
