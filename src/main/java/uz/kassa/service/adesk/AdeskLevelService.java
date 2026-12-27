package uz.kassa.service.adesk;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import uz.kassa.domain.AdeskLink;
import uz.kassa.repo.AdeskLinkRepo;
import uz.kassa.service.adesk.AdeskClient.AdProduct;
import uz.kassa.service.adesk.AdeskClient.AdTx;
import uz.kassa.service.adesk.AdeskHttp.AdeskException;
import uz.kassa.service.adesk.AdeskMsReader.MsGoodsDoc;
import uz.kassa.service.adesk.AdeskMsReader.MsPos;
import uz.kassa.service.moysklad.MsAuthException;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.format.DateTimeFormatter;
import java.util.*;

import static uz.kassa.domain.AdeskLink.*;

/**
 * 2026-12-27 «🟰 Tenglik»: Активы = Пассивы bo'lib qolishi uchun qarshi tomoni yo'q yozuvlarga o'z sanasida foyda tomoni yoziladi.
 * 1) Yangi оприходование va корректировка взаиморасчетов endi 31.08 ga emas, o'z sanasiga yoziladi ({@link #ownDate}) — boshlang'ich kapital
 *    siljimaydi, «Собрать заново» kerak bo'lmaydi. Ombor/qarz ko'paysa — manfiy xarajat, kamaysa — musbat.
 * 2) Yaxlitlash: hujjat summasi bilan Adesk'dagi qatorlar yig'indisi farqi — oyiga bitta yozuv (to'liq yurishda). Tovar narxiga qo'shilmaydi.
 * 3) Faqat ogohlantiradi: ta'minotchiga boshqa narxda qaytarish (Adesk partiya tannarxi botga noma'lum) va foydaga tushmaydigan statyadagi to'lov.
 * Yozuv — «Списать в себестоимость», xizmat qatori bilan: pulga, qarzga, omborga va Выручка'ga tegmaydi, MoySklad'ga qaytmaydi.
 * {@link AdeskConfig#levelFrom()} dan oldingi hujjatlar qo'lda yozilgan — hisobga olinmaydi, ikki marta yozilmasin. Standart o'chiq.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class AdeskLevelService {

    static final String ENTER = "enter:", ADJ = "adj:", ROUND = "round:", TRIAL = "trial";
    /** Faqat bir marta aytilgani eslab qolinadi (Adesk'da yozuvi yo'q). */
    static final String RETURN = "ret:", CATEGORY = "cat:";
    /** Qarz/ombor yozuvi (msCat) o'z sanasiga yozilgan — jufti shu yerda. Sanasidan taxmin qilinmaydi: eski yozuv ko'chib ketmasin. */
    static final String OWN = "own";
    /** Sinov: 1 so'mlik manfiy xarajat — Adesk manfiy summani qabul qilishini tekshiradi. */
    static final long TRIAL_TIYIN = -1_00L;
    private static final int SERVICE = 2, INVESTMENT = 2;
    private static final DateTimeFormatter RU = DateTimeFormatter.ofPattern("dd.MM.yyyy");

    private final AdeskConfig cfg;
    private final AdeskClient ad;
    private final AdeskMsReader msr;
    private final AdeskLinkRepo repo;
    private final AdeskSyncService sync;

    /** tiyin > 0 — xarajat (foyda kamayadi), < 0 — foyda oshadi. */
    private record Want(String key, LocalDate date, long tiyin, String name) {}

    /** diff — tannarxi va qaytarish narxi farqi (tiyin); null — tovar davr boshidan oldin olingan, farqi noma'lum. */
    public record ReturnGap(String id, String number, LocalDate date, Long diff) {}

    /** rounding — oy → yaxlitlash farqi (tiyin, musbat — xarajat yoziladi); kinds — Adesk statya faoliyat turini beradimi. */
    public record Plan(SortedMap<YearMonth, Long> rounding, List<ReturnGap> returns, boolean kinds) {}

    /** Yangi yozuv o'z sanasiga yoziladimi; avval 31.08 ga yozilgani joyida qoladi (ko'chirilsa sentabr buzilardi). */
    static boolean ownDate(AdeskConfig cfg, AdeskLink l) {
        return AdeskSyncService.linked(l) ? OWN.equals(l.getMsCat()) : cfg.level();
    }

    /* ==================== faqat o'qiydi ==================== */

    /** Davr boshidan: yoqishdan oldin qo'lda yozilgan summalar bilan solishtirish uchun. Hech narsa yozmaydi. */
    public Plan plan() {
        Map<String, AdeskLink> commits = new HashMap<>();
        for (AdeskLink l : repo.findByKind(COMMIT)) commits.put(l.getMsKey(), l);
        List<MsGoodsDoc> supplies = docs("supply", cfg.start());
        return new Plan(rounding(cfg.start(), supplies, commits), returns(cfg.start(), supplies, commits), !ad.categoryKinds().isEmpty());
    }

    /** {Adesk'da turgan yozuvlar (sinovsiz), xato}. */
    public int[] counts() {
        int[] c = new int[2];
        for (AdeskLink l : repo.findByKind(LEVEL)) {
            if (ERROR.equals(l.getStatus())) c[1]++;
            else if (AdeskSyncService.linked(l) && !TRIAL.equals(l.getMsKey())) c[0]++;
        }
        return c;
    }

    /** 0 — sinov bo'lmagan yoki Adesk rad etgan, 1 — sinov yozuvi Adesk'da turibdi, 2 — sinov o'tgan va olib tashlangan. */
    public int trialState() {
        AdeskLink l = repo.findByKindAndMsKey(LEVEL, TRIAL).orElse(null);
        return l == null ? 0 : AdeskSyncService.linked(l) ? 1 : DELETED.equals(l.getStatus()) ? 2 : 0;
    }

    private List<MsGoodsDoc> docs(String entity, LocalDate from) { return msr.goodsDocs(entity, from, cfg.effectiveEnd(), null); }

    private static boolean sent(MsGoodsDoc d, Map<String, AdeskLink> commits) {
        AdeskLink l = commits.get(d.id());
        return d.applicable() && d.sumTiyin() > 0 && AdeskSyncService.linked(l) && !ERROR.equals(l.getStatus());
    }

    /**
     * Приёмка: qarz — hujjat summasi, ombor — qatorlar yig'indisi. Отгрузка: qarz — hujjat summasi, Выручка — qatorlar yig'indisi.
     * Ta'minotchiga qaytarish — отгрузка kabi: bizga qarz hujjat summasi, ombordan qatorlar chiqadi.
     * Xaridor qaytarishi «faqat summa» rejimida qatorsiz — farqi yo'q.
     */
    private SortedMap<YearMonth, Long> rounding(LocalDate from, List<MsGoodsDoc> supplies, Map<String, AdeskLink> commits) {
        SortedMap<YearMonth, Long> m = new TreeMap<>();
        for (MsGoodsDoc d : supplies)
            if (!d.date().isBefore(from) && sent(d, commits)) m.merge(YearMonth.from(d.date()), d.sumTiyin() - rows(d), Long::sum);
        for (String e : AdeskMsReader.goodsEntities(cfg.retail()).keySet())
            if (e.endsWith("demand") || e.equals("purchasereturn"))
                for (MsGoodsDoc d : docs(e, from))
                    if (sent(d, commits)) m.merge(YearMonth.from(d.date()), rows(d) - d.sumTiyin(), Long::sum);
        return m;
    }

    /** Adesk'ka yuborilgan qatorlar yig'indisi: narx matni va birlashtirish majburiyatdagidek. */
    static long rows(MsGoodsDoc d) {
        long sum = 0;
        Map<String, double[]> merged = new LinkedHashMap<>();
        for (MsPos p : d.positions()) {
            double[] a = merged.computeIfAbsent(p.assortmentType() + ":" + p.assortmentId(), k -> new double[2]);
            a[0] += p.quantity();
            a[1] += p.quantity() * p.priceTiyin();
        }
        for (double[] a : merged.values())
            if (a[0] > 0) sum += new BigDecimal(AdeskSyncService.priceText(a[1], a[0])).multiply(BigDecimal.valueOf(a[0])).movePointRight(2).setScale(0, RoundingMode.HALF_UP).longValue();
        return sum;
    }

    /** Ta'minotchiga olingan narxidan boshqa narxda qaytarilganlar: tannarx — shu ta'minotchidan oxirgi kelgan narx. */
    private List<ReturnGap> returns(LocalDate from, List<MsGoodsDoc> supplies, Map<String, AdeskLink> commits) {
        List<ReturnGap> out = new ArrayList<>();
        for (MsGoodsDoc d : docs("purchasereturn", from)) {
            if (!sent(d, commits)) continue;
            double cost = 0;
            boolean known = true;
            for (MsPos p : d.positions()) {
                Long price = lastPrice(supplies, d, p.assortmentId());
                if (price == null) known = false; else cost += price * p.quantity();
            }
            long diff = Math.round(cost) - d.sumTiyin();
            if (!known) out.add(new ReturnGap(d.id(), d.number(), d.date(), null));
            else if (Math.abs(diff) >= 1_00) out.add(new ReturnGap(d.id(), d.number(), d.date(), diff));
        }
        return out;
    }

    private static Long lastPrice(List<MsGoodsDoc> supplies, MsGoodsDoc ret, String product) {
        LocalDate best = null;
        Long price = null;
        for (MsGoodsDoc s : supplies) {
            if (!s.applicable() || !s.agentId().equals(ret.agentId()) || s.date().isAfter(ret.date()) || best != null && s.date().isBefore(best)) continue;
            for (MsPos p : s.positions()) if (p.assortmentId().equals(product)) { best = s.date(); price = p.priceTiyin(); }
        }
        return price;
    }

    /* ==================== yozish ==================== */

    /**
     * Har sinxronda, qarz va ombor hujjatlaridan keyin. Yaxlitlash va ogohlantirishlar — faqat to'liq yurishda.
     * O'chirilgandan keyin ham avval yozilgan juftlar yuritiladi: hujjat o'zgarsa yoki o'chirilsa bir tomoni qolib ketmasin.
     */
    public void afterSync(AdeskRun r) {
        if (r.stopped() || r.only != null) return;
        if (!cfg.level() && sync.links(r, LEVEL).values().stream().noneMatch(l -> AdeskSyncService.linked(l) && (l.getMsKey().startsWith(ENTER) || l.getMsKey().startsWith(ADJ)))) return;
        r.stage = "tenglik";
        try {
            write(r, pairs(r), false);
            if (cfg.level() && r.full && !r.stopped() && !r.forbidden.contains("supply") && !r.forbidden.contains("demand")) {
                List<MsGoodsDoc> supplies = docs("supply", cfg.start());
                Map<String, AdeskLink> commits = sync.links(r, COMMIT);
                if (cfg.levelRound()) write(r, roundWants(rounding(cfg.levelFrom(), supplies, commits)), false);
                warnReturns(r, returns(cfg.levelFrom(), supplies, commits));
                warnCategories(r);
            }
        } catch (MsAuthException e) {
            if (!e.forbidden()) throw e;
            r.note("MoySklad ruxsat bermadi (403): tenglik yozuvlari o'tmadi");
        } catch (AdeskException e) {
            if (e.fatal) throw e;
            r.note("Tenglik yozuvlari o'tmadi: " + e.getMessage());
        } catch (RuntimeException e) {   // asosiy sinxron tugagan — uni «yiqildi» qilmaydi
            r.note("Tenglik yozuvlari o'tmadi: " + e.getMessage());
        }
        if (!r.stopped()) r.stage = "tugadi";
        r.progress = "";
    }

    /** Tugma bilan yozilgan/o'chirilgan qarz va ombor yozuvlaridan keyin — jufti keyingi sinxronni kutmasin. */
    public void follow(AdeskRun r) {
        if (r.links(STOCK) == null && r.links(DEBT) == null || cfg.verifyOnly() || sync.staleInstance() != null) return;
        write(r, pairs(r), false);
    }

    /**
     * 🧪 null — sinov yozuvi allaqachon turibdi; TRUE — Adesk javobida summa manfiy; FALSE — javobda summa ko'rinmadi, balansdan tekshiriladi.
     * Adesk rad etsa yoki minusni tashlab saqlasa — exception, yozuv qolmaydi.
     */
    public Boolean trial(AdeskRun r) {
        AdeskStockDocService.writable(cfg, sync);
        if (trialState() == 1) return null;
        prepare(r);
        Want w = new Want(TRIAL, cfg.today(), TRIAL_TIYIN, "Sinov");
        com.fasterxml.jackson.databind.JsonNode n;
        try { n = ad.createExpenseNode(params(r, w, product())); }
        catch (AdeskException e) { throw new IllegalStateException("Adesk manfiy summani qabul qilmadi: " + e.getMessage(), e); }
        long id = n.path("id").asLong();
        if (id <= 0) throw new IllegalStateException("Adesk javobida id yo'q, yozuv bor-yo'qligini Adesk'da tekshiring");
        Map<String, AdeskLink> L = sync.links(r, LEVEL);
        save(L, w, id, null, OK, null);
        log.info("Adesk 🟰 sinov javobi: {}", n);
        Boolean kept = minusKept(n);
        if (Boolean.FALSE.equals(kept)) {
            AdeskLink l = L.get(TRIAL);
            boolean gone = remove(l);
            if (gone) { l.setStatus(ERROR); l.setAdeskId(null); repo.save(l); }   // «sinov o'tdi» deb sanalmasin
            throw new IllegalStateException("Adesk minusni saqlamadi, summa musbat bo'lib qoldi" + (gone ? "; sinov yozuvi olib tashlandi" : "; sinov yozuvini o'chiring"));
        }
        return kept != null;
    }

    /** Javobdagi summa maydonlari: manfiysi bor — TRUE, faqat musbat — FALSE, summa yo'q — null. */
    static Boolean minusKept(com.fasterxml.jackson.databind.JsonNode n) {
        Boolean out = null;
        for (var it = n.fields(); it.hasNext(); ) {
            var f = it.next();
            Boolean x = null;
            if (f.getValue().isContainerNode()) x = minusKept(f.getValue());
            else if (f.getKey().toLowerCase().matches(".*(price|amount|sum|cost).*")) {
                try { int s = new BigDecimal(f.getValue().asText().trim()).signum(); if (s != 0) x = s < 0; }
                catch (NumberFormatException ignore) { /* son emas */ }
            }
            if (Boolean.TRUE.equals(x)) return true;
            if (x != null) out = x;
        }
        if (n.isArray()) for (var e : n) { Boolean x = minusKept(e); if (Boolean.TRUE.equals(x)) return true; if (x != null) out = x; }
        return out;
    }

    public boolean removeTrial(AdeskRun r) {
        AdeskStockDocService.writable(cfg, sync);
        AdeskLink l = sync.links(r, LEVEL).get(TRIAL);
        return !AdeskSyncService.linked(l) || remove(l);
    }

    /** O'z sanasiga yozilgan оприходование va корректировкаlarning foyda tomoni — bog'lanishlardan, MoySklad'ni qayta o'qimasdan. */
    private List<Want> pairs(AdeskRun r) {
        List<Want> out = new ArrayList<>();
        Map<String, AdeskLink> L = sync.links(r, LEVEL);
        // tugma bilan yozilganlar ham shu yerda juftlanadi (follow)
        collect(sync.links(r, STOCK), AdeskStockDocService.BACK, ENTER, -1, L, out);
        collect(sync.links(r, DEBT), AdeskDebtService.ADJ, ADJ, 1, L, out);
        return out;
    }

    /** sign: «out» aktivni oshiradi → foyda ham oshishi kerak (manfiy xarajat). Manba xatoda bo'lsa Adesk'dagi summa noma'lum — tegilmaydi. */
    private void collect(Map<String, AdeskLink> from, String prefix, String key, int sign, Map<String, AdeskLink> L, List<Want> out) {
        for (AdeskLink s : from.values()) {
            if (!s.getMsKey().startsWith(prefix)) continue;
            String k = key + s.getMsKey().substring(prefix.length());
            boolean own = AdeskSyncService.linked(s) && OWN.equals(s.getMsCat()) && s.getDocDate() != null;
            if (own && s.getSumTiyin() != null && !ERROR.equals(s.getStatus())) out.add(new Want(k, s.getDocDate(), sign * s.getSumTiyin(), s.getName()));
            else if (!own && AdeskSyncService.linked(L.get(k))) out.add(new Want(k, L.get(k).getDocDate(), 0, s.getName()));   // manbasi olib tashlangan
        }
    }

    /** Sana — oyning birinchi hisoblangan kuni: har kuni o'zgarib, yozuv bekorga yangilanmasin. */
    private List<Want> roundWants(SortedMap<YearMonth, Long> m) {
        List<Want> out = new ArrayList<>();
        m.forEach((ym, t) -> {
            LocalDate first = ym.atDay(1);
            out.add(new Want(ROUND + ym, first.isBefore(cfg.levelFrom()) ? cfg.levelFrom() : first, t, "Yaxlitlash " + ym));
        });
        return out;
    }

    private Map<String, String> params(AdeskRun r, Want w, long product) {
        if (r.orgLe.isEmpty() || r.orgs.isEmpty()) prepare(r);
        if (r.projectId == null) r.projectId = sync.resolveProject(r);
        if (r.projectId == null) throw new IllegalStateException("Adesk proyekti topilmadi");
        Map<String, String> p = new LinkedHashMap<>();
        p.put("date", w.date().toString());
        p.put("legal_entity", String.valueOf(AdeskDebtService.legalEntity(r, "")));
        p.put("project", String.valueOf(r.projectId));
        ArrayNode arr = JsonNodeFactory.instance.arrayNode();
        arr.addObject().put("product_id", product).put("price", AdeskSyncService.som(w.tiyin()).toPlainString()).put("quantity", "1");
        p.put("products", arr.toString());
        return p;
    }

    private void prepare(AdeskRun r) {
        r.orgs = msr.orgs();
        for (AdeskLink o : sync.links(r, ORG).values()) if (AdeskSyncService.linked(o)) r.orgLe.put(o.getMsKey(), o.getAdeskId());
        r.projectId = sync.resolveProject(r);
    }

    /** Nol summa — yozuv olib tashlanadi (yoki yozilmaydi). manual — tugma bosilgan: javobsiz qolgani ham qayta yuboriladi. */
    private void write(AdeskRun r, List<Want> want, boolean manual) {
        Map<String, AdeskLink> L = sync.links(r, LEVEL);
        Long product = null;
        for (Want w : want) {
            if (r.stopped()) return;
            AdeskLink l = L.get(w.key());
            boolean had = AdeskSyncService.linked(l);
            if (w.tiyin() == 0) { if (had && remove(l)) r.inc("lv.removed"); continue; }
            if (!manual && l != null && ERROR.equals(l.getStatus()) && l.getError() != null && l.getError().startsWith(AdeskServiceCostService.UNSURE)) continue;
            String hash = AdeskSyncService.sha(w.date().toString(), String.valueOf(w.tiyin()));
            if (had && hash.equals(l.getHash()) && !ERROR.equals(l.getStatus())) continue;
            Long old = had ? l.getAdeskId() : null;
            boolean sent = false, known = l != null && ERROR.equals(l.getStatus());
            try {
                if (product == null) product = product();
                Map<String, String> p = params(r, w, product);
                sent = true;
                long id;
                if (old != null) { ad.updateExpense(old, p); id = old; } else id = ad.createExpense(p);
                if (id <= 0) throw new AdeskException(0, 0, "javobda id yo'q", false);
                save(L, w, id, hash, OK, null);
                r.inc(old == null ? "lv.created" : "lv.updated");
            } catch (AdeskException e) {
                if (e.fatal) throw e;
                boolean unsure = sent && old == null && (e.http == 0 || e.http >= 500);
                boolean gone = old != null && AdeskSyncService.notFound(e.getMessage());   // Adesk'da qo'lda o'chirilgan — keyingi yurishda yangisi
                save(L, w, gone ? null : old, null, ERROR, (unsure ? AdeskServiceCostService.UNSURE : "") + e.getMessage());
                failed(r, w, known, e.getMessage());
            } catch (RuntimeException e) {
                save(L, w, old, null, ERROR, String.valueOf(e.getMessage()));
                failed(r, w, known, String.valueOf(e.getMessage()));
            }
        }
    }

    /** Hujjat Adesk'da, jufti yo'q — balans shu oydan teng emas: jim qolmaydi. Har yurishda takrorlanmaydi. */
    private static void failed(AdeskRun r, Want w, boolean known, String why) {
        r.inc("lv.error");
        if (!known) r.levelWarnings.add("№" + w.name() + " · " + w.date().format(RU) + " · " + uz.kassa.bot.TextUtil.fmtTiyin(Math.abs(w.tiyin())) + " so'm: tenglik yozuvi Adesk'ka o'tmadi — " + why);
    }

    private long product() {
        String name = AdeskSyncService.norm(cfg.levelProduct());
        for (AdProduct p : ad.products()) if (p.type() == SERVICE && AdeskSyncService.norm(p.name()).equals(name)) return p.id();
        throw new IllegalStateException("Adesk'da «" + cfg.levelProduct() + "» xizmati topilmadi");
    }

    private boolean remove(AdeskLink l) {
        boolean ok = true;
        String err = null;
        try { ad.removeExpense(l.getAdeskId()); }
        catch (AdeskException e) {
            if (e.fatal) throw e;
            if (!AdeskSyncService.notFound(e.getMessage())) { ok = false; err = "Adesk'dan o'chirilmadi: " + e.getMessage(); }
        }
        l.setStatus(ok ? DELETED : ERROR);
        l.setError(err);
        l.setUpdatedAt(Instant.now());
        repo.save(l);
        return ok;
    }

    private void save(Map<String, AdeskLink> L, Want w, Long id, String hash, String status, String error) {
        AdeskLink l = L.get(w.key());
        if (l == null) l = AdeskLink.builder().kind(LEVEL).msKey(w.key()).build();
        l.setAdeskId(id); l.setHash(hash); l.setStatus(status); l.setError(error);
        l.setName(AdeskClient.cut(w.name(), 300)); l.setDocDate(w.date()); l.setSumTiyin(w.tiyin()); l.setUpdatedAt(Instant.now());
        L.put(w.key(), repo.save(l));
    }

    /* ==================== ogohlantirishlar ==================== */

    private void warnReturns(AdeskRun r, List<ReturnGap> gaps) {
        for (ReturnGap g : gaps) {
            String text = "Возврат поставщику №" + g.number() + " · " + g.date().format(RU) + ": " + (g.diff() == null
                    ? "tovar qaysi narxda olingani topilmadi, narxini tekshiring"
                    : "tovar olingan narxdan " + uz.kassa.bot.TextUtil.fmtTiyin(Math.abs(g.diff())) + " so'm " + (g.diff() > 0 ? "arzon" : "qimmat") + " qaytarilgan");
            warnOnce(r, RETURN + g.id(), g.date(), g.diff() == null ? 0 : g.diff(), text);
        }
    }

    /** Pul kamayadi, lekin foydaga ham, qarzga ham tushmaydi: investitsiya, kredit kabi statyadagi belgisiz to'lov. */
    private void warnCategories(AdeskRun r) {
        Map<Long, Integer> kinds = ad.categoryKinds();
        for (AdTx t : ad.transactions(cfg.levelFrom(), cfg.effectiveEnd())) {
            if (t.income() || t.transfer() || t.planned() || t.categoryId() == null || AdeskBalanceService.isOwnTransfer(t)) continue;
            if (t.contractorId() != null && !Boolean.FALSE.equals(t.commitment())) continue;   // qarz bo'lib turibdi — balans teng
            if (AdeskBalanceService.isExpense(t) && kinds.getOrDefault(t.categoryId(), 0) != INVESTMENT) continue;
            warnOnce(r, CATEGORY + t.id(), t.date(), t.signedTiyin(), "«" + t.categoryName() + "» · " + t.date().format(RU) + " · "
                    + uz.kassa.bot.TextUtil.fmtTiyin(Math.abs(t.signedTiyin())) + " so'm: bu statya foydaga xarajat bo'lib tushmaydi");
        }
    }

    /** Bitta holat bir marta aytiladi; summasi o'zgarsa — yana. */
    private void warnOnce(AdeskRun r, String key, LocalDate date, long tiyin, String text) {
        Map<String, AdeskLink> L = sync.links(r, LEVEL);
        AdeskLink l = L.get(key);
        if (l != null && Objects.equals(l.getSumTiyin(), tiyin)) return;
        if (l == null) l = AdeskLink.builder().kind(LEVEL).msKey(key).build();
        l.setStatus(SKIP); l.setName(AdeskClient.cut(text, 300)); l.setDocDate(date); l.setSumTiyin(tiyin); l.setUpdatedAt(Instant.now());
        L.put(key, repo.save(l));
        r.levelWarnings.add(text);
    }
}
