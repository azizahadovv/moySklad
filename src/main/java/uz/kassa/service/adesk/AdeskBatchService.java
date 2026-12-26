package uz.kassa.service.adesk;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import uz.kassa.domain.AdeskLink;
import uz.kassa.repo.AdeskLinkRepo;
import uz.kassa.service.adesk.AdeskClient.AdBatch;
import uz.kassa.service.adesk.AdeskClient.AdProduct;
import uz.kassa.service.adesk.AdeskHttp.AdeskException;
import uz.kassa.service.adesk.AdeskMsReader.MsStock;
import uz.kassa.service.moysklad.MsAuthException;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.*;

import static uz.kassa.domain.AdeskLink.*;

/**
 * 2026-12-26 «🏁 Boshlang'ich son»: tovarning davr boshidagi soni Adesk'da MoySklad'dagidan farq qilsa (01.09 dan oldingi hujjat keyin o'zgargan
 * yoki tovar Adesk'da partiyasiz turgan), Adesk'dagi boshlang'ich partiya to'g'rilanadi. MoySklad'da minusda bo'lgani 0 hisoblanadi (➖ Minuslar).
 * Faqat SONI farq qilgani o'zgaradi. Bog'lanish: adesk_link kind=BATCH, kalit — MoySklad tovar id, msCat — bot tegmasdan oldingi «son|narx»,
 * hash — bot yozgani. Standart o'chiq.
 */
@Service
@RequiredArgsConstructor
public class AdeskBatchService {

    private static final double EPS = 0.001;
    /** Avtomatik yurishda bundan ko'p farq — chala o'qilgan hisobot bo'lishi mumkin. */
    private static final int AUTO_MAX = 50;
    private static final int MAX_FAILS = 3;

    private final AdeskConfig cfg;
    private final AdeskClient ad;
    private final AdeskMsReader msr;
    private final AdeskLinkRepo repo;
    private final AdeskSyncService sync;

    /** have/want — son; narxlar tiyinda, bitta birlik uchun. */
    public record Diff(String msId, long adId, String name, String sku, double have, long havePrice, double want, long wantPrice, AdBatch batch) {
        /** Boshlang'ich ombor qiymati qancha o'zgaradi (tiyin). */
        public long delta() { return Math.round(want * wantPrice - have * havePrice); }
    }

    /** skipped — MoySklad'da arxivdagi tovarlar: qoldiq hisobotida ko'rinmaydi, tegilmaydi. */
    public record Scan(List<Diff> diffs, int skipped) {
        public long up() { return diffs.stream().mapToLong(Diff::delta).filter(x -> x > 0).sum(); }
        public long down() { return diffs.stream().mapToLong(Diff::delta).filter(x -> x < 0).sum(); }
    }

    public record Outcome(int done, int failed, int left, long delta) {}

    /** Hech narsa yozmaydi. */
    public Scan scan(AdeskRun r) {
        Map<String, MsStock> ms = new HashMap<>();
        for (MsStock s : msr.stockAt(cfg.start(), null)) ms.put(s.productId(), s);
        if (ms.isEmpty()) throw new IllegalStateException("MoySklad davr boshidagi qoldiqni bermadi");
        List<AdProduct> products = ad.products();
        if (products.stream().noneMatch(p -> p.batch() != null)) throw new IllegalStateException("Adesk boshlang'ich partiyalarni bermadi");
        Map<Long, String> byAd = new HashMap<>();
        Set<Long> twice = new HashSet<>();
        for (AdeskLink l : sync.links(r, PRODUCT).values())
            if (AdeskSyncService.linked(l) && byAd.put(l.getAdeskId(), l.getMsKey()) != null) twice.add(l.getAdeskId());
        List<Diff> out = new ArrayList<>();
        for (AdProduct p : products) {
            String id = byAd.get(p.id());
            if (p.type() != 1 || id == null || twice.contains(p.id())) continue;
            MsStock s = ms.get(id);
            AdBatch b = p.batch();
            double have = b == null ? 0 : b.quantity().doubleValue(), want = s == null ? 0 : s.qty();
            if (Math.abs(have - want) <= EPS) continue;
            long price = b == null ? 0 : AdeskSyncService.tiyin(b.price());
            out.add(new Diff(id, p.id(), p.name(), p.sku(), have, price, want, s == null ? price : s.costTiyin(), b));
        }
        if (out.stream().noneMatch(d -> d.want() == 0)) return new Scan(sorted(out), 0);
        Set<String> archived = msr.archivedProducts();
        List<Diff> keep = out.stream().filter(d -> d.want() != 0 || !archived.contains(d.msId())).toList();
        return new Scan(sorted(keep), out.size() - keep.size());
    }

