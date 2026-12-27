package uz.kassa.service.adesk;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import uz.kassa.domain.AdeskLink;
import uz.kassa.repo.AdeskLinkRepo;
import uz.kassa.service.adesk.AdeskClient.AdCommit;
import uz.kassa.service.adesk.AdeskHttp.AdeskException;
import uz.kassa.service.adesk.AdeskMsReader.MsBalance;
import uz.kassa.service.adesk.AdeskMsReader.MsGoodsDoc;
import uz.kassa.service.adesk.AdeskMsReader.MsMoneyDoc;
import uz.kassa.service.moysklad.MsAuthException;

import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.*;

import static uz.kassa.domain.AdeskLink.*;

/**
 * 2026-12-25 «💳 Eski qarzlar»: Adesk'da yo'q bo'lgan ikki narsa kontragent qarziga qo'shiladi —
 * 1) davr boshigacha (01.09) yig'ilgan qarzlar, 2) MoySklad «Корректировка взаиморасчетов» hujjatlari.
 * Ikkalasi ham tovarsiz va PROYEKTSIZ majburiyat: «out» — bizga qarz, «in» — biz qarz (proyektli «out» Выручка'ga kirardi, 2026-11-04).
 * Boshlang'ich qarz faqat tugma bilan va jami MoySklad'dagi «Начальный остаток» ga teng chiqsagina yoziladi; korrektirovkalar —
 * yoqilgach har sinxronda. Bog'lanish: adesk_link kind=DEBT, kalit «open:&lt;kontragent&gt;» / «adj:&lt;hujjat&gt;».
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class AdeskDebtService {

    static final String OPEN = "open:", ADJ = "adj:";
    /** Valyuta kursi yaxlitlashi uchun jami bo'yicha ruxsat etilgan farq: 1 000 so'm. */
    static final long TOLERANCE = 100_000;
    private static final DateTimeFormatter RU = DateTimeFormatter.ofPattern("dd.MM.yyyy");

    private final AdeskConfig cfg;
    private final AdeskClient ad;
    private final AdeskMsReader msr;
    private final AdeskLinkRepo repo;
    private final AdeskSyncService sync;

    /** Kontragentning davr boshidagi qoldig'i (tiyin, MoySklad ishorasi: manfiy — bizga qarzdor). */
    public record Opening(String cpId, String name, long tiyin) {}

    public record Openings(List<Opening> rows) {
        public long total() { return rows.stream().mapToLong(Opening::tiyin).sum(); }
        public long owedToUs() { return -rows.stream().mapToLong(Opening::tiyin).filter(t -> t < 0).sum(); }
        public long owedByUs() { return rows.stream().mapToLong(Opening::tiyin).filter(t -> t > 0).sum(); }
        public boolean matches(long expected) { return Math.abs(total() - expected) <= TOLERANCE; }
    }

    /** left — hali yozilmagan (sinov rejimida yoki xatodan keyin). */
    public record Outcome(int created, int updated, int removed, int failed, int left, String sample) {}

    /** Adesk'ka yoziladigan bitta majburiyat; signed — MoySklad ishorasi (manfiy — bizga qarz). */
    private record Want(String key, String agentType, String agentId, String orgId, LocalDate date, String number, long signed, String description) {}

    /* ==================== hisoblash (faqat o'qiydi) ==================== */

    /**
     * Boshlang'ich qarz = joriy balans − davr boshidan beri bo'lgan harakat. Balans hujjatlardan oldin va keyin o'qiladi: oraliqda
     * o'zgarsa (kimdir hujjat kiritgan) — qayta, 3 marta ham bo'lmasa xato.
     */
    public Openings compute() {
        LocalDate from = cfg.start();
        for (int attempt = 0; attempt < 3; attempt++) {
            List<MsBalance> before = msr.counterpartyBalances();
            if (before.isEmpty()) throw new IllegalStateException("MoySklad «Взаиморасчеты» hisoboti bo'sh o'qildi");
            Map<String, Long> move = new HashMap<>();
            Map<String, String> cur = msr.currencies();
            for (MsMoneyDoc d : msr.moneyDocs(from, null, null, cur)) add(move, d.agentType(), d.agentId(), d.applicable(), d.signedTiyin());
            for (var e : AdeskMsReader.GOODS_ENTITIES.entrySet())
                for (MsGoodsDoc d : msr.goodsDocsLite(e.getKey(), from, null))
                    add(move, d.agentType(), d.agentId(), d.applicable(), "in".equals(e.getValue()) ? d.sumTiyin() : -d.sumTiyin());
            for (MsMoneyDoc d : msr.debtCorrections(from, null, cur)) add(move, d.agentType(), d.agentId(), d.applicable(), d.sumTiyin());
            if (!byId(before).equals(byId(msr.counterpartyBalances()))) continue;
            List<Opening> out = new ArrayList<>();
            for (MsBalance b : before) {
                long t = b.tiyin() - move.getOrDefault(b.id(), 0L);
                if (t != 0) out.add(new Opening(b.id(), b.name(), t));
            }
            out.sort(Comparator.comparingLong((Opening o) -> -Math.abs(o.tiyin())).thenComparing(Opening::cpId));
            return new Openings(out);
        }
        throw new IllegalStateException("hisoblash paytida MoySklad'da hujjatlar o'zgarib turdi — tinchroq vaqtda qayta bosing");
    }

    private static void add(Map<String, Long> m, String type, String id, boolean applicable, long tiyin) {
        if (applicable && "counterparty".equals(type) && id != null && !id.isBlank()) m.merge(id, tiyin, Long::sum);
    }

    private static Map<String, Long> byId(List<MsBalance> l) {
        Map<String, Long> m = new HashMap<>();
        l.forEach(b -> m.put(b.id(), b.tiyin()));
        return m;
    }

    /* ==================== yozish ==================== */

    /**
     * Boshlang'ich qarzlarni yozish. expected — SuperAdmin kiritgan MoySklad jami; teng bo'lmasa hech narsa yozilmaydi.
     * onlyOne — bitta sinov yozuvi: bizga qarzdor («out» — Выручка'ga tushish xavfi shunda), 1 mln so'mdan katta eng kichigi.
     */
    public Outcome applyOpenings(AdeskRun r, long expected, boolean onlyOne) {
        writable();
        Openings o = compute();
        if (!o.matches(expected)) throw new IllegalArgumentException("jami o'zgardi: tasdiqlangan " + txt(expected) + ", hozir " + txt(o.total())
                + " — «🧮 Hisoblash» ni qayta bosing");
        prepare(r);
        LocalDate day = cfg.start().minusDays(1);
        List<Want> want = new ArrayList<>();
        for (Opening x : o.rows())
            want.add(new Want(OPEN + x.cpId(), "counterparty", x.cpId(), "", day, x.name(), x.tiyin(),
                    "MS Boshlang'ich qarz " + cfg.start().format(RU) + " · " + x.name()));
        if (onlyOne) {
            List<Want> todo = want.stream().filter(w -> !AdeskSyncService.linked(sync.links(r, DEBT).get(w.key()))).toList();
            Want one = todo.stream().filter(w -> w.signed() <= -100_000_000L).max(Comparator.comparingLong(Want::signed))
                    .orElse(todo.stream().filter(w -> w.signed() < 0).findFirst().orElse(todo.isEmpty() ? null : todo.get(0)));
            int[] c = one == null ? new int[4] : write(r, List.of(one));
            return new Outcome(c[0], c[1], 0, c[2], todo.size() - c[0], one == null || c[0] + c[1] == 0 ? "" : one.number() + " — " + txt(one.signed()));
        }
        int[] c = write(r, want);
        int removed = r.stopped() ? 0 : dropMissing(r, OPEN, want);
        return new Outcome(c[0], c[1], removed, c[2], want.size() - c[3], "");
    }

    /**
     * Har sinxronda (yoqilgan bo'lsa): «Корректировка взаиморасчетов» — yangi, o'zgargan va o'chirilganlari.
     * Sana — davr boshidan bir kun oldin: qarshi tomoni yo'q yozuv o'z sanasida tursa Adesk'da o'sha oydan boshlab Активы ≠ Пассивы.
     * 🟰 Tenglik yoqilgan bo'lsa yangisi o'z sanasida: qarshi tomonini {@link AdeskLevelService} yozadi.
     * Xodim va o'z firmamizniki o'tmaydi: MoySklad ularni kontragentlar qarziga qo'shmaydi.
     */
    public void corrections(AdeskRun r) {
        if (!cfg.debtCorrections() || r.stopped() || r.only != null) return;
        r.stage = "qarz korrektirovkalari";
        List<MsMoneyDoc> docs;
        try { docs = msr.debtCorrections(cfg.start(), cfg.effectiveEnd(), msr.currencies()); }
        catch (MsAuthException e) {
            if (!e.forbidden()) throw e;
            r.forbidden.add("counterpartyadjustment");
            r.note("MoySklad ruxsat bermadi (403): корректировка взаиморасчетов o'tmadi");
            return;
        } catch (RuntimeException e) {   // asosiy sinxron tugagan — uni «yiqildi» qilmaydi, keyingi yurishda qayta
            r.note("Qarz korrektirovkalari o'qilmadi: " + e.getMessage());
            return;
        }
        List<Want> want = new ArrayList<>();
        LocalDate day = cfg.start().minusDays(1);
        Map<String, AdeskLink> L = sync.links(r, DEBT);
        for (MsMoneyDoc d : docs)
            if (d.applicable() && d.sumTiyin() != 0 && "counterparty".equals(d.agentType()) && !d.agentId().isBlank())
                want.add(new Want(ADJ + d.id(), d.agentType(), d.agentId(), d.orgId(), AdeskLevelService.ownDate(cfg, L.get(ADJ + d.id())) ? d.date() : day, d.number(), d.sumTiyin(),
                        "MS Корректировка взаиморасчетов №" + d.number() + " · " + d.date().format(RU) + (d.description().isBlank() ? "" : " · " + d.description().replaceAll("\\s+", " "))));
        write(r, want);
        if (!r.stopped()) dropMissing(r, ADJ, want);
        if (!r.stopped()) r.stage = "tugadi";
        r.progress = "";
    }

    /** 🗑 Ortga qaytarish: bot yozgan barcha qarz yozuvlari Adesk'dan olinadi, korrektirovkalar o'tkazish o'chiriladi. */
    public Outcome removeAll(AdeskRun r) {
        writable();
        cfg.setDebtCorrections(false);
        int ok = 0, bad = 0;
        for (AdeskLink l : new ArrayList<>(sync.links(r, DEBT).values())) {
            if (r.stopped()) break;
            if (!AdeskSyncService.linked(l)) continue;
            if (remove(r, l)) ok++; else bad++;
            r.progress = String.valueOf(ok + bad);
        }
        return new Outcome(0, 0, ok, bad, 0, "");
    }

    /** Adesk'da turgan yozuvlar soni: {boshlang'ich, korrektirovka, xato}. */
    public int[] counts() {
        int[] c = new int[3];
        for (AdeskLink l : repo.findByKind(DEBT)) {
            if (AdeskSyncService.linked(l)) c[l.getMsKey().startsWith(OPEN) ? 0 : 1]++;
            if (ERROR.equals(l.getStatus())) c[2]++;
        }
        return c;
    }

    /* ==================== yordamchilar ==================== */

    private void writable() {
        if (cfg.verifyOnly()) throw new IllegalArgumentException(uz.kassa.config.AppProps.VERIFY_ONLY_TEXT);
        String stale = sync.staleInstance();
        if (stale != null) throw new IllegalArgumentException(stale);
    }

    private void prepare(AdeskRun r) {
        r.orgs = msr.orgs();
        r.employees = msr.employees();
        for (AdeskLink o : sync.links(r, ORG).values()) if (AdeskSyncService.linked(o)) r.orgLe.put(o.getMsKey(), o.getAdeskId());
    }

    /** Kontragent qarzi firma kesimida emas — asosiy (001) yuridik shaxs. */
    static Long legalEntity(AdeskRun r, String orgId) {
        Long le = r.orgLe.get(orgId);
        if (le != null) return le;
        for (var o : r.orgs) if (o.name().startsWith("001") && r.orgLe.containsKey(o.id())) return r.orgLe.get(o.id());
        throw new IllegalStateException("yuridik shaxs Adesk'da yo'q — avval to'liq sinxron qiling");
    }

    /** {yangi, yangilangan, xato, Adesk'da to'g'ri turgani}. */
    private int[] write(AdeskRun r, List<Want> want) {
        int[] c = new int[4];
        Map<String, AdeskLink> L = sync.links(r, DEBT);
        Map<LocalDate, Map<String, Deque<AdCommit>>> free = new HashMap<>();   // faqat yoziladigan kunlar o'qiladi (butun davr ~100 sahifa)
        int i = 0;
        for (Want w : want) {
            if (r.stopped()) return c;
            r.progress = (++i) + "/" + want.size();
            AdeskLink l = L.get(w.key());
            try {
                Long ctr = sync.contractorFor(r, w.agentType(), w.agentId(), w.orgId(), true);
                if (ctr == null) throw new IllegalStateException("kontragent aniqlanmadi");
                Map<String, String> p = new LinkedHashMap<>();
                p.put("amount", AdeskSyncService.som(Math.abs(w.signed())).toPlainString());
                p.put("type", w.signed() < 0 ? "out" : "in");
                p.put("date", w.date().toString());
                p.put("contractor", String.valueOf(ctr));
                p.put("legal_entity", String.valueOf(legalEntity(r, w.orgId())));
                p.put("currency", cfg.currency());
                p.put("description", AdeskClient.cut(w.description(), 510));
                String hash = AdeskSyncService.sha(p.toString());
                boolean had = AdeskSyncService.linked(l);
                if (had && hash.equals(l.getHash()) && !ERROR.equals(l.getStatus())) { c[3]++; continue; }
                if (!free.containsKey(w.date())) {
                    try { free.put(w.date(), unlinked(L, w.date())); }
                    catch (AdeskException e) { if (e.fatal) throw e; r.note("Adesk majburiyatlari o'qilmadi, qarzlar yozilmadi: " + e.getMessage()); return c; }
                    catch (RuntimeException e) { r.note("Adesk majburiyatlari o'qilmadi, qarzlar yozilmadi: " + e.getMessage()); return c; }
                }
                Deque<AdCommit> same = free.get(w.date()).get(key(ctr, w.signed() < 0 ? 2 : 1, Math.abs(w.signed()), w.date(), p.get("description")));
                Long old = had ? l.getAdeskId() : null;
                // avval yangisi: Adesk rad etsa eskisi joyida qoladi. Uzilib qolgan yurish yozgani bo'lsa — nusxa yaratilmaydi
                long id = same != null && !same.isEmpty() ? same.poll().id() : ad.createCommitment(p);
                if (id <= 0) throw new IllegalStateException("Adesk javobida id yo'q");
                long was = had && l.getSumTiyin() != null ? l.getSumTiyin() : 0;
                l = save(r, w, id, hash, OK, null);
                if (w.date().isBefore(cfg.start())) r.capital("Qarz yozuvi №" + w.number(), was - w.signed());   // «out» (signed < 0) aktivni oshiradi
                if (old != null && old != id && !drop(old))
                    r.note("Adesk'da eski qarz yozuvi #" + old + " o'chirilmadi (" + w.number() + ") — qo'lda o'chiring");
                c[old == null ? 0 : 1]++;
                c[3]++;
                r.inc(old == null ? "db.created" : "db.updated");
            } catch (AdeskException e) {
                if (e.fatal) throw e;
                fail(r, w, l, e.getMessage()); c[2]++;
            } catch (MsAuthException e) {
                if (!e.forbidden()) throw e;
                fail(r, w, l, e.getMessage()); c[2]++;
            } catch (RuntimeException e) {
                fail(r, w, l, String.valueOf(e.getMessage())); c[2]++;
            }
        }
        return c;
    }

    /** MoySklad'da yo'q bo'lib qolganlari. Ko'p bo'lsa (chala o'qilgan ro'yxat) — hech biri o'chirilmaydi. */
    private int dropMissing(AdeskRun r, String prefix, List<Want> want) {
        Set<String> keep = new HashSet<>();
        want.forEach(w -> keep.add(w.key()));
        List<AdeskLink> rm = new ArrayList<>();
        long all = 0;
        for (AdeskLink l : sync.links(r, DEBT).values()) {
            if (!l.getMsKey().startsWith(prefix) || !AdeskSyncService.linked(l)) continue;
            all++;
            if (!keep.contains(l.getMsKey())) rm.add(l);
        }
        if (rm.size() > 5 && rm.size() * 10L > all) {
            r.note("Qarz yozuvlarini o'chirish to'xtatildi: " + rm.size() + " / " + all + " ta — MoySklad ro'yxati chala o'qilgan bo'lishi mumkin");
            return 0;
        }
        int n = 0;
        for (AdeskLink l : rm) if (remove(r, l)) { n++; r.inc("db.removed"); }
        return n;
    }

    private boolean remove(AdeskRun r, AdeskLink l) {
        boolean ok = drop(l.getAdeskId());
        if (ok && l.getSumTiyin() != null && (l.getDocDate() == null || l.getDocDate().isBefore(cfg.start()))) r.capital("Qarz yozuvi №" + l.getName() + " olib tashlandi", l.getSumTiyin());
        l.setStatus(ok ? DELETED : ERROR);
        l.setError(ok ? null : "Adesk'dan qarz yozuvi o'chirilmadi");
        l.setUpdatedAt(Instant.now());
        repo.save(l);
        return ok;
    }

    private boolean drop(long id) {
        try { ad.removeCommitment(id); return true; }
        catch (AdeskException e) {
            if (e.fatal) throw e;
            if (AdeskSyncService.notFound(e.getMessage())) return true;
            log.warn("Adesk qarz yozuvi {} o'chirilmadi: {}", id, e.getMessage());
            return false;
        }
    }

    private Map<String, Deque<AdCommit>> unlinked(Map<String, AdeskLink> L, LocalDate day) {
        Set<Long> used = new HashSet<>();
        L.values().stream().filter(AdeskSyncService::linked).forEach(l -> used.add(l.getAdeskId()));
        Map<String, Deque<AdCommit>> m = new HashMap<>();
        for (AdCommit x : ad.commitments(day, day))
            if (!used.contains(x.id()))
                m.computeIfAbsent(key(x.contractorId(), x.type(), AdeskSyncService.tiyin(x.amount()), x.date(), x.description()), k -> new ArrayDeque<>()).add(x);
        return m;
    }

    private static String key(Long ctr, int type, long tiyin, LocalDate date, String desc) {
        return ctr + "|" + type + "|" + tiyin + "|" + date + "|" + (desc == null ? "" : desc.trim());
    }

    private void fail(AdeskRun r, Want w, AdeskLink l, String msg) {
        save(r, w, l == null ? null : l.getAdeskId(), l == null ? null : l.getHash(), ERROR, msg);
        r.inc("db.error");
    }

    private AdeskLink save(AdeskRun r, Want w, Long id, String hash, String status, String error) {
        Map<String, AdeskLink> L = sync.links(r, DEBT);
        AdeskLink l = L.get(w.key());
        if (l == null) l = AdeskLink.builder().kind(DEBT).msKey(w.key()).build();
        l.setAdeskId(id); l.setHash(hash); l.setStatus(status); l.setError(error);
        l.setName(AdeskClient.cut(w.number(), 300)); l.setMsType(w.key().startsWith(OPEN) ? "opening" : "counterpartyadjustment");
        l.setDocDate(w.date()); l.setMsCat(w.date().isBefore(cfg.start()) ? null : AdeskLevelService.OWN); l.setSumTiyin(w.signed()); l.setUpdatedAt(Instant.now());
        l = repo.save(l);
        L.put(w.key(), l);
        return l;
    }

    static String txt(long tiyin) { return (tiyin < 0 ? "−" : "") + uz.kassa.bot.TextUtil.fmtTiyin(Math.abs(tiyin)); }
}
