package uz.kassa.service.adesk;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import uz.kassa.domain.AdeskLink;
import uz.kassa.repo.AdeskLinkRepo;
import uz.kassa.service.adesk.AdeskHttp.AdeskException;
import uz.kassa.service.adesk.AdeskMsReader.MsGoodsDoc;
import uz.kassa.service.adesk.AdeskMsReader.MsPos;
import uz.kassa.service.moysklad.MsAuthException;

import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.format.DateTimeFormatter;
import java.util.*;

import static uz.kassa.domain.AdeskLink.*;

/**
 * 2026-12-26 «📦 Ombor hujjatlari»: MoySklad «Списание» va «Оприходование» Adesk'ka (user: MoySklad'da qanday bo'lsa Adesk'da ham shunday).
 * Списание — «Списать в себестоимость»: ombor va foyda kamayadi (MoySklad ham xarajat deb sanaydi).
 * Оприходование — Adesk'da ta'minotchisiz kirim yo'q: tovarli «in» hujjatning o'z tashkilotiga yoziladi, qarzini davr boshidan bir kun oldingi
 * tovarsiz «out» yopadi (user: ortiqchasi boshlang'ich qarzga) — ombor oshadi, qarz va foyda o'zgarmaydi (MoySklad ham foydaga qo'shmaydi).
 * 🟰 Tenglik yoqilgan bo'lsa yangisining «out»i o'z sanasida, foyda tomonini {@link AdeskLevelService} yozadi: boshlang'ich kapital siljimaydi.
 * ➖ Minuslar (adesk.stockMinus): MoySklad'da minusni yopgan donalar оприходование'dan chiqariladi; приёмка yopgan bo'lsa o'sha sanada tannarxga
 * chiqariladi (sotilganda Adesk tannarxni 0 olgan) — hisob {@link AdeskStockMinus}.
 * ↩️ Qaytgan tovar (adesk.stockReturns): tannarxi bilan tovarli «in» o'z tashkilotiga, qarzini shu kundagi tovarsiz, PROYEKTLI «out» yopadi —
 * ombor va foyda tannarxga oshadi (MoySklad'dagidek), Выручка ham shuncha ko'p ko'rinadi. Proyektsiz «out» balansni buzardi.
 * Bog'lanish: adesk_link kind=STOCK, kalit «loss:»/«enter:»/«back:»/«minus:»/«free:» (narxi 0 otgruzka)/«retin:»/«retout:» + MoySklad id. Standart o'chiq.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class AdeskStockDocService {

    static final String LOSS = "loss:", ENTER = "enter:", BACK = "back:", MINUS = "minus:", FREE = "free:", RETIN = "retin:", RETOUT = "retout:";
    /** Sinov uchun eng kichik summa: 100 000 so'm. */
    private static final long TRIAL_MIN = 100_000_00L;
    private static final DateTimeFormatter RU = DateTimeFormatter.ofPattern("dd.MM.yyyy");

    private final AdeskConfig cfg;
    private final AdeskClient ad;
    private final AdeskMsReader msr;
    private final AdeskLinkRepo repo;
    private final AdeskSyncService sync;

    /** Minus hisobi og'ir (hamma tovar hujjatlari): kunlik to'liq yurishda yoki оприходование o'zgarganda qayta hisoblanadi. */
    private record Fix(List<MsGoodsDoc> enters, boolean minus, AdeskStockMinus.Cover cover, List<MsGoodsDoc> supplies, List<MsGoodsDoc> free, List<MsGoodsDoc> returns, int noCost, Map<String, LocalDate> lastOut) {}
    private volatile Fix fix;

    /** Adesk'da «Списать в себестоимость» yozuvi (majburiyat emas). */
    static boolean expense(String key) { return key.startsWith(LOSS) || key.startsWith(MINUS) || key.startsWith(FREE); }

    /** Bitta Adesk yozuvi: kalit turi (LOSS/ENTER/BACK/MINUS/FREE/RETIN/RETOUT) + hujjat. */
    private record Want(String prefix, MsGoodsDoc doc, LocalDate date) { String key() { return prefix + doc.id(); } }

    /** Oy → {списание, оприходование} (tiyin). */
    public record Plan(SortedMap<YearMonth, long[]> months, int losses, int enters, int written) {}

    public record Outcome(int created, int updated, int removed, int failed, int left) {}

    /** Minuslar: оприходование'dan chiqariladigan va приёмка bo'yicha tannarxga yoziladigan qism (tiyin); items — eng kattalari. */
    public record MinusPlan(int enters, long enterTiyin, int supplies, long supplyTiyin, int products, List<String> skipped, List<MinusItem> items, List<FreeDoc> free) {}
    public record FreeDoc(String number, LocalDate date, String goods) {}
    /** Qaytgan va omborda qolgan tovar: oy → summa; noCost — tannarxi topilmagani uchun o'tmaydigan tovar qatorlari. */
    public record ReturnPlan(SortedMap<YearMonth, Long> months, int docs, long tiyin, int skipped, int noCost, List<MinusItem> items) {}
    public record MinusItem(String name, String qty, long tiyin) {}

    /** Yozilishi kerak bo'lganlar; gone — ataylab olib tashlanadigan kalitlar (chala ro'yxat himoyasi ularni ushlamaydi). */
    private record Wants(List<MsGoodsDoc> loss, List<MsGoodsDoc> enter, List<Want> all, Set<String> gone) {}

    public record Trial(boolean loss, String number, LocalDate date, long tiyin) {}

    /* ==================== faqat o'qiydi ==================== */

    public Plan plan() {
        SortedMap<YearMonth, long[]> m = new TreeMap<>();
        List<MsGoodsDoc> loss = docs("loss"), enter = docs("enter");
        for (MsGoodsDoc d : loss) m.computeIfAbsent(YearMonth.from(d.date()), k -> new long[2])[0] += d.sumTiyin();
        for (MsGoodsDoc d : enter) m.computeIfAbsent(YearMonth.from(d.date()), k -> new long[2])[1] += d.sumTiyin();
        return new Plan(m, loss.size(), enter.size(), counts()[0] + counts()[1]);
    }

    /** Adesk'da turgan yozuvlar: {списание, оприходование, xato}. */
    public int[] counts() {
        int[] c = new int[3];
        for (AdeskLink l : repo.findByKind(STOCK)) {
            if (ERROR.equals(l.getStatus())) c[2]++;
            else if (AdeskSyncService.linked(l) && (l.getMsKey().startsWith(LOSS) || l.getMsKey().startsWith(ENTER))) c[l.getMsKey().startsWith(LOSS) ? 0 : 1]++;
        }
        return c;
    }

    private List<MsGoodsDoc> docs(String entity) { return written(raw(entity)); }

    private List<MsGoodsDoc> raw(String entity) { return msr.goodsDocs(entity, cfg.start(), cfg.effectiveEnd(), null); }

    private static List<MsGoodsDoc> written(List<MsGoodsDoc> l) { return l.stream().filter(d -> d.applicable() && d.sumTiyin() > 0).toList(); }

    /** Hech narsa yozmaydi. */
    public MinusPlan minusPlan(AdeskRun r) {
        List<MsGoodsDoc> raw = raw("enter");
        Fix f = fix(raw, true);
        Map<String, AdeskLink> names = sync.links(r, PRODUCT);
        Map<String, double[]> by = new LinkedHashMap<>();
        long enter = 0, supply = 0;
        for (MsGoodsDoc d : written(raw)) {
            Map<String, Double> cut = f.cover().enter().get(d.id());
            if (cut == null) continue;
            MsGoodsDoc x = AdeskStockMinus.only(d, cut);
            enter += x.sumTiyin();
            add(by, x);
        }
        for (MsGoodsDoc d : f.supplies()) { supply += d.sumTiyin(); add(by, d); }
        return new MinusPlan(f.cover().enter().size(), enter, f.supplies().size(), supply, by.size(), f.cover().skipped().stream().map(id -> name(names, id)).toList(), items(by, names), f.free().stream().map(d -> new FreeDoc(d.number(), d.date(),
                d.positions().stream().map(p -> name(names, p.assortmentId()) + " " + AdeskSyncService.qty(p.quantity())).collect(java.util.stream.Collectors.joining(", ")))).toList());
    }

    /** Hech narsa yozmaydi. */
    public ReturnPlan returnPlan(AdeskRun r) {
        returnsAllowed();
        Fix f = fix(raw("enter"), true);
        SortedMap<YearMonth, Long> months = new TreeMap<>();
        Map<String, double[]> by = new LinkedHashMap<>();
        for (MsGoodsDoc d : f.returns()) { months.merge(YearMonth.from(d.date()), d.sumTiyin(), Long::sum); add(by, d); }
        return new ReturnPlan(months, f.returns().size(), months.values().stream().mapToLong(x -> x).sum(), f.cover().skipped().size(), f.noCost(), items(by, sync.links(r, PRODUCT)));
    }

    private boolean returnsOn() { return cfg.stockReturns() && AdeskConfig.RET_SUM.equals(cfg.returnsMode()); }

    /** Qaytarish Adesk'ka tovari bilan «in» bo'lib o'tayotgan bo'lsa (sozlama off), tovar omborga o'zi tushadi — ikkinchi marta kiritilmaydi. */
    private void returnsAllowed() {
        if (!AdeskConfig.RET_SUM.equals(cfg.returnsMode())) throw new IllegalStateException("«↩️ Возврат → Выручка» sozlamasi «faqat summa» emas, bu tuzatish kerak emas");
    }

    private static String name(Map<String, AdeskLink> names, String id) {
        AdeskLink l = names.get(id);
        return l == null || l.getName() == null ? "nomsiz tovar" : l.getName();
    }

    private static List<MinusItem> items(Map<String, double[]> by, Map<String, AdeskLink> names) {
        return by.entrySet().stream().sorted(Comparator.comparingDouble(e -> -e.getValue()[1])).limit(10)
                .map(e -> new MinusItem(name(names, e.getKey()), AdeskSyncService.qty(e.getValue()[0]), Math.round(e.getValue()[1]))).toList();
    }

    private static void add(Map<String, double[]> by, MsGoodsDoc d) {
        for (MsPos p : d.positions()) {
            double[] a = by.computeIfAbsent(p.assortmentId(), k -> new double[2]);
            a[0] += p.quantity();
            a[1] += p.quantity() * p.priceTiyin();
        }
    }

    private Fix fix(List<MsGoodsDoc> enters, boolean fresh) {
        Fix f = fix;
        if (!fresh && f != null && f.minus() == cfg.stockMinus() && f.enters().equals(enters)) return f;
        LocalDate end = cfg.effectiveEnd(), check = end.isBefore(cfg.today()) ? end.plusDays(1) : end;
        Map<String, Double> opening = msr.stockQty(cfg.start()), actual = msr.stockQty(check);
        List<MsGoodsDoc> all = new ArrayList<>(enters), supplies = List.of(), back = new ArrayList<>();
        all.addAll(raw("loss"));
        for (String e : AdeskMsReader.goodsEntities(cfg.retail()).keySet()) {
            List<MsGoodsDoc> l = raw(e);
            if ("supply".equals(e)) supplies = l;
            if (e.endsWith("salesreturn")) back.addAll(l);
            all.addAll(l);
        }
        AdeskStockMinus.Cover c = AdeskStockMinus.compute(opening, all, check, actual, cfg.stockMinus());
        List<MsGoodsDoc> cut = written(supplies).stream().filter(d -> c.supply().containsKey(d.id())).map(d -> AdeskStockMinus.only(d, c.supply().get(d.id()))).toList();
        List<MsGoodsDoc> free = all.stream().filter(d -> d.applicable() && AdeskStockMinus.free(d)).map(AdeskStockMinus::goods)
                .filter(d -> d.positions().stream().anyMatch(p -> p.quantity() > 0)).toList();
        Map<YearMonth, Map<String, Long>> costs = new HashMap<>();
        List<MsGoodsDoc> returns = new ArrayList<>();
        int noCost = 0;
        Map<String, LocalDate> lastOut = new HashMap<>();
        for (MsGoodsDoc d : all) if (d.applicable() && AdeskStockMinus.out(d))
            for (MsPos p : d.positions()) lastOut.merge(p.assortmentId(), d.date(), (x, y) -> x.isAfter(y) ? x : y);
        for (MsGoodsDoc d : back) {
            Map<String, Double> left = c.returned().get(d.id());
            if (left == null) continue;
            Map<String, Long> cost = costs.computeIfAbsent(YearMonth.from(d.date()), m -> msr.returnCosts(m.atDay(1), m.atEndOfMonth().isAfter(end) ? end : m.atEndOfMonth()));
            noCost += (int) left.keySet().stream().filter(p -> !cost.containsKey(p)).count();
            MsGoodsDoc x = AdeskStockMinus.atCost(d, left, cost);
            if (x != null) returns.add(x);
        }
        return fix = new Fix(List.copyOf(enters), cfg.stockMinus(), c, cut, free, returns, noCost, lastOut);
    }

    private Wants all(AdeskRun r, boolean fresh) {
        List<MsGoodsDoc> loss = docs("loss"), raw = raw("enter"), enter = written(raw), supplies = List.of(), free = List.of();
        Set<String> gone = new HashSet<>();
        if (cfg.stockMinus()) {
            Fix f = fix(raw, fresh);
            List<MsGoodsDoc> kept = new ArrayList<>();
            for (MsGoodsDoc d : enter) {
                Map<String, Double> cut = f.cover().enter().get(d.id());
                MsGoodsDoc x = cut == null ? d : AdeskStockMinus.without(d, cut);
                if (x != null) kept.add(x); else { gone.add(ENTER + d.id()); gone.add(BACK + d.id()); }
            }
            enter = kept;
            supplies = f.supplies();
            free = f.free();
        } else for (String k : sync.links(r, STOCK).keySet()) if (k.startsWith(MINUS) || k.startsWith(FREE)) gone.add(k);
        List<Want> all = wants(r, loss, enter);
        if (cfg.stockReturns() && !returnsOn()) r.note("Qaytgan tovar yozilmadi: «↩️ Возврат → Выручка» sozlamasi «faqat summa» emas");
        if (returnsOn()) { for (MsGoodsDoc d : fix(raw, fresh && !cfg.stockMinus()).returns()) all.addAll(returnWants(d)); }
        for (MsGoodsDoc d : supplies) all.add(new Want(MINUS, d, d.date()));
        for (MsGoodsDoc d : free) all.add(new Want(FREE, d, d.date()));
        return new Wants(loss, enter, all, gone);
    }

    private static List<Want> returnWants(MsGoodsDoc d) { return List.of(new Want(RETOUT, d, d.date()), new Want(RETIN, d, d.date())); }

    private static boolean isReturn(String key) { return key.startsWith(RETIN) || key.startsWith(RETOUT); }

    private List<Want> wants(AdeskRun r, List<MsGoodsDoc> loss, List<MsGoodsDoc> enter) {
        List<Want> out = new ArrayList<>();
        Map<String, AdeskLink> L = sync.links(r, STOCK);
        // avval kirim: keyingi списание'ga tovar yetsin (yetmasa Adesk tannarxni 0 deb oladi)
        for (MsGoodsDoc d : enter) { out.add(new Want(BACK, d, AdeskLevelService.ownDate(cfg, L.get(BACK + d.id())) ? d.date() : cfg.start().minusDays(1))); out.add(new Want(ENTER, d, d.date())); }
        for (MsGoodsDoc d : loss) out.add(new Want(LOSS, d, d.date()));
        return out;
    }

    /* ==================== yozish ==================== */

    /** 🧪 Har turdan bitta — yopilgan oydagi eng kichik hujjat. Avvalgi sinov yozuvlari eskirgan bo'lsa, oldin o'shalar joyida to'g'rilanadi. */
    public List<Trial> trial(AdeskRun r) {
        writable();
        prepare(r);
        LocalDate month = cfg.today().withDayOfMonth(1);
        YearMonth first = YearMonth.from(cfg.start());   // birinchi oy farqi boshlang'ich kapitalga singadi — sinovga yaramaydi
        Map<String, AdeskLink> L = sync.links(r, STOCK);
        Wants w0 = all(r, true);
        List<MsGoodsDoc> losses = w0.loss(), enters = w0.enter();
        List<Want> old = w0.all().stream().filter(w -> AdeskSyncService.linked(L.get(w.key()))).toList();
        if (write(r, old, true)[2] > 0) throw new IllegalStateException("avvalgi sinov yozuvi to'g'rilanmadi — sababi 📒 Adesk → ⚠️ Xatolar'da");
        List<Trial> out = new ArrayList<>();
        for (String prefix : List.of(LOSS, ENTER)) {
            MsGoodsDoc d = (prefix.equals(LOSS) ? losses : enters).stream()
                    .filter(x -> !AdeskSyncService.linked(L.get(prefix + x.id())) && x.sumTiyin() >= TRIAL_MIN && x.date().isBefore(month) && YearMonth.from(x.date()).isAfter(first))
                    .min(Comparator.comparingLong(MsGoodsDoc::sumTiyin).thenComparing(MsGoodsDoc::id)).orElse(null);
            if (d == null) continue;
            int[] c = write(r, prefix.equals(LOSS) ? wants(r, List.of(d), List.of()) : wants(r, List.of(), List.of(d)), true);
            if (c[2] > 0) throw new IllegalStateException("sinov hujjati o'tmadi (№" + d.number() + ") — sababi 📒 Adesk → ⚠️ Xatolar'da");
            out.add(new Trial(prefix.equals(LOSS), d.number(), d.date(), d.sumTiyin()));
        }
        return out;
    }

    /** 🧪 Bitta qaytarish: birinchi oydan keyingi yopilgan oydagi eng kichigi, tovari keyin sotilmagan (sotilgan bo'lsa Adesk o'sha sotuvni
     * qayta tannarxlab, ta'sir keyingi oyda yo'qoladi — sinovda ko'rinmaydi). Oldin yozilgan sinov bo'lsa null. */
    public Trial trialReturn(AdeskRun r) {
        writable();
        returnsAllowed();
        prepare(r);
        Map<String, AdeskLink> L = sync.links(r, STOCK);
        if (returnsCount() > 0) return null;
        LocalDate month = cfg.today().withDayOfMonth(1);
        YearMonth first = YearMonth.from(cfg.start());
        Fix f = fix(raw("enter"), true);
        MsGoodsDoc d = f.returns().stream()
                .filter(x -> x.positions().stream().noneMatch(p -> f.lastOut().getOrDefault(p.assortmentId(), LocalDate.MIN).isAfter(x.date())))
                .filter(x -> x.sumTiyin() >= TRIAL_MIN && x.date().isBefore(month) && YearMonth.from(x.date()).isAfter(first))
                .min(Comparator.comparingLong(MsGoodsDoc::sumTiyin).thenComparing(MsGoodsDoc::id)).orElseThrow(() -> new IllegalStateException("sinovga mos qaytarish topilmadi"));
        if (write(r, returnWants(d), true)[2] > 0) throw new IllegalStateException("sinov qaytarishi o'tmadi (№" + d.number() + ") — sababi 📒 Adesk → ⚠️ Xatolar'da");
        return new Trial(false, d.number(), d.date(), d.sumTiyin());
    }

    /** Adesk'da turgan qaytgan tovar yozuvlari (hujjat soni). */
    public int returnsCount() { return (int) repo.findByKind(STOCK).stream().filter(l -> l.getMsKey().startsWith(RETIN) && AdeskSyncService.linked(l)).count(); }

    /** ↩️ O'chirish: faqat qaytgan tovar yozuvlari olinadi. {o'chirildi, xato}. */
    public int[] removeReturns(AdeskRun r) {
        writable();
        cfg.setStockReturns(false);
        int[] c = new int[2];
        for (AdeskLink l : new ArrayList<>(sync.links(r, STOCK).values())) {
            if (r.stopped()) break;
            if (isReturn(l.getMsKey()) && AdeskSyncService.linked(l)) c[remove(r, l) ? 0 : 1]++;
        }
        return c;
    }

    public Outcome apply(AdeskRun r) {
        writable();
        prepare(r);
        Wants w = all(r, true);
        int[] c = write(r, w.all(), true);
        int removed = r.stopped() ? 0 : dropMissing(r, w);
        return new Outcome(c[0], c[1], removed, c[2], w.all().size() - c[3]);
    }

    /** Har sinxronda (yoqilgan bo'lsa): yangi, o'zgargan va o'chirilganlari. */
    public void afterSync(AdeskRun r) {
        if (!cfg.stockDocs() || r.stopped() || r.only != null) return;
        r.stage = "ombor hujjatlari";
        try {
            Wants w = all(r, r.full);
            if (r.projectId == null) r.projectId = sync.resolveProject(r);
            write(r, w.all(), false);
            if (!r.stopped()) dropMissing(r, w);
        } catch (MsAuthException e) {
            if (!e.forbidden()) throw e;
            r.note("MoySklad ruxsat bermadi (403): списание/оприходование o'tmadi");
        } catch (AdeskException e) {
            if (e.fatal) throw e;
            r.note("Ombor hujjatlari o'tmadi: " + e.getMessage());
        } catch (RuntimeException e) {   // asosiy sinxron tugagan — uni «yiqildi» qilmaydi
            r.note("Ombor hujjatlari o'tmadi: " + e.getMessage());
        }
        if (!r.stopped()) r.stage = "tugadi";
        r.progress = "";
    }

    /** 🗑 Bot yozganlarining hammasi Adesk'dan olinadi, avtomatik o'tkazish o'chadi. {o'chirildi, xato}. */
    public int[] removeAll(AdeskRun r) {
        writable();
        cfg.setStockDocs(false);
        int[] c = new int[2];
        for (AdeskLink l : new ArrayList<>(sync.links(r, STOCK).values())) {
            if (r.stopped()) break;
            if (!AdeskSyncService.linked(l)) continue;
            c[remove(r, l) ? 0 : 1]++;
            r.progress = String.valueOf(c[0] + c[1]);
        }
        return c;
    }

    /* ==================== yordamchilar ==================== */

    private void writable() { writable(cfg, sync); }

    static void writable(AdeskConfig cfg, AdeskSyncService sync) {
        if (cfg.verifyOnly()) throw new IllegalArgumentException(uz.kassa.config.AppProps.VERIFY_ONLY_TEXT);
        String stale = sync.staleInstance();
        if (stale != null) throw new IllegalArgumentException(stale);
    }

    private void prepare(AdeskRun r) {
        r.orgs = msr.orgs();
        for (AdeskLink o : sync.links(r, ORG).values()) if (AdeskSyncService.linked(o)) r.orgLe.put(o.getMsKey(), o.getAdeskId());
        r.projectId = sync.resolveProject(r);
    }

    /** {yangi, almashtirilgan, xato, Adesk'da to'g'ri turgani}. manual — tugma bosilgan: javobsiz qolganlari ham qayta yuboriladi. */
    private int[] write(AdeskRun r, List<Want> want, boolean manual) {
        int[] c = new int[4];
        Map<String, AdeskLink> L = sync.links(r, STOCK);
        int i = 0;
        for (Want w : want) {
            if (r.stopped()) return c;
            r.progress = (++i) + "/" + want.size();
            AdeskLink l = L.get(w.key());
            boolean had = AdeskSyncService.linked(l), loss = expense(w.key());
            if (!manual && l != null && ERROR.equals(l.getStatus()) && l.getError() != null && l.getError().startsWith(AdeskServiceCostService.UNSURE)) { c[2]++; continue; }
            Long old = had ? l.getAdeskId() : null;
            long was = had && l.getSumTiyin() != null ? l.getSumTiyin() : 0;
            boolean sent = false;
            try {
                Map<String, String> p = loss ? lossParams(r, w.doc()) : debtParams(r, w);
                String hash = AdeskSyncService.sha(p.toString());
                if (had && hash.equals(l.getHash()) && !ERROR.equals(l.getStatus())) { c[3]++; continue; }
                sent = true;
                long id;
                if (loss && had) { ad.updateExpense(old, p); id = old; }
                else id = loss ? ad.createExpense(p) : ad.createCommitment(p);   // majburiyat: avval yangisi, keyin eskisi o'chiriladi
                if (id <= 0) throw new AdeskException(0, 0, "javobda id yo'q", false);
                save(L, w, id, hash, OK, null);
                if (w.prefix().equals(BACK) && w.date().isBefore(cfg.start())) r.capital("Оприходование №" + w.doc().number(), w.doc().sumTiyin() - was);
                if (!loss && old != null && old != id && !dropCommit(old))
                    r.note("Adesk'da eski yozuv #" + old + " o'chirilmadi (Оприходование №" + w.doc().number() + ") — qo'lda o'chiring");
                c[had ? 1 : 0]++;
                c[3]++;
                r.inc(had ? "st.updated" : "st.created");
            } catch (AdeskException e) {
                if (e.fatal) throw e;
                boolean unsure = sent && !(loss && had) && (e.http == 0 || e.http >= 500);
                boolean gone = loss && had && AdeskSyncService.notFound(e.getMessage());   // Adesk'da qo'lda o'chirilgan — keyingi safar yangisi yoziladi
                save(L, w, gone ? null : old, gone || !had ? null : l.getHash(), ERROR, (unsure ? AdeskServiceCostService.UNSURE : "") + e.getMessage());
                c[2]++;
                r.inc("st.error");
            } catch (MsAuthException e) {
                throw e;
            } catch (RuntimeException e) {
                save(L, w, old, had ? l.getHash() : null, ERROR, String.valueOf(e.getMessage()));
                c[2]++;
                r.inc("st.error");
            }
        }
        return c;
    }

    private Map<String, String> lossParams(AdeskRun r, MsGoodsDoc d) {
        if (r.projectId == null) throw new IllegalStateException("Adesk proyekti topilmadi");
        ArrayNode arr = JsonNodeFactory.instance.arrayNode();
        // narx 0: tovarda Adesk «price»ni sotuv narxi deb Выручка'ga yozadi (jonli sinov 26.12), tannarxni esa kelgan partiyadan o'zi oladi
        lines(r, d).forEach((id, a) -> arr.addObject().put("product_id", id).put("price", "0").put("quantity", AdeskSyncService.qty(a[0])));
        if (arr.isEmpty()) throw new IllegalStateException("hujjatda tovar qatori yo'q");
        Map<String, String> p = new LinkedHashMap<>();
        p.put("date", d.date().toString());
        p.put("legal_entity", legal(r, d));
        p.put("project", String.valueOf(r.projectId));
        p.put("products", arr.toString());
        return p;
    }

    private Map<String, String> debtParams(AdeskRun r, Want w) {
        MsGoodsDoc d = w.doc();
        Long ctr = sync.contractorFor(r, "organization", d.orgId(), d.orgId(), true);
        if (ctr == null) throw new IllegalStateException("hujjatda tashkilot yo'q");
        boolean goods = w.prefix().equals(ENTER) || w.prefix().equals(RETIN);
        Map<String, String> p = new LinkedHashMap<>();
        p.put("amount", AdeskSyncService.som(d.sumTiyin()).toPlainString());
        p.put("type", goods ? "in" : "out");
        p.put("date", w.date().toString());
        p.put("contractor", String.valueOf(ctr));
        p.put("legal_entity", legal(r, d));
        p.put("currency", cfg.currency());
        // proyektsiz: proyektli «out» Выручка'ga kirardi. Qaytarishda esa ataylab proyektli: tannarx foydaga qaytadi, balans teng qoladi
        if (w.prefix().equals(RETOUT)) {
            if (r.projectId == null) throw new IllegalStateException("Adesk proyekti topilmadi");
            p.put("project", String.valueOf(r.projectId));
        }
        p.put("description", AdeskClient.cut(isReturn(w.key()) ? "MS Qaytgan tovar" + (goods ? " omborga №" : " tannarxi №") + d.number() : goods ? "MS Оприходование №" + d.number() + (d.description().isBlank() ? "" : " · " + d.description().replaceAll("\\s+", " "))
                : "MS Оприходование qarzini yopish №" + d.number() + " · " + d.date().format(RU), 510));
        if (goods) {
            int i = 0;
            for (var e : lines(r, d).entrySet()) {
                p.put("product-" + i + "-price", AdeskSyncService.priceText(e.getValue()[1], e.getValue()[0]));
                p.put("product-" + i + "-product_id", String.valueOf(e.getKey()));
                p.put("product-" + i + "-quantity", AdeskSyncService.qty(e.getValue()[0]));
                i++;
            }
            if (i == 0) throw new IllegalStateException("hujjatda tovar qatori yo'q");
        }
        return p;
    }

    /** Adesk tovari → {son, summa}; bir tovar — bitta qator (Adesk takrorini rad etadi). */
    private Map<Long, double[]> lines(AdeskRun r, MsGoodsDoc d) {
        Map<Long, double[]> m = new LinkedHashMap<>();
        for (MsPos p : d.positions()) {
            if (p.quantity() <= 0) continue;
            if (!"product".equals(p.assortmentType())) throw new IllegalStateException("pozitsiya turi qo'llanmaydi: " + p.assortmentType());
            double[] a = m.computeIfAbsent(sync.productId(r, p.assortmentType(), p.assortmentId()), k -> new double[2]);
            a[0] += p.quantity();
            a[1] += p.quantity() * p.priceTiyin();
        }
        return m;
    }

    private static String legal(AdeskRun r, MsGoodsDoc d) {
        Long le = r.orgLe.get(d.orgId());
        if (le == null) throw new IllegalStateException("yuridik shaxs Adesk'da yo'q");
        return String.valueOf(le);
    }

    /** MoySklad'da o'chgan yoki o'tkazilmagan. Ko'p bo'lsa (chala o'qilgan ro'yxat) — hech biri o'chirilmaydi. */
    private int dropMissing(AdeskRun r, Wants wants) {
        Set<String> keep = new HashSet<>();
        wants.all().forEach(w -> keep.add(w.key()));
        List<AdeskLink> all = sync.links(r, STOCK).values().stream().filter(AdeskSyncService::linked).toList();
        // ↩️ o'chiq turganda sinov yozuvi joyida qoladi — uni «O'chirish» tugmasi oladi
        List<AdeskLink> rm = all.stream().filter(l -> !keep.contains(l.getMsKey()) && (returnsOn() || !isReturn(l.getMsKey()))).toList();
        long lost = rm.stream().filter(l -> !wants.gone().contains(l.getMsKey())).count();
        if (lost > 5 && lost * 5L > all.size()) {
            r.note("Ombor hujjatlarini o'chirish to'xtatildi: " + lost + " / " + all.size() + " ta — ro'yxat chala o'qilgan bo'lishi mumkin");
            return 0;
        }
        int n = 0;
        for (AdeskLink l : rm) if (remove(r, l)) { n++; r.inc("st.removed"); }
        return n;
    }

    private boolean remove(AdeskRun r, AdeskLink l) {
        boolean ok;
        if (expense(l.getMsKey())) {
            try { ad.removeExpense(l.getAdeskId()); ok = true; }
            catch (AdeskException e) { if (e.fatal) throw e; ok = AdeskSyncService.notFound(e.getMessage()); }
        } else ok = dropCommit(l.getAdeskId());
        l.setStatus(ok ? DELETED : ERROR);
        l.setError(ok ? null : "Adesk'dan o'chirilmadi");
        if (ok && l.getMsKey().startsWith(BACK) && l.getSumTiyin() != null && (l.getDocDate() == null || l.getDocDate().isBefore(cfg.start()))) r.capital("Оприходование №" + l.getName() + " olib tashlandi", -l.getSumTiyin());
        l.setUpdatedAt(Instant.now());
        repo.save(l);
        return ok;
    }

    private boolean dropCommit(long id) {
        try { ad.removeCommitment(id); return true; }
        catch (AdeskException e) {
            if (e.fatal) throw e;
            if (AdeskSyncService.notFound(e.getMessage())) return true;
            log.warn("Adesk ombor yozuvi {} o'chirilmadi: {}", id, e.getMessage());
            return false;
        }
    }

    private void save(Map<String, AdeskLink> L, Want w, Long id, String hash, String status, String error) {
        AdeskLink l = L.get(w.key());
        if (l == null) l = AdeskLink.builder().kind(STOCK).msKey(w.key()).build();
        l.setAdeskId(id); l.setHash(hash); l.setStatus(status); l.setError(error);
        l.setName(AdeskClient.cut(w.doc().number(), 300)); l.setMsType(w.doc().entity());
        l.setDocDate(w.date()); if (w.prefix().equals(BACK)) l.setMsCat(w.date().isBefore(cfg.start()) ? null : AdeskLevelService.OWN); l.setSumTiyin(w.doc().sumTiyin()); l.setUpdatedAt(Instant.now());
        L.put(w.key(), repo.save(l));
    }
}