    private static List<Diff> sorted(List<Diff> l) {
        return l.stream().sorted(Comparator.comparingLong((Diff d) -> -Math.abs(d.delta())).thenComparing(Diff::msId)).toList();
    }

    /** 🧪 Ko'pi bilan ikkita eng arzon farq: biri soni bor bo'ladigan, biri nolga tushadigan. Birinchi xatoda to'xtaydi. */
    public List<Diff> trial(AdeskRun r) {
        AdeskStockDocService.writable(cfg, sync);
        List<Diff> all = scan(r).diffs(), out = new ArrayList<>();
        for (boolean zero : new boolean[]{false, true}) {
            Diff d = all.stream().filter(x -> (x.want() == 0) == zero && x.delta() != 0).min(Comparator.comparingLong(x -> Math.abs(x.delta()))).orElse(null);
            if (d == null) continue;
            String err = write(r, d);
            if (err != null) throw new IllegalStateException("«" + d.name() + "» o'zgarmadi: " + err);
            out.add(d);
        }
        // tovarning o'zi (nomi, artikuli) o'zgarib qolmaganini ham ko'ramiz
        Map<Long, AdProduct> now = new HashMap<>();
        for (AdProduct p : ad.products()) now.put(p.id(), p);
        for (Diff d : out) {
            AdProduct p = now.get(d.adId());
            if (p == null || !p.name().equals(d.name()) || !p.sku().equals(d.sku())) throw new IllegalStateException("«" + d.name() + "» tovarining nomi yoki artikuli o'zgarib qoldi, Adesk'da tekshiring");
        }
        return out;
    }

    public Outcome apply(AdeskRun r) {
        AdeskStockDocService.writable(cfg, sync);
        return write(r, scan(r).diffs());
    }

    /** Har to'liq sinxronda (yoqilgan bo'lsa). */
    public void afterSync(AdeskRun r) {
        if (!cfg.stockBatches() || !r.full || r.stopped() || r.only != null) return;
        r.stage = "boshlang'ich sonlar";
        try {
            List<Diff> l = scan(r).diffs();
            if (l.size() > AUTO_MAX) r.note("Boshlang'ich son " + l.size() + " ta tovarda farq qildi, avtomatik tuzatilmadi: 📦 Ombor hujjatlari → 🏁 Boshlang'ich son");
            else write(r, l);
        } catch (MsAuthException e) {
            if (!e.forbidden()) throw e;
            r.note("MoySklad ruxsat bermadi (403): boshlang'ich sonlar tekshirilmadi");
        } catch (AdeskException e) {
            if (e.fatal) throw e;
            r.note("Boshlang'ich sonlar tekshirilmadi: " + e.getMessage());
        } catch (RuntimeException e) {   // asosiy sinxron tugagan — uni «yiqildi» qilmaydi
            r.note("Boshlang'ich sonlar tekshirilmadi: " + e.getMessage());
        }
        if (!r.stopped()) r.stage = "tugadi";
        r.progress = "";
    }

    private Outcome write(AdeskRun r, List<Diff> l) {
        int ok = 0, bad = 0, row = 0;
        long delta = 0;
        for (Diff d : l) {
            if (r.stopped() || row >= MAX_FAILS) break;
            r.progress = (ok + bad + 1) + "/" + l.size();
            if (write(r, d) == null) { ok++; row = 0; delta += d.delta(); } else { bad++; row++; }
        }
        return new Outcome(ok, bad, l.size() - ok, delta);
    }

    /** null — yozildi va Adesk javobi tasdiqladi; aks holda sababi. */
    private String write(AdeskRun r, Diff d) {
        Map<String, AdeskLink> L = sync.links(r, BATCH);
        AdeskLink l = L.get(d.msId());
        if (l == null) l = AdeskLink.builder().kind(BATCH).msKey(d.msId()).build();
        // avvalgi holat so'rovdan OLDIN saqlanadi: javob kelmasa ham qaytarish mumkin bo'lsin
        if (l.getMsCat() == null || !AdeskSyncService.linked(l)) { l.setMsCat(state(d.have(), d.havePrice())); l.setHash(l.getMsCat()); }
        l.setAdeskId(d.adId()); l.setName(AdeskClient.cut(d.name(), 300)); l.setDocDate(cfg.openingDate());
        l.setStatus(ERROR); l.setError("Adesk javobi kelmadi"); l.setUpdatedAt(Instant.now());
        L.put(d.msId(), l = repo.save(l));
        String err = null;
        try {
            if (!same(send(d.adId(), d.want(), d.wantPrice(), d.batch(), r), d.want())) err = "Adesk yangi sonni qabul qilmadi";
        } catch (AdeskException e) {
            if (e.fatal) throw e;
            err = e.getMessage();
        } catch (RuntimeException e) { err = String.valueOf(e.getMessage()); }
        if (err != null && landed(d)) err = null;   // javob boshqacha, lekin Adesk'da yangi son turibdi
        if (err == null) {
            l.setHash(state(d.want(), d.wantPrice()));
            l.setSumTiyin(d.delta());
            r.inc("bt.fixed");
            r.capital("«" + d.name() + "» boshlang'ich soni: " + AdeskSyncService.qty(d.have()) + " → " + AdeskSyncService.qty(d.want()), d.delta());
        } else r.inc("bt.error");
        l.setStatus(err == null ? OK : ERROR); l.setError(err); l.setUpdatedAt(Instant.now());
        L.put(d.msId(), repo.save(l));
        return err;
    }

