package uz.kassa.service.adesk;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import uz.kassa.domain.AdeskLink;
import uz.kassa.repo.AdeskLinkRepo;
import uz.kassa.service.adesk.AdeskClient.AdProduct;
import uz.kassa.service.adesk.AdeskHttp.AdeskException;
import uz.kassa.service.adesk.AdeskPayFixService.Group;
import uz.kassa.service.adesk.AdeskMsReader.MsGoodsDoc;
import uz.kassa.service.adesk.AdeskMsReader.MsPos;
import uz.kassa.service.moysklad.MsAuthException;

import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.*;

import static uz.kassa.domain.AdeskLink.*;

/**
 * 2026-12-26 «🧰 Xizmat xarajatlari»: Adesk'da XIZMAT turidagi pozitsiyali priyomka faqat qarz yozadi — xarajat foydaga tushmaydi va balans
 * teng chiqmaydi. Har shunday priyomkaning xizmat qatorlari o'sha sanada «Списать в себестоимость» qilinadi (qo'lda sinaldi, 26.12:
 * 3,2 mln yozuv — kapital aynan shuncha kamaydi, qarz o'zgarmadi). Bog'lanish: adesk_link kind=SVCCOST, kalit — priyomka id.
 * Adesk bu yozuvda izoh va kontragentni qabul qilmaydi, shuning uchun o'chirish faqat saqlangan id bo'yicha. Standart o'chiq.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class AdeskServiceCostService {

    private static final int SERVICE = 2;
    /** Yaratish so'roviga javob kelmadi: yozilgan-yozilmagani noma'lum — o'zi qayta yubormaydi (nusxa xavfi). */
    static final String UNSURE = "Adesk javob bermadi — yozuv bor-yo'qligini Adesk'da tekshiring: ";
    /** Sinov uchun eng kichik summa: 100 000 so'm. */
    private static final long TRIAL_MIN = 100_000_00L;

    private final AdeskConfig cfg;
    private final AdeskClient ad;
    private final AdeskMsReader msr;
    private final AdeskLinkRepo repo;
    private final AdeskSyncService sync;
    private final AdeskPayFixService pays;
    /** Oxirgi tuzatishdagi oluvchi guruhlari: to'lovning o'zi uchun MoySklad'dan priyomkalar qayta o'qilmaydi. */
    private volatile Map<Long, Group> known;

    /** Bitta priyomkaning yoziladigan xizmat qismi. */
    record Want(MsGoodsDoc doc, String products, long tiyin) {}

    /** Reja: oy → jami xizmat summasi; count — priyomkalar; written — allaqachon yozilgani. */
    public record Plan(SortedMap<YearMonth, Long> months, int count, int written, AdeskPayFixService.Scan pays, Set<Long> received) {
        /** Qarzni yopadi, lekin MoySklad'da priyomkasi yo'q: xarajati foydada ko'rinmaydi, priyomka kiritilsa ko'rinadi. */
        public List<AdeskPayFixService.Left> noReceipt() {
            return pays.changes().stream().filter(c -> c.group() == Group.SERVICE && !received.contains(c.tx().contractorId()))
                    .map(c -> new AdeskPayFixService.Left(c.tx(), "MoySklad'da priyomkasi yo'q, xarajati foydada ko'rinmaydi")).toList();
        }

        public long total() { return months.values().stream().mapToLong(Long::longValue).sum(); }
    }

    public record Outcome(int created, int updated, int removed, int failed, int left, String sample, LocalDate date, long tiyin,
                          int paid, int payFailed, int payLeft) {
        public Outcome(int created, int updated, int removed, int failed, int left, String sample, LocalDate date, long tiyin) {
            this(created, updated, removed, failed, left, sample, date, tiyin, 0, 0, 0);
        }
    }

    /* ==================== faqat o'qiydi ==================== */

    public Plan plan() {
        SortedMap<YearMonth, Long> m = new TreeMap<>();
        List<MsGoodsDoc> docs = msr.goodsDocs("supply", cfg.start(), cfg.effectiveEnd(), null);
        List<Want> all = wants(docs);
        Map<String, AdeskLink> L = map(SVCCOST);
        int written = 0;
        for (Want w : all) {
            m.merge(YearMonth.from(w.doc().date()), w.tiyin(), Long::sum);
            AdeskLink l = L.get(w.doc().id());
            if (AdeskSyncService.linked(l)) written++;
        }
        return new Plan(m, all.size(), written, pays.scan(cfg.start(), cfg.effectiveEnd(), groups()), received(docs));
    }

    /** {Adesk'da turgan yozuvlar, xato}. */
    public int[] counts() {
        int[] c = new int[2];
        for (AdeskLink l : repo.findByKind(SVCCOST)) {
            if (AdeskSyncService.linked(l)) c[0]++;
            if (ERROR.equals(l.getStatus())) c[1]++;
        }
        return c;
    }

    /* ==================== yozish ==================== */

    /** onlyOne — bitta sinov: o'tgan oylardagi (balansi endi o'zgarmaydigan) eng kichik xizmat priyomkasi. */
    public Outcome apply(AdeskRun r, boolean onlyOne) {
        writable();
        prepare(r);
        List<MsGoodsDoc> docs = msr.goodsDocs("supply", cfg.start(), cfg.effectiveEnd(), null);
        List<Want> want = wants(docs);
        if (onlyOne) {
            LocalDate month = cfg.today().withDayOfMonth(1);
            YearMonth first = YearMonth.from(cfg.start());   // birinchi oy farqi boshlang'ich kapitalga singib ketadi — sinovga yaramaydi
            Map<String, AdeskLink> L = sync.links(r, SVCCOST);
            for (AdeskLink l : L.values())   // oldingi sinovning taqdiri noma'lum — yana yozilsa nusxa bo'lishi mumkin
                if (ERROR.equals(l.getStatus()) && l.getError() != null && l.getError().startsWith(UNSURE))
                    throw new IllegalStateException(UNSURE + "Приёмка №" + l.getName() + " · " + l.getDocDate());
            Want one = want.stream().filter(w -> !AdeskSyncService.linked(L.get(w.doc().id())) && w.tiyin() >= TRIAL_MIN
                            && w.doc().date().isBefore(month) && YearMonth.from(w.doc().date()).isAfter(first))
                    .min(Comparator.comparingLong(Want::tiyin).thenComparing(w -> w.doc().id())).orElse(null);
            if (one == null) return new Outcome(0, 0, 0, 0, 0, "", null, 0);
            int[] c = write(r, List.of(one), true);
            return new Outcome(c[0], c[1], 0, c[2], 0, c[0] + c[1] == 0 ? "" : "Приёмка №" + one.doc().number(), one.doc().date(), one.tiyin());
        }
        pays.settleCategory();   // statya yo'q bo'lsa — hech narsa yozilmasdan to'xtaydi (yarim holat qolmasin)
        int[] c = write(r, want, true);
        int removed = r.stopped() ? 0 : dropMissing(r, want);
        int[] p = new int[2];
        int payLeft = 0;
        if (!r.stopped()) {
            Map<Long, Group> groups = groups();
            p = pays.fix(r, cfg.start(), cfg.effectiveEnd(), groups);
            if (!r.stopped()) known = groups;
            if (!r.stopped()) payLeft = pays.scan(cfg.start(), cfg.effectiveEnd(), groups).changes().size();   // qayta o'qib tekshirish
        }
        return new Outcome(c[0], c[1], removed, c[2], want.size() - c[3], "", null, 0, p[0], p[1], payLeft);
    }

    /** 🧪 To'lov sinovi: bittasida belgi olinadi, bittasida statya almashadi. */
    public List<AdeskPayFixService.Trial> payTrial(AdeskRun r) {
        writable();
        return pays.trial(r, groups());
    }

    /**
     * Oluvchi guruhi: MoySklad kontragenti — to'lov qarz harakati bo'lib qoladi (MoySklad «Взаиморасчеты» dagidek);
     * NONE (xodim, o'z firmamiz; ro'yxatda yo'q ham shunday) — belgi olinadi: MoySklad ham ularni kontragentlar qarziga qo'shmaydi.
     */
    private Map<Long, Group> groups() {
        Map<Long, Group> out = new HashMap<>();
        for (AdeskLink l : repo.findByKind(CONTRACTOR)) if (AdeskSyncService.linked(l)) out.put(l.getAdeskId(), Group.SERVICE);
        Set<Long> suppliers = Set.copyOf(out.keySet());
        for (String kind : List.of(EMPLOYEE, ORGC)) for (AdeskLink l : repo.findByKind(kind)) if (AdeskSyncService.linked(l)) {
            if (suppliers.contains(l.getAdeskId())) out.remove(l.getAdeskId());   // Adesk'da kontragent bilan birlashgan — «Закупка»si haqiqiy bo'lishi mumkin
            else out.put(l.getAdeskId(), Group.NONE);
        }
        return out;
    }

    /** Birorta priyomkasi bor kontragentlar (Adesk id). */
    private Set<Long> received(List<MsGoodsDoc> docs) {
        Map<String, AdeskLink> ctr = map(CONTRACTOR);
        Set<Long> out = new HashSet<>();
        for (MsGoodsDoc d : docs) if (d.applicable() && AdeskSyncService.linked(ctr.get(d.agentId()))) out.add(ctr.get(d.agentId()).getAdeskId());
        return out;
    }

    /** Har sinxronda (yoqilgan bo'lsa): priyomkalar faqat to'liq yurishda yoki tovar hujjatlari o'zgarganda o'qiladi (429 xavfi). */
    public void afterSync(AdeskRun r) {
        if (!cfg.serviceCosts() || r.stopped() || r.only != null || r.forbidden.contains("supply")) return;
        boolean goods = r.get("cm.created") + r.get("cm.updated") + r.get("cm.removed") + r.get("cm.adopted") + r.get("cm.restored") > 0;
        LocalDate fresh = freshPayment(r);
        if (!r.full && !goods && fresh == null) return;
        r.stage = "xizmat xarajatlari";
        try {
            Map<Long, Group> before = known;
            if (!r.full && !goods && before != null) { pays.fix(r, fresh, cfg.effectiveEnd(), before); done(r); return; }
            List<MsGoodsDoc> docs = msr.goodsDocs("supply", cfg.start(), cfg.effectiveEnd(), null);
            List<Want> want = wants(docs);
            if (r.projectId == null) r.projectId = sync.resolveProject(r);
            write(r, want, false);
            if (!r.stopped()) dropMissing(r, want);
            if (!r.stopped()) {
                Map<Long, Group> now = groups();
                boolean all = r.full || !now.equals(before);   // yangi kontragent qo'shildi — eski to'lovlar ham ko'riladi
                if (all || fresh != null) pays.fix(r, all ? cfg.start() : fresh, cfg.effectiveEnd(), now);
                if (!r.stopped()) known = now;   // xato bo'lsa eskisi qoladi — keyingi yurishda qayta uriniladi
            }
        } catch (MsAuthException e) {
            if (!e.forbidden()) throw e;
            r.note("MoySklad ruxsat bermadi (403): xizmat xarajatlari o'tmadi");
        } catch (AdeskException e) {
            if (e.fatal) throw e;
            r.note("Xizmat xarajatlari o'tmadi: " + e.getMessage());
        } catch (RuntimeException e) {   // asosiy sinxron tugagan — uni «yiqildi» qilmaydi
            r.note("Xizmat xarajatlari o'tmadi: " + e.getMessage());
        }
        done(r);
    }

    private static void done(AdeskRun r) {
        if (!r.stopped()) r.stage = "tugadi";
        r.progress = "";
    }

    /** Shu yurishda Adesk'ka yozilgan (yangi, tiklangan, yangilangan) chiqim to'lovlarining eng erta sanasi; yo'q bo'lsa — null. */
    private LocalDate freshPayment(AdeskRun r) {
        LocalDate lo = null;
        for (AdeskLink l : sync.links(r, MONEY).values()) {
            if (!AdeskSyncService.linked(l) || FROM_AD.equals(l.getOrigin()) || l.getSumTiyin() == null || l.getSumTiyin() >= 0) continue;
            if (l.getDocDate() == null || l.getUpdatedAt() == null || l.getUpdatedAt().isBefore(r.startedInstant)) continue;
            if (lo == null || l.getDocDate().isBefore(lo)) lo = l.getDocDate();
        }
        return lo != null && lo.isBefore(cfg.start()) ? cfg.start() : lo;
    }

    /** 🗑 Ortga qaytarish: to'lovlar eski holatiga, bot yozgan hisobdan chiqarishlar olinadi, avtomatik yozish o'chadi. */
    public Outcome removeAll(AdeskRun r) {
        writable();
        cfg.setServiceCosts(false);
        int[] p = pays.removeAll(r);
        int ok = 0, bad = 0;
        for (AdeskLink l : new ArrayList<>(sync.links(r, SVCCOST).values())) {
            if (r.stopped()) break;
            if (!AdeskSyncService.linked(l)) continue;
            if (remove(l)) ok++; else bad++;
            r.progress = String.valueOf(ok + bad);
        }
        return new Outcome(0, 0, ok, bad, 0, "", null, 0, p[0], p[1], p[2]);
    }

    /* ==================== yordamchilar ==================== */

    private void writable() {
        if (cfg.verifyOnly()) throw new IllegalArgumentException(uz.kassa.config.AppProps.VERIFY_ONLY_TEXT);
        String stale = sync.staleInstance();
        if (stale != null) throw new IllegalArgumentException(stale);
    }

    private void prepare(AdeskRun r) {
        for (AdeskLink o : sync.links(r, ORG).values()) if (AdeskSyncService.linked(o)) r.orgLe.put(o.getMsKey(), o.getAdeskId());
        r.projectId = sync.resolveProject(r);
    }

    private Map<String, AdeskLink> map(String kind) {
        Map<String, AdeskLink> m = new HashMap<>();
        repo.findByKind(kind).forEach(l -> m.put(l.getMsKey(), l));
        return m;
    }

    /** Adesk'da qarz bo'lib turgan priyomkalarning xizmat qatorlari. Tur Adesk tovaridan olinadi — «Ustanovka» kabi tovar turidagilar kirmaydi. */
    private List<Want> wants(List<MsGoodsDoc> docs) {
        Set<Long> services = new HashSet<>();
        for (AdProduct p : ad.products()) if (p.type() == SERVICE) services.add(p.id());
        Map<String, AdeskLink> products = map(PRODUCT), commits = map(COMMIT);
        List<Want> out = new ArrayList<>();
        for (MsGoodsDoc d : docs) {
            if (!d.applicable() || !AdeskSyncService.linked(commits.get(d.id()))) continue;
            Map<Long, double[]> merged = new LinkedHashMap<>();   // majburiyatdagi kabi: bir xizmat — bitta qator
            for (MsPos p : d.positions()) {
                AdeskLink pl = products.get(p.assortmentId());
                if (!AdeskSyncService.linked(pl) || !services.contains(pl.getAdeskId())) continue;
                double[] a = merged.computeIfAbsent(pl.getAdeskId(), k -> new double[2]);
                a[0] += p.quantity();
                a[1] += p.quantity() * p.priceTiyin();
            }
            ArrayNode arr = JsonNodeFactory.instance.arrayNode();
            double sum = 0;
            for (var e : merged.entrySet()) {
                double q = e.getValue()[0], s = e.getValue()[1];
                if (q <= 0 || s <= 0) continue;
                sum += s;
                arr.addObject().put("product_id", e.getKey()).put("price", AdeskSyncService.priceText(s, q)).put("quantity", AdeskSyncService.qty(q));
            }
            if (!arr.isEmpty()) out.add(new Want(d, arr.toString(), Math.round(sum)));
        }
        return out;
    }

    /** {yangi, almashtirilgan, xato, Adesk'da to'g'ri turgani}. manual — tugma bosilgan: javobsiz qolganlari ham qayta yuboriladi. */
    private int[] write(AdeskRun r, List<Want> want, boolean manual) {
        if (r.projectId == null) throw new IllegalStateException("Adesk proyekti topilmadi — xarajatni proyektsiz yozib bo'lmaydi");
        int[] c = new int[4];
        Map<String, AdeskLink> L = sync.links(r, SVCCOST);
        int i = 0;
        for (Want w : want) {
            if (r.stopped()) return c;
            r.progress = (++i) + "/" + want.size();
            AdeskLink l = L.get(w.doc().id());
            boolean had = AdeskSyncService.linked(l);
            if (!manual && l != null && ERROR.equals(l.getStatus()) && l.getError() != null && l.getError().startsWith(UNSURE)) { c[2]++; continue; }
            Long le = r.orgLe.get(w.doc().orgId());
            if (le == null) { save(L, w, had ? l.getAdeskId() : null, had ? l.getHash() : null, ERROR, "yuridik shaxs Adesk'da yo'q"); c[2]++; continue; }
            Map<String, String> p = new LinkedHashMap<>();
            p.put("date", w.doc().date().toString());
            p.put("legal_entity", String.valueOf(le));
            p.put("project", String.valueOf(r.projectId));
            p.put("products", w.products());
            String hash = AdeskSyncService.sha(p.toString());
            if (had && hash.equals(l.getHash()) && !ERROR.equals(l.getStatus())) { c[3]++; continue; }
            Long old = had ? l.getAdeskId() : null;
            try {
                // id bor yozuv joyida yangilanadi: takror yuborilsa ham nusxa bo'lmaydi
                long id;
                if (old != null) { ad.updateExpense(old, p); id = old; }
                else id = ad.createExpense(p);
                if (id <= 0) throw new AdeskException(0, 0, "javobda id yo'q", false);
                save(L, w, id, hash, OK, null);
                c[old == null ? 0 : 1]++;
                c[3]++;
                r.inc(old == null ? "sc.created" : "sc.updated");
            } catch (AdeskException e) {
                if (e.fatal) throw e;
                boolean unsure = old == null && (e.http == 0 || e.http >= 500);
                if (old != null && AdeskSyncService.notFound(e.getMessage()))   // Adesk'da qo'lda o'chirilgan — keyingi yurishda yangisi yoziladi
                    save(L, w, null, null, ERROR, "Adesk'da o'chirilgan, qayta yoziladi");
                else save(L, w, old, had ? l.getHash() : null, ERROR, (unsure ? UNSURE : "") + e.getMessage());
                c[2]++;
                r.inc("sc.error");
            }
        }
        return c;
    }

    /** Priyomka o'chgan, o'tkazilmagan yoki xizmati qolmagan. Ko'p bo'lsa (chala o'qilgan ro'yxat) — hech biri o'chirilmaydi. */
    private int dropMissing(AdeskRun r, List<Want> want) {
        Set<String> keep = new HashSet<>();
        want.forEach(w -> keep.add(w.doc().id()));
        List<AdeskLink> rm = new ArrayList<>();
        long all = 0;
        for (AdeskLink l : sync.links(r, SVCCOST).values()) {
            if (!AdeskSyncService.linked(l)) continue;
            all++;
            if (!keep.contains(l.getMsKey())) rm.add(l);
        }
        if (rm.size() > 5 && rm.size() * 10L > all) {
            r.note("Xizmat xarajatlarini o'chirish to'xtatildi: " + rm.size() + " / " + all + " ta — ro'yxat chala o'qilgan bo'lishi mumkin");
            return 0;
        }
        int n = 0;
        for (AdeskLink l : rm) if (remove(l)) { n++; r.inc("sc.removed"); }
        return n;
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
        AdeskLink l = L.get(w.doc().id());
        if (l == null) l = AdeskLink.builder().kind(SVCCOST).msKey(w.doc().id()).build();
        l.setAdeskId(id); l.setHash(hash); l.setStatus(status); l.setError(error);
        l.setName(AdeskClient.cut(w.doc().number(), 300)); l.setMsType("supply");
        l.setDocDate(w.doc().date()); l.setSumTiyin(w.tiyin()); l.setUpdatedAt(Instant.now());
        L.put(w.doc().id(), repo.save(l));
    }
}