    private static boolean same(AdBatch b, double qty) { return Math.abs((b == null ? 0 : b.quantity().doubleValue()) - qty) <= EPS; }

    private boolean landed(Diff d) {
        try { return ad.products().stream().anyMatch(p -> p.id() == d.adId() && same(p.batch(), d.want())); }
        catch (AdeskException e) { if (e.fatal) throw e; return false; }
        catch (RuntimeException e) { return false; }
    }

    private AdBatch send(long id, double qty, long price, AdBatch old, AdeskRun r) {
        Map<String, String> p = new LinkedHashMap<>();
        p.put("with_initial_batch", "true");
        p.put("initial_batch_date", (old == null || old.date() == null ? cfg.openingDate() : old.date()).toString());
        p.put("initial_batch_quantity", AdeskSyncService.qty(qty));
        p.put("initial_batch_price", AdeskSyncService.som(price).toPlainString());
        p.put("initial_batch_currency", cfg.currency());
        p.put("initial_batch_legal_entity", String.valueOf(old != null && old.legalEntity() != null ? old.legalEntity() : legal(r)));
        try { return ad.updateBatch(id, p); }
        catch (AdeskException e) {
            if (e.fatal || qty > 0 || e.http == 0 || e.http >= 500) throw e;
            return ad.updateBatch(id, Map.of("with_initial_batch", "false"));   // nol sonni qabul qilmadi — partiyaning o'zi olinadi
        }
    }

    /** Partiyasi yo'q tovarga: otgruzkalar bilan bir xil asosiy (001) yuridik shaxs. */
    private Long legal(AdeskRun r) {
        if (r.orgs.isEmpty()) r.orgs = msr.orgs();
        Map<String, AdeskLink> L = sync.links(r, ORG);
        for (var o : r.orgs) if (o.name().startsWith("001") && AdeskSyncService.linked(L.get(o.id()))) return L.get(o.id()).getAdeskId();
        throw new IllegalStateException("001 yuridik shaxs Adesk'da topilmadi");
    }

    /** {tuzatilgan, xato}. */
    public int[] counts() {
        int[] c = new int[2];
        for (AdeskLink l : repo.findByKind(BATCH)) { if (ERROR.equals(l.getStatus())) c[1]++; else if (AdeskSyncService.linked(l)) c[0]++; }
        return c;
    }

    /** 🗑 Bot o'zgartirgan sonlar avvalgisiga qaytadi, avtomatik tuzatish o'chadi. {qaytdi, xato}. */
    public int[] removeAll(AdeskRun r) {
        AdeskStockDocService.writable(cfg, sync);
        cfg.setStockBatches(false);
        int[] c = new int[2];
        Map<Long, AdProduct> now = new HashMap<>();
        for (AdProduct p : ad.products()) now.put(p.id(), p);
        for (AdeskLink l : new ArrayList<>(sync.links(r, BATCH).values())) {
            if (r.stopped()) break;
            if (!AdeskSyncService.linked(l) || l.getMsCat() == null) continue;
            String[] s = l.getMsCat().split("\\|"), w = l.getHash().split("\\|");
            double qty = Double.parseDouble(s[0]);
            long price = Long.parseLong(s[1]);
            String err = null;
            try {
                AdBatch b = send(l.getAdeskId(), qty, price, now.containsKey(l.getAdeskId()) ? now.get(l.getAdeskId()).batch() : null, r);
                if (!same(b, qty)) err = "Adesk eski sonni qabul qilmadi";
            } catch (AdeskException e) {
                if (e.fatal) throw e;
                err = e.getMessage();
            }
            if (err == null) r.capital("«" + l.getName() + "» boshlang'ich soni qaytarildi", Math.round(qty * price - Double.parseDouble(w[0]) * Long.parseLong(w[1])));
            l.setStatus(err == null ? DELETED : ERROR); l.setError(err); l.setUpdatedAt(Instant.now());
            repo.save(l);
            c[err == null ? 0 : 1]++;
        }
        return c;
    }

    private static String state(double qty, long price) { return AdeskSyncService.qty(qty) + "|" + price; }
}
