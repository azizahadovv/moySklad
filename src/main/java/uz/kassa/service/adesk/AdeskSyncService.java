package uz.kassa.service.adesk;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import uz.kassa.domain.AdeskLink;
import uz.kassa.repo.AdeskLinkRepo;
import uz.kassa.service.adesk.AdeskClient.*;
import uz.kassa.service.adesk.AdeskHttp.AdeskException;
import uz.kassa.service.adesk.AdeskMsReader.*;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.*;

import static uz.kassa.domain.AdeskLink.*;

/**
 * 📒 MoySklad → Adesk sinxroni (docs/ADESK.md §3–§4). Bosqichlar tartibi qat'iy:
 * yuridik shaxslar → hisoblar (boshlang'ich qoldiq bilan) → statyalar → kontragentlar → tovar/xizmatlar
 * (boshlang'ich partiya bilan) → pul hujjatlari (operatsiyalar) → otgruzka/priyomka/vozvratlar (majburiyatlar).
 *
 * Har obyekt yaratilishi bilan {@code adesk_link} ga yoziladi — yurish to'xtasa (restart, limit) keyingisi
 * qolgan joyidan davom etadi, dublikat yaratilmaydi. To'liq yurish (full) qo'shimcha ravishda MoySklad'da
 * o'chirilgan/davrdan chiqqan hujjatlarni Adesk'dan oladi, Adesk'da o'zgartirilgan/o'chirilganlarini qayta
 * tiklaydi (MoySklad — asosiy manba) va Adesk'da qo'lda kiritilganlarini {@link AdeskReverseService} ga beradi.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class AdeskSyncService {

    private final AdeskConfig cfg;
    private final AdeskClient ad;
    private final AdeskMsReader msr;
    private final AdeskLinkRepo repo;
    private final AdeskReverseService reverse;

    private static final int BATCH = 50;
    private static final long OVERLAP_MIN = 15;
    private static final String OTHER_EXPENSE = "Прочие расходы";
    private static final JsonNodeFactory JN = JsonNodeFactory.instance;

    /** Barcha bosqichlar. Fatal Adesk xatosi (token/obuna) — {@link AdeskException} tashqariga chiqadi. */
    public void run(AdeskRun r) {
        if (fenced(r)) return;
        r.stage = "ma'lumotnomalar";
        r.currencies = msr.currencies();
        r.orgs = msr.orgs();
        r.expenseItems = msr.expenseItems();
        r.employees = msr.employees();
        String conflict = existingConflict(r);
        if (conflict != null) { r.fatal = conflict; r.stage = "to'xtadi"; return; }
        if (r.full) snapshot(r);
        r.projectId = resolveProject(r);
        step(r, "yuridik shaxslar", () -> orgs(r));
        step(r, "hisoblar", () -> accounts(r));
        step(r, "statyalar", () -> categories(r));
        step(r, "kontragentlar", () -> contractors(r));
        step(r, "tovar va xizmatlar", () -> products(r));
        step(r, "pul hujjatlari", () -> money(r));
        step(r, "otgruzka va priyomkalar", () -> commitments(r));
        r.stage = r.stopped() ? "to'xtatildi" : "tugadi";
        r.progress = "";
    }

    /** 🤖 MCP: qayta yuboriladigan MoySklad hujjati. */
    public record DocRef(String entity, String id) {}

    /**
     * 🤖 MCP «resync» (spec §7): faqat tanlangan hujjatlar. Oddiy inkremental bosqichlar (hisob, statya, kontragent, tovar —
     * kursor bilan, arzon) yuradi, pul va tovar hujjatlari esa id bo'yicha o'qiladi va majburan qayta yuboriladi:
     * Adesk'da yozuvi o'chgan bo'lsa — qayta yaratiladi, bor bo'lsa — yangilanadi (otgruzka — yangisi, keyin eskisi o'chadi).
     */
    public void resync(AdeskRun r, List<DocRef> refs) {
        Map<String, String> only = new LinkedHashMap<>();
        refs.forEach(x -> only.put(x.id(), x.entity()));
        r.only = only;
        run(r);
    }

    private void step(AdeskRun r, String name, Runnable body) {
        if (r.stopped()) return;
        r.stage = name;
        r.progress = "";
        body.run();
    }

    /* ==================== 0a. ikkinchi nusxa himoyasi ==================== */

    /** Bazadagi bog'lanish Adesk'dagidan shuncha kam bo'lsa — baza eskirgan: 100 ta yoki 3% dan katta farq. */
    private static final int FENCE_MIN = 100;

    /**
     * 2026-10-27: kompyuterdagi bot nusxasi (bazasi 09.10 da to'xtagan, token haqiqiy) ishga tushib, Adesk'da 1 475 ta otgruzka/priyomkani
     * qayta yaratdi. Har nusxaning adesk_link'i alohida, shu sabab u server yozganini ko'rmaydi. Eskirgan baza Adesk operatsiyalari soni
     * bilan bitta so'rovda aniqlanadi: operatsiyalar importedId bilan yoziladi, sog'lom bazada deyarli hammasi bog'langan.
     * null — davom etish mumkin; matn — to'xtash sababi.
     */
    public String staleInstance() {
        if (cfg.fenceOff()) return null;
        long total = ad.countTransactions(cfg.start(), cfg.today());
        if (total <= 0) return null;
        long linked = repo.countByKindAndStatus(MONEY, OK);
        if (total - linked <= Math.max(FENCE_MIN, total * 3 / 100)) return null;
        return "Bu nusxaning bazasi Adesk'dan orqada: Adesk'da " + total + " ta operatsiya, bog'langani " + linked + " ta. "
                + "Boshqa bot nusxasi ishlayotgan bo'lishi mumkin, shuning uchun Adesk'ka hech narsa yozilmadi. "
                + "Baza qonuniy tiklangan bo'lsa: 📒 Adesk → ⚙️ Sozlamalar → 🛡 Nusxa himoyasi";
    }

    /** Eskirgan bazada yurish hech narsaga tegmay to'xtaydi. */
    private boolean fenced(AdeskRun r) {
        String why = staleInstance();
        if (why == null) return false;
        r.fatal = why;
        r.staleDb = true;
        r.stage = "to'xtadi";
        log.warn("Adesk: {}", why);
        return true;
    }

    /* ==================== 0. birinchi ulanish himoyasi ==================== */

    /**
     * Birinchi yurishdan oldin (hali bitta ham hisob bog'lanmagan va bog'lash tasdiqlanmagan): Adesk'da MoySklad
     * nomlariga mos kelmaydigan hisob bo'lsa — to'xtash. Aks holda bot ularning yoniga MoySklad'dagi 49 hisobni
     * yaratib dublikat qiladi (2026-10-05: haqiqiy Adesk'da qo'lda ochilgan 25 hisob topildi). Yo'l — SuperAdmin
     * «🔗 Hisoblarni bog'lash» ekranida har MoySklad hisobini Adesk hisobiga bog'lab tasdiqlaydi ({@link AdeskAccountMapper}).
     * null — davom etish mumkin; matn — to'xtash sababi.
     */
    String existingConflict(AdeskRun r) {
        if (cfg.accountsConfirmed()) return null;
        Set<Long> linkedIds = usedIds(links(r, ACCOUNT));   // bot o'zi yaratgan/bog'lagan hisoblar — begona emas
        List<AdAccount> ads = ad.bankAccounts().stream().filter(a -> !"closed".equalsIgnoreCase(a.status()) && !linkedIds.contains(a.id())).toList();
        if (ads.isEmpty()) return null;
        Map<String, MsOrg> orgById = new HashMap<>();
        for (MsOrg o : r.orgs) orgById.put(o.id(), o);
        List<MsAccount> accs = msr.accounts(r.orgs);
        Map<String, Integer> nameCnt = new HashMap<>();
        for (MsAccount a : accs) if (a.accountId() != null) nameCnt.merge(norm(a.rawName()), 1, Integer::sum);
        Set<String> names = new HashSet<>();
        for (MsAccount a : accs) { names.add(norm(accountName(a, orgById.get(a.orgId()), nameCnt))); names.add(norm(a.rawName())); }
        List<String> foreign = ads.stream().filter(a -> !names.contains(norm(a.name()))).map(AdAccount::name).toList();
        if (foreign.isEmpty()) return null;
        r.note("Adesk hisoblari: " + String.join(", ", foreign.stream().limit(12).toList()) + (foreign.size() > 12 ? " …" : ""));
        return "Adesk'da oldindan " + foreign.size() + " ta hisob bor, ular MoySklad nomlariga mos kelmadi. "
                + "Dublikat bo'lmasligi uchun hech narsa yuborilmadi. Avval ularni bog'lang: 📒 Adesk → 🔗 Hisoblarni bog'lash";
    }

    /* ==================== 1. yuridik shaxslar ==================== */

    /** Yuridik shaxs Adesk'da yaratilmay asosiy yuridik shaxsga biriktirilgan bog'lanish belgisi (hash). */
    static final String LE_FALLBACK = "fallback";

    /** «Asosiy» proyekt id'si (nom bo'yicha); topilmasa — eslatma va proyektsiz. */
    private Long resolveProject(AdeskRun r) {
        String name = cfg.project();
        if (name == null || name.equals("-")) return null;
        try {
            for (AdeskClient.AdProject p : ad.projects()) if (norm(p.name()).equals(norm(name))) return p.id();
        } catch (AdeskException e) { if (e.fatal) throw e; }
        r.note("Adesk'da «" + name + "» proyekti topilmadi — operatsiyalar proyektsiz yoziladi");
        return null;
    }

    /** Bitta yuridik shaxs rejimi: hamma firma asosiy (001) yuridik shaxs ostida; qolgan Adesk yuridik shaxslariga tegilmaydi. */
    private void orgsSingle(AdeskRun r, List<AdLegal> les, Map<Long, AdLegal> byId, Map<String, AdeskLink> L) {
        MsOrg main = r.orgs.stream().filter(o -> o.name().startsWith("001")).findFirst().orElse(r.orgs.isEmpty() ? null : r.orgs.get(0));
        if (main == null) return;
        AdeskLink ml = L.get(main.id());
        Long mainLe = linked(ml) && byId.containsKey(ml.getAdeskId()) && !LE_FALLBACK.equals(ml.getHash()) ? ml.getAdeskId() : null;
        if (mainLe == null) {
            AdLegal m = les.stream().filter(x -> leMatches(x, main)).findFirst().orElse(null);
            try {
                if (m == null) { m = ad.createLegalEntity(main.name(), main.legalTitle(), main.inn()); r.inc("le.created"); }
                mainLe = m.id();
            } catch (AdeskException e) {
                if (e.fatal) throw e;
                err(r, ORG, main.id(), main.name(), e.getMessage());
                return;
            }
        }
        for (MsOrg o : r.orgs) {
            r.orgLe.put(o.id(), mainLe);
            AdeskLink l = L.get(o.id());
            String h = o.id().equals(main.id()) ? null : LE_FALLBACK;
            if (!linked(l) || !mainLe.equals(l.getAdeskId()) || !Objects.equals(h, l.getHash())) ok(r, ORG, o.id(), mainLe, o.name(), h);
        }
        r.stockLe = mainLe;
    }

    void orgs(AdeskRun r) {
        List<AdLegal> les = ad.legalEntities();
        Map<Long, AdLegal> byId = new HashMap<>();
        les.forEach(x -> byId.put(x.id(), x));
        Map<String, AdeskLink> L = links(r, ORG);
        if (cfg.singleLe()) { orgsSingle(r, les, byId, L); return; }
        Set<Long> used = usedIds(L);
        // asosiy (001) tashkilot birinchi — boshqa firmalar zarurat bo'lsa uning yuridik shaxsiga biriktiriladi
        List<MsOrg> ordered = new ArrayList<>(r.orgs);
        ordered.sort(Comparator.comparing((MsOrg o) -> !o.name().startsWith("001")));
        boolean noted = false;
        for (MsOrg o : ordered) {
            AdeskLink l = L.get(o.id());
            boolean fb = l != null && LE_FALLBACK.equals(l.getHash()) && linked(l);
            if (linked(l) && byId.containsKey(l.getAdeskId()) && !(fb && r.full)) { r.orgLe.put(o.id(), l.getAdeskId()); continue; }
            AdLegal m = fb ? null : les.stream().filter(x -> !used.contains(x.id()) && leMatches(x, o)).findFirst().orElse(null);
            try {
                if (m == null) { m = ad.createLegalEntity(o.name(), o.legalTitle(), o.inn()); r.inc("le.created"); }
                else r.inc("le.linked");
                used.add(m.id());
                ok(r, ORG, o.id(), m.id(), o.name(), null);
                r.orgLe.put(o.id(), m.id());
            } catch (AdeskException e) {
                if (e.fatal) throw e;
                // Adesk tarifi yuridik shaxslar sonini cheklaydi («Бизнес» — 3 ta; 2026-10-06 haqiqiy akkauntda 4-chisi
                // yaratilmadi va 11 firmaning hisob/operatsiyalari o'tmay qoldi). Firma asosiy yuridik shaxsga
                // biriktiriladi (user Adesk'ni o'zi ham shunday — hamma hisob bitta yuridik shaxsda — ochgan edi);
                // har to'liq sinxronda alohida yaratish qayta uriniladi (tarif oshirilsa firma o'z yuridik shaxsiga ko'chadi).
                if (fb) { r.orgLe.put(o.id(), l.getAdeskId()); continue; }
                Long def = mainLe(r, les);
                if (def == null) { err(r, ORG, o.id(), o.name(), e.getMessage()); continue; }
                ok(r, ORG, o.id(), def, o.name(), LE_FALLBACK);
                r.orgLe.put(o.id(), def);
                r.inc("le.fallback");
                if (!noted) {
                    String dn = byId.containsKey(def) ? byId.get(def).name() : String.valueOf(def);
                    r.note("Adesk yangi yuridik shaxs qo'shmadi (" + e.getMessage() + ") — bunday firmalar «" + dn + "» ga biriktirildi");
                    noted = true;
                }
            }
        }
        String want = cfg.stockOrg();
        String pick = r.orgLe.containsKey(want) ? want : r.orgs.stream().filter(o -> o.name().startsWith("001"))
                .map(MsOrg::id).filter(r.orgLe::containsKey).findFirst()
                .orElse(r.orgs.stream().map(MsOrg::id).filter(r.orgLe::containsKey).findFirst().orElse(null));
        r.stockLe = pick == null ? null : r.orgLe.get(pick);
    }

    /** Asosiy yuridik shaxs: 001 tashkilotiniki, bo'lmasa Adesk'dagi birinchisi. */
    private static Long mainLe(AdeskRun r, List<AdLegal> les) {
        for (MsOrg o : r.orgs) if (o.name().startsWith("001") && r.orgLe.containsKey(o.id())) return r.orgLe.get(o.id());
        return les.isEmpty() ? null : les.get(0).id();
    }

    /**
     * Adesk yuridik shaxsi MoySklad tashkilotigami: INN teng, yoki nom teng (to'liq/qisqa), yoki Adesk nomi MoySklad
     * nomi ichida bor («New Star Bukhara» ⊂ «001 NSB New Star Bukhara МЧЖ 302037932»; kamida 8 belgi — tasodifiy moslik bo'lmasin).
     */
    static boolean leMatches(AdLegal x, MsOrg o) {
        if (!digits(o.inn()).isEmpty() && digits(o.inn()).equals(digits(x.inn()))) return true;
        String n = norm(x.name());
        if (n.isEmpty()) return false;
        return n.equals(norm(o.name())) || n.equals(norm(o.shortName())) || (n.length() >= 8 && norm(o.name()).contains(n));
    }

    /* ==================== 2. hisoblar ==================== */

    void accounts(AdeskRun r) {
        List<MsAccount> accs = msr.accounts(r.orgs);
        Map<String, MsOrg> orgById = new HashMap<>();
        r.orgs.forEach(o -> orgById.put(o.id(), o));
        Map<String, Integer> nameCnt = new HashMap<>();
        for (MsAccount a : accs) if (!a.cash() || a.accountId() != null) nameCnt.merge(norm(a.rawName()), 1, Integer::sum);
        List<AdAccount> ads = ad.bankAccounts();
        Map<Long, AdAccount> byId = new HashMap<>();
        ads.forEach(x -> byId.put(x.id(), x));
        Map<String, AdeskLink> L = links(r, ACCOUNT);
        Set<Long> used = usedIds(L);
        Map<String, Long> opening = null;
        LocalDate od = cfg.openingDate();
        Set<String> off = cfg.offAccounts();

        for (MsAccount a : accs) {
            if (r.stopped()) return;
            if (off.contains(a.key())) continue;   // 🚫 uzilgan hisob: Adesk'ka o'tmaydi
            MsOrg org = orgById.get(a.orgId());
            String name = accountName(a, org, nameCnt);
            int type = a.cash() ? 1 : 2;
            Long le = r.orgLe.get(a.orgId());
            if (le == null) { err(r, ACCOUNT, a.key(), name, "yuridik shaxs Adesk'da yo'q"); continue; }
            AdeskLink l = L.get(a.key());
            AdAccount cur = linked(l) ? byId.get(l.getAdeskId()) : null;
            try {
                if (cur == null) {
                    if (opening == null) opening = openings(r);
                    long want = opening.getOrDefault(a.key(), 0L);
                    AdAccount m = ads.stream().filter(x -> !used.contains(x.id()) && (norm(x.name()).equals(norm(name))
                            || (norm(x.name()).equals(norm(a.rawName())) && Objects.equals(x.legalEntityId(), le)))).findFirst().orElse(null);
                    if (m == null) {
                        m = ad.createBankAccount(name, cfg.currency(), le, type, a.number(), a.bankName(), som(want), od);
                        r.inc("acc.created");
                    } else {
                        r.inc("acc.linked");
                        if (tiyin(m.initialAmount()) != want || !od.equals(m.initialDate())) {
                            ad.updateBankAccount(m.id(), m.name(), le, type, som(want), od);
                            r.inc("acc.opening");
                        }
                    }
                    used.add(m.id());
                    AdeskLink s = ok(r, ACCOUNT, a.key(), m.id(), name, String.valueOf(want));
                    s.setAccountKey(a.key());
                    repo.save(s);
                    cur = m;
                } else {
                    // Bog'langan hisob: nomi MoySklad nomiga, yuridik shaxsi tashkilotiga moslanadi (user qarori 2026-10-05),
                    // to'liq yurishda boshlang'ich qoldiq tekshiriladi. Turi (naqd/bank) Adesk'dagicha qoladi.
                    boolean rename = !norm(cur.name()).equals(norm(name)) || (cur.legalEntityId() != null && !cur.legalEntityId().equals(le));
                    if (rename || r.full) {
                        if (opening == null) opening = openings(r);
                        long want = opening.getOrDefault(a.key(), 0L);
                        boolean openDiff = tiyin(cur.initialAmount()) != want || !od.equals(cur.initialDate());
                        if (rename || openDiff) {
                            ad.updateBankAccount(cur.id(), name, le, adType(cur, type), som(want), od);
                            if (rename) { r.inc("acc.renamed"); r.note("Hisob: «" + cur.name() + "» → «" + name + "»"); }
                            if (openDiff) r.inc("acc.opening");
                            l.setHash(String.valueOf(want));
                            l.setName(name);
                            save(r, l);
                        }
                    }
                }
                r.account.put(a.key(), cur.id());
                r.accountByAd.put(cur.id(), a.key());
            } catch (AdeskException e) {
                if (e.fatal) throw e;
                err(r, ACCOUNT, a.key(), name, e.getMessage());
            }
        }
    }

    /** Adesk hisobining joriy turi: 1 — naqd, 2 — bank («Cash»/«Bank» yoki «1»/«2» keladi); bo'lmasa MoySklad'dagi. */
    static int adType(AdAccount a, int fallback) {
        String t = a.type() == null ? "" : a.type().trim();
        if (t.equalsIgnoreCase("cash") || t.equals("1")) return 1;
        if (t.equalsIgnoreCase("bank") || t.equals("2")) return 2;
        return fallback;
    }

    /** Hisob nomi: MoySklad'dagi nom; bir necha tashkilotda takrorlansa (masalan «р/с») — « · <tashkilot>». */
    static String accountName(MsAccount a, MsOrg org, Map<String, Integer> nameCnt) {
        String sh = org == null ? "" : org.shortName();
        if (a.accountId() == null) return "Касса · " + sh;
        boolean dup = nameCnt.getOrDefault(norm(a.rawName()), 0) > 1;
        return dup ? a.rawName() + " · " + sh : a.rawName();
    }

    /** Davr boshidagi qoldiq har hisob uchun: joriy qoldiq − (davr boshidan bugungacha harakat). TIYIN. */
    private Map<String, Long> openings(AdeskRun r) {
        if (r.balances == null || r.allMoney == null) snapshot(r);
        Map<String, Long> out = new HashMap<>(r.balances);
        for (MsMoneyDoc d : r.allMoney) if (d.applicable()) out.merge(d.accountKey(), -d.signedTiyin(), Long::sum);
        return out;
    }

    /** Qoldiq va hujjatlarni bir suratda o'qish (oradagi yangi hujjat boshlang'ich qoldiqni siljitmasin). */
    private void snapshot(AdeskRun r) {
        AdeskMsReader.MoneySnap s = msr.moneySnapshot(cfg.start(), cfg.today(), r.currencies);
        r.allMoney = s.docs();
        r.balances = s.balances();
        if (!s.stable()) r.note("MoySklad'da pul harakati to'xtamadi — boshlang'ich qoldiq keyingi to'liq sinxronda qayta tekshiriladi");
    }

    /* ==================== 3. statyalar ==================== */

    void categories(AdeskRun r) {
        List<AdCategory> cats = ad.categories();
        Map<Long, AdCategory> byId = new HashMap<>();
        cats.forEach(c -> byId.put(c.id(), c));
        Map<String, AdeskLink> L = links(r, CATEGORY);
        Set<String> outNames = new LinkedHashSet<>(r.expenseItems.values());
        outNames.add(OTHER_EXPENSE);
        outNames.add(cfg.catTransfer());
        for (String n : outNames) category(r, 2, n, cats, byId, L);
        category(r, 1, cfg.catIncome(), cats, byId, L);
        category(r, 1, cfg.catTransfer(), cats, byId, L);
    }

    private Long category(AdeskRun r, int type, String name, List<AdCategory> cats, Map<Long, AdCategory> byId, Map<String, AdeskLink> L) {
        String key = (type == 1 ? "in:" : "out:") + name;
        Map<String, Long> target = type == 1 ? r.catIn : r.catOut;
        AdeskLink l = L.get(key);
        if (linked(l) && (byId == null || byId.containsKey(l.getAdeskId()))) { target.put(name, l.getAdeskId()); return l.getAdeskId(); }
        try {
            AdCategory m = cats == null ? null : cats.stream()
                    .filter(c -> c.type() == type && norm(c.name()).equals(norm(name)))
                    .min(Comparator.comparing(AdCategory::archived)).orElse(null);
            boolean owner = norm(name).equals(norm(cfg.catTransfer()));
            if (m == null) { m = ad.createCategory(name, type, owner ? 3 : kindOf(name), owner); r.inc("cat.created"); }
            else r.inc("cat.linked");
            ok(r, CATEGORY, key, m.id(), name, null);
            target.put(name, m.id());
            return m.id();
        } catch (AdeskException e) {
            if (e.fatal) throw e;
            err(r, CATEGORY, key, name, e.getMessage());
            return null;
        }
    }

    /** Statya turi (Adesk «вид деятельности»): 2 — investitsion, 3 — moliyaviy, 1 — operatsion. */
    static int kindOf(String name) {
        String n = name.toLowerCase();
        if (n.contains("основных средств") || n.contains("нма")) return 2;
        if (n.contains("кредит") || n.contains("займ") || n.contains("дивиденд") || n.contains("вывод прибыли")) return 3;
        return 1;
    }

    /* ==================== 4. kontragentlar ==================== */

    void contractors(AdeskRun r) {
        Map<String, AdeskLink> L = links(r, CONTRACTOR);
        LocalDateTime cur = cursor("contractor");
        boolean all = r.full || cur == null || L.isEmpty();
        List<MsCounterparty> cps = msr.counterparties(all ? null : cur.minusMinutes(OVERLAP_MIN));
        Map<String, Deque<Long>> byName = null;
        if (all) {
            Set<Long> used = new HashSet<>(usedIds(L));
            used.addAll(usedIds(links(r, EMPLOYEE)));
            used.addAll(usedIds(links(r, ORGC)));
            byName = new HashMap<>();
            for (AdContractor c : ad.contractors())
                if (!used.contains(c.id())) byName.computeIfAbsent(norm(c.name()), k -> new ArrayDeque<>()).add(c.id());
        }
        int i = 0;
        for (MsCounterparty cp : cps) {
            if (r.stopped()) return;
            r.progress = (++i) + "/" + cps.size();
            String hash = sha(cp.name(), cp.phone(), cp.email(), cp.inn(), cp.code());
            AdeskLink l = L.get(cp.id());
            try {
                if (linked(l)) {
                    if (!hash.equals(l.getHash()) || ERROR.equals(l.getStatus())) {
                        ad.updateContractor(l.getAdeskId(), cp.name(), cp.phone(), cp.email(), cpDesc(cp));
                        l.setHash(hash); l.setName(cut(cp.name())); l.setStatus(OK); l.setError(null);
                        save(r, l);
                        r.inc("ct.updated");
                    }
                    continue;
                }
                Deque<Long> q = byName == null ? null : byName.get(norm(cp.name()));
                Long id = q == null ? null : q.poll();
                if (id == null) { id = ad.createContractor(cp.name(), cp.phone(), cp.email(), cpDesc(cp)).id(); r.inc("ct.created"); }
                else r.inc("ct.linked");
                ok(r, CONTRACTOR, cp.id(), id, cp.name(), hash);
            } catch (AdeskException e) {
                if (e.fatal) throw e;
                err(r, CONTRACTOR, cp.id(), cp.name(), e.getMessage());
                r.inc("ct.error");
            }
        }
        if (!r.stopped()) setCursor("contractor", r.startedAt);
    }

    private static String cpDesc(MsCounterparty cp) {
        StringBuilder sb = new StringBuilder("MoySklad");
        if (!cp.inn().isBlank()) sb.append(" · ИНН ").append(cp.inn());
        if (!cp.code().isBlank()) sb.append(" · код ").append(cp.code());
        if (!cp.address().isBlank()) sb.append(" · манзил: ").append(cp.address());
        if (!cp.comment().isBlank()) sb.append(" · ").append(cp.comment().replaceAll("\s+", " "));
        return AdeskClient.cut(sb.toString(), 510);
    }

    /**
     * Hujjat agenti → Adesk kontragenti (kerak bo'lsa yaratiladi). null — kontragent yo'q:
     * agent hujjat egasi bo'lgan tashkilotning o'zi (MoySklad'da «kontragentsiz» chiqim shunday yoziladi).
     */
    Long contractorFor(AdeskRun r, String agentType, String agentId, String docOrgId) {
        return contractorFor(r, agentType, agentId, docOrgId, false);
    }

    /** allowSelf — agent hujjat egasining o'zi bo'lsa ham kontragent yaratiladi (majburiyat kontragentsiz bo'lmaydi). */
    Long contractorFor(AdeskRun r, String agentType, String agentId, String docOrgId, boolean allowSelf) {
        if (agentId == null || agentId.isBlank()) return null;
        switch (agentType) {
            case "counterparty" -> {
                AdeskLink l = links(r, CONTRACTOR).get(agentId);
                if (linked(l)) return l.getAdeskId();
                MsCounterparty cp = msr.counterparty(agentId);
                if (cp == null) throw new IllegalStateException("kontragent MoySklad'da topilmadi");
                long id = ad.createContractor(cp.name(), cp.phone(), cp.email(), cpDesc(cp)).id();
                ok(r, CONTRACTOR, cp.id(), id, cp.name(), sha(cp.name(), cp.phone(), cp.email(), cp.inn(), cp.code()));
                r.inc("ct.created");
                return id;
            }
            case "employee" -> {
                AdeskLink l = links(r, EMPLOYEE).get(agentId);
                if (linked(l)) return l.getAdeskId();
                String name = r.employees.getOrDefault(agentId, "Ходим");
                long id = ad.createContractor(name, "", "", "MoySklad ходими").id();
                ok(r, EMPLOYEE, agentId, id, name, null);
                r.inc("ct.created");
                return id;
            }
            case "organization" -> {
                if (agentId.equals(docOrgId) && !allowSelf) return null;
                AdeskLink l = links(r, ORGC).get(agentId);
                if (linked(l)) return l.getAdeskId();
                String name = r.orgs.stream().filter(o -> o.id().equals(agentId)).map(MsOrg::name).findFirst().orElse("Ташкилот");
                long id = ad.createContractor(name, "", "", "Ўз юридик шахсимиз (MoySklad)").id();
                ok(r, ORGC, agentId, id, name, null);
                r.inc("ct.created");
                return id;
            }
            default -> { return null; }
        }
    }

    /* ==================== 5. tovar va xizmatlar ==================== */

    /** Bosqich ichida dangasa yuklanadigan narsalar. */
    private static final class ProdCtx {
        List<AdUnit> units;
        Map<String, String> uoms;
        Map<String, MsStock> stock;
        int negative;
    }

    void products(AdeskRun r) {
        Map<String, AdeskLink> L = links(r, PRODUCT);
        LocalDateTime cur = cursor("product");
        boolean all = r.full || cur == null || L.isEmpty();
        List<MsProduct> ps = msr.products(all ? null : cur.minusMinutes(OVERLAP_MIN));
        ProdCtx pc = new ProdCtx();
        Map<String, Deque<Long>> bySku = null, byName = null;
        if (all && ps.stream().anyMatch(p -> !linked(L.get(p.id())))) {
            Set<Long> used = usedIds(L);
            bySku = new HashMap<>();
            byName = new HashMap<>();
            for (AdProduct x : ad.products()) {
                if (used.contains(x.id())) continue;
                if (!x.sku().isBlank()) bySku.computeIfAbsent(norm(x.sku()), k -> new ArrayDeque<>()).add(x.id());
                byName.computeIfAbsent(norm(x.name()), k -> new ArrayDeque<>()).add(x.id());
            }
        }
        int i = 0;
        for (MsProduct p : ps) {
            if (r.stopped()) return;
            r.progress = (++i) + "/" + ps.size();
            String hash = sha(p.type(), p.name(), sku(p), p.uomId());
            AdeskLink l = L.get(p.id());
            try {
                if (linked(l)) {
                    if (!hash.equals(l.getHash()) || ERROR.equals(l.getStatus())) {
                        Map<String, String> u = new LinkedHashMap<>();
                        u.put("name", AdeskClient.cut(p.name(), 250));
                        u.put("sku", AdeskClient.cut(sku(p), 250));
                        ad.updateProduct(l.getAdeskId(), u);
                        l.setHash(hash); l.setName(cut(p.name())); l.setStatus(OK); l.setError(null);
                        save(r, l);
                        r.inc("pr.updated");
                    }
                    continue;
                }
                Long id = null;
                if (bySku != null && !sku(p).isBlank()) { Deque<Long> q = bySku.get(norm(sku(p))); if (q != null) id = q.poll(); }
                if (id == null && byName != null) { Deque<Long> q = byName.get(norm(p.name())); if (q != null) id = q.poll(); }
                if (id != null) {
                    r.inc("pr.linked");
                    if (stockOf(pc, p) != null) { r.inc("pr.batchMissed"); }
                } else id = createProduct(r, pc, p);
                ok(r, PRODUCT, p.id(), id, p.name(), hash);
            } catch (AdeskException e) {
                if (e.fatal) throw e;
                err(r, PRODUCT, p.id(), p.name(), e.getMessage());
                r.inc("pr.error");
            }
        }
        if (pc.negative > 0) r.note("MoySklad'da davr boshida manfiy qoldiqli tovarlar: " + pc.negative + " ta — Adesk'ka boshlang'ich partiyasiz o'tdi");
        if (r.get("pr.batchMissed") > 0) r.note("Adesk'da oldindan bor " + r.get("pr.batchMissed") + " ta tovarga boshlang'ich partiya qo'yilmadi (API faqat yaratishda qabul qiladi)");
        if (!r.stopped()) setCursor("product", r.startedAt);
    }

    private long createProduct(AdeskRun r, ProdCtx pc, MsProduct p) {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("type", p.service() ? "2" : "1");
        m.put("name", AdeskClient.cut(p.name(), 250));
        if (!sku(p).isBlank()) m.put("sku", AdeskClient.cut(sku(p), 250));
        String sup = p.supplierId() == null || p.supplierId().isBlank() ? null
                : Optional.ofNullable(links(r, CONTRACTOR).get(p.supplierId())).map(AdeskLink::getName).orElse(null);
        m.put("description", AdeskClient.cut("MoySklad" + (p.code().isBlank() ? "" : " · код " + p.code())
                + (sup == null ? "" : " · етказиб берувчи: " + sup), 500));
        if (!p.service()) {
            if (pc.units == null) pc.units = ad.units();
            if (pc.uoms == null) pc.uoms = msr.uoms();
            String uom = pc.uoms.getOrDefault(p.uomId(), "Штука");
            if (uom.isBlank()) uom = "Штука";
            final String un = uom;
            AdUnit u = pc.units.stream().filter(x -> norm(x.name()).equals(norm(un)) || norm(x.symbol()).equals(norm(un))
                    || norm(x.symbol()).equals(norm(unitSymbol(un)))).findFirst().orElse(null);
            if (u != null) m.put("unit", String.valueOf(u.id()));
            else { m.put("unit_name", AdeskClient.cut(un, 100)); m.put("unit_symbol", unitSymbol(un)); }
            MsStock st = stockOf(pc, p);
            if (st != null && r.stockLe != null) {
                m.put("with_initial_batch", "true");
                m.put("initial_batch_date", cfg.openingDate().toString());
                m.put("initial_batch_quantity", qty(st.qty()));
                m.put("initial_batch_price", som(st.costTiyin()).toPlainString());
                m.put("initial_batch_currency", cfg.currency());
                m.put("initial_batch_legal_entity", String.valueOf(r.stockLe));
                r.inc("pr.batch");
            }
        }
        long id = ad.createProduct(m).id();
        r.inc("pr.created");
        return id;
    }

    private MsStock stockOf(ProdCtx pc, MsProduct p) {
        if (p.service()) return null;
        if (pc.stock == null) {
            int[] neg = new int[1];
            pc.stock = new HashMap<>();
            for (MsStock s : msr.stockAt(cfg.start(), neg)) pc.stock.put(s.productId(), s);
            pc.negative = neg[0];
        }
        return pc.stock.get(p.id());
    }

    /** Pozitsiyadagi tovar → Adesk id (bog'lanmagan bo'lsa MoySklad'dan o'qib yaratiladi). */
    private Long productFor(AdeskRun r, ProdCtx pc, String type, String id) {
        AdeskLink l = links(r, PRODUCT).get(id);
        if (linked(l)) return l.getAdeskId();
        MsProduct p = msr.product(type, id);
        if (p == null) throw new IllegalStateException("tovar MoySklad'da topilmadi");
        long aid = createProduct(r, pc, p);
        ok(r, PRODUCT, p.id(), aid, p.name(), sha(p.type(), p.name(), sku(p), p.uomId()));
        return aid;
    }

    private static String sku(MsProduct p) { return !p.article().isBlank() ? p.article() : p.code(); }

    static String unitSymbol(String uom) {
        return switch (uom.trim().toLowerCase()) {
            case "штука", "шт" -> "шт";
            case "килограмм", "кг" -> "кг";
            case "грамм", "г" -> "г";
            case "метр", "м" -> "м";
            case "литр", "л" -> "л";
            case "комплект" -> "компл";
            case "упаковка" -> "упак";
            case "пара" -> "пар";
            case "рулон" -> "рул";
            case "метр квадратный", "квадратный метр" -> "м2";
            default -> AdeskClient.cut(uom, 10);
        };
    }

    /* ==================== 6. pul hujjatlari → operatsiyalar ==================== */

    /** Bitta MoySklad hujjati uchun Adesk operatsiyasi (kerakli holat). */
    record TxWant(MsMoneyDoc d, ObjectNode node, String hash, long acc, Long cat, Long ctr, boolean origAd) {
        String importedId() { return "ms:" + d.id(); }
    }

    void money(AdeskRun r) {
        LocalDate from = cfg.start(), to = cfg.effectiveEnd();
        if (to.isBefore(from)) return;
        Map<String, AdeskLink> L = links(r, MONEY);
        LocalDateTime cur = cursor("money");
        boolean only = r.only != null;
        boolean all = !only && (r.full || cur == null || L.isEmpty());
        List<MsMoneyDoc> docs;
        if (only) docs = forcedMoney(r, L);
        else if (all) {
            if (r.allMoney == null) r.allMoney = msr.moneyDocs(from, cfg.today(), null, r.currencies);
            docs = r.allMoney.stream().filter(d -> !d.date().isBefore(from) && !d.date().isAfter(to)).toList();
        } else docs = msr.moneyDocs(from, to, cur.minusMinutes(OVERLAP_MIN), r.currencies);
        Set<String> off = cfg.offAccounts();
        if (!off.isEmpty()) docs = docs.stream().filter(d -> !off.contains(d.accountKey())).toList();
        // Sozlamada yoqilgan bo'lsa (standart o'chiq), to'liq yurishda MoySklad'dagi perevod juftlari (chiqim «Перемещение» + kirim)
        // Adesk'da bitta «Перевод между счетами» bo'ladi; ular quyidagi oddiy oqimda o'tkazib yuboriladi.
        // O'chiq bo'lsa hech narsa o'zgarmaydi; avval aylantirilgan perevodlar ham joyida qoladi (isTr — tegilmaydi).
        Set<String> trSkip = all && cfg.trConvert() ? transfers(r, L, docs) : Set.of();

        Map<String, TxWant> wants = new LinkedHashMap<>();
        List<TxWant> create = new ArrayList<>(), update = new ArrayList<>();
        List<AdeskLink> remove = new ArrayList<>();
        List<MsMoneyDoc> restored = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        int i = 0;
        for (MsMoneyDoc d : docs) {
            if (r.stopped()) return;
            r.progress = "tayyorlanmoqda " + (++i) + "/" + docs.size();
            seen.add(d.id());
            AdeskLink l = L.get(d.id());
            if (trSkip.contains(d.id()) || isTr(l) && linked(l)) continue;   // Adesk perevodi legi — transfers() boshqaradi (inkrementalda tegilmaydi)
            if (!d.applicable() || d.sumTiyin() <= 0) {
                if (linked(l)) remove.add(l);
                else if (l != null && ERROR.equals(l.getStatus())) { l.setStatus(SKIP); save(r, l); }   // xatoli edi, endi o'tkazilmagan — ro'yxatdan chiqadi
                continue;
            }
            // MoySklad hujjati Adesk'dan yozilgan («[Adesk #N] …» izohi): Adesk'da qayta YARATILMAYDI, bog'lanishi N ga tiklanadi.
            // 2026-10-09: 02625/04496 Adesk'ka qaytib nusxa bo'lib tushgan edi (144232163/64) — perevod ikki marta ko'ringan.
            Long fromAd = adeskOrigin(d);
            if (fromAd != null) {
                // Adesk'da o'chirilgani uchun bot korzinaga o'tkazgan hujjat MoySklad'da tiklangan (2026-11-09: N ga qayta bog'lanib,
                // syncEdits uni 10 daqiqada yana korzinaga tashlardi) — Adesk'da qayta yaratiladi
                if (l != null && FROM_AD.equals(l.getOrigin()) && DELETED.equals(l.getStatus()) && fromAd.equals(l.getAdeskId())) {
                    restored.add(d);
                    continue;
                }
                if (l == null || !fromAd.equals(l.getAdeskId()) || !FROM_AD.equals(l.getOrigin()) || !OK.equals(l.getStatus())) {
                    if (l == null) l = AdeskLink.builder().kind(MONEY).msKey(d.id()).build();
                    l.setAdeskId(fromAd); l.setOrigin(FROM_AD); l.setStatus(OK); l.setError(null); l.setName("Adesk #" + fromAd);
                    l.setMsType(d.entity()); l.setDocDate(d.date()); l.setSumTiyin(d.signedTiyin()); l.setAccountKey(d.accountKey());
                    save(r, l);
                    r.inc("tx.adLinked");
                }
                continue;
            }
            // Adesk'da kiritilib MoySklad'ga yozilgan hujjat (origin AD): Adesk — manba, qayta yangilanmaydi
            // (perevod legi Adesk'da «Нельзя редактировать операцию, являющуюся частичкой перевода» xatosini beradi)
            if (l != null && FROM_AD.equals(l.getOrigin()) && linked(l)) {
                if (ERROR.equals(l.getStatus())) { l.setStatus(OK); l.setError(null); save(r, l); }   // oldingi «tahrirlab bo'lmaydi» xatosi tozalanadi
                continue;
            }
            TxWant w;
            try { w = want(r, d, l); }
            catch (AdeskException e) { if (e.fatal) throw e; moneyErr(r, d, l, e.getMessage()); continue; }
            catch (Exception e) { moneyErr(r, d, l, e.getMessage()); continue; }
            wants.put(d.id(), w);
            if (!linked(l)) create.add(w);
            else if (!w.hash().equals(l.getHash()) || ERROR.equals(l.getStatus())) update.add(w);
        }
        if (!restored.isEmpty() && !r.stopped()) {
            r.progress = "korzinadan tiklanganlar " + restored.size();
            // perevodlar Adesk'da shu yerning o'zida qayta yaratiladi; oddiy operatsiyalar MoySklad'dan boshqariladigan bo'lib qaytadi
            for (MsMoneyDoc d : reverse.restoreFromTrash(r, L, restored)) {
                AdeskLink l = L.get(d.id());
                try {
                    TxWant w = want(r, d, l);
                    wants.put(d.id(), w);
                    create.add(w);
                }
                catch (AdeskException e) { if (e.fatal) throw e; moneyErr(r, d, l, e.getMessage()); }
                catch (Exception e) { moneyErr(r, d, l, e.getMessage()); }
            }
        }
        if (all) for (AdeskLink l : L.values())
            if (linked(l) && !isTr(l) && !seen.contains(l.getMsKey())) remove.add(l);

        r.progress = "o'chirish " + remove.size();
        removeTx(r, remove);
        r.progress = "yaratish " + create.size();
        createTx(r, create);
        r.progress = "yangilash " + update.size();
        updateTx(r, update);
        if (only) return;   // MCP resync: kursor, restore va Adesk → MoySklad tegilmaydi
        if (all && !r.stopped()) restore(r, from, to, wants);
        if (!r.stopped() && cfg.reverse()) reverseRecent(r, L, all ? to : null);
        if (!r.stopped()) setCursor("money", r.startedAt);
    }

    /**
     * 🤖 resync uchun pul hujjatlari id bo'yicha. Bog'langan (MoySklad'dan kelgan) hujjat majburan qayta yuboriladi: Adesk'da
     * yozuvi o'chgan bo'lsa bog'lanish id'si olinadi (yaratiladi), aks holda izi tozalanadi (yangilanadi).
     */
    private List<MsMoneyDoc> forcedMoney(AdeskRun r, Map<String, AdeskLink> L) {
        List<MsMoneyDoc> docs = new ArrayList<>();
        for (var e : r.only.entrySet()) {
            if (!AdeskMsReader.MONEY_ENTITIES.contains(e.getValue())) continue;
            msr.moneyDoc(e.getValue(), e.getKey()).ifPresent(d -> {
                docs.add(d);
                AdeskLink l = L.get(d.id());
                if (!linked(l) || FROM_AD.equals(l.getOrigin()) || isTr(l)) return;
                if (ad.transaction(l.getAdeskId()).isEmpty()) l.setAdeskId(null);
                else l.setHash(null);
            });
        }
        return docs;
    }

    /**
     * Adesk → MoySklad avtomatik (10 daqiqada bir): oxirgi 7 kunda Adesk'da qo'lda kiritilgan, hali bog'lanmagan kirim/chiqim/perevodlar
     * MoySklad'ga yoziladi. To'liq yurishda [davr] ni restore() o'zi ko'radi — bu yerda faqat davrdan keyingilar (after).
     */
    private void reverseRecent(AdeskRun r, Map<String, AdeskLink> L, LocalDate after) {
        LocalDate today = cfg.today();
        List<AdTx> txs = ad.transactions(today.minusDays(7), today);
        reverse.syncEdits(r, txs, today.minusDays(7), today);   // Adesk'da tahrirlangan/o'chirilgan → MoySklad (qo'lda ro'yxatidan OLDIN)
        Set<Long> linkedIds = new HashSet<>();
        for (AdeskLink l : L.values()) if (linked(l)) linkedIds.add(l.getAdeskId());
        if (cfg.reverse()) reverse.clearResolved(txs, today.minusDays(7), today, linkedIds);
        List<AdTx> manual = txs.stream().filter(t -> !t.planned() && !linkedIds.contains(t.id())
                && t.date() != null && (after == null || t.date().isAfter(after))).toList();
        manual = dropBotDupes(r, manual);
        if (!manual.isEmpty()) reverse.handle(r, manual);
    }

    /**
     * Tezkor Adesk → MoySklad (alohida oraliq, standart 2 daqiqa): to'liq sinxronni kutmasdan oxirgi 7 kunda Adesk'da
     * qo'lda kiritilgan kirim/chiqim/perevodlar MoySklad'ga yoziladi. Faqat bog'lanishlar (DB) + 2 ta MoySklad so'rovi.
     */
    public void reverseOnly(AdeskRun r) {
        if (fenced(r)) return;
        r.stage = "Adesk → MoySklad";
        r.orgs = msr.orgs();
        r.expenseItems = msr.expenseItems();
        Set<String> off = cfg.offAccounts();
        for (AdeskLink l : links(r, ACCOUNT).values())
            if (linked(l) && !off.contains(l.getMsKey())) { r.account.put(l.getMsKey(), l.getAdeskId()); r.accountByAd.put(l.getAdeskId(), l.getMsKey()); }
        reverseRecent(r, links(r, MONEY), null);
        r.stage = "tugadi";
    }

    /** MoySklad izohidagi «[Adesk #N]» belgisi — hujjat Adesk'dan yozilgan (izohning istalgan joyida: eski hujjatlarda oxirida). */
    private static final java.util.regex.Pattern AD_MARK = java.util.regex.Pattern.compile("\\[Adesk #(\\d+)");
    /** Bot dublikati: Adesk'dan yozilgan MoySklad hujjatining Adesk'ka qaytgan nusxasi («[Adesk #N] … · MS … №…»). */
    private static final java.util.regex.Pattern DUP_MARK = java.util.regex.Pattern.compile("\\[Adesk #\\d+.* · MS ");

    static Long adeskOrigin(MsMoneyDoc d) {
        java.util.regex.Matcher m = AD_MARK.matcher(d.description() == null ? "" : d.description().trim());
        return m.find() ? Long.parseLong(m.group(1)) : null;
    }

    /** Bog'lanmagan Adesk operatsiyalaridan bot dublikatlarini Adesk'dan o'chiradi, qolganini qaytaradi. */
    private List<AdTx> dropBotDupes(AdeskRun r, List<AdTx> manual) {
        List<Long> dupes = new ArrayList<>();
        List<AdTx> rest = new ArrayList<>();
        for (AdTx t : manual) {
            if (t.description() != null && DUP_MARK.matcher(t.description().trim()).find()) dupes.add(t.id());
            else rest.add(t);
        }
        if (!dupes.isEmpty()) {
            try {
                ad.removeTransactions(dupes);
                r.inc("tx.dupRemoved", dupes.size());
                log.info("Adesk: bot dublikatlari o'chirildi {}", dupes);
            } catch (AdeskException e) {
                if (e.fatal) throw e;
                r.note("Adesk'dagi bot dublikatlari o'chirilmadi (" + dupes + ") — " + e.getMessage());
            }
        }
        return rest;
    }

    /* -------------------- perevodlar: MoySklad chiqim + kirim → Adesk «Перевод между счетами» -------------------- */

    /** MoySklad'da kiritilgan o'z firmalar (yoki bitta firma hisoblari) orasidagi perevod: chiqim + kirim. */
    record TrPair(MsMoneyDoc out, MsMoneyDoc in) {}

    /** Bog'lanish Adesk perevodining legi (hash «TR:…»). */
    static boolean isTr(AdeskLink l) { return l != null && l.getHash() != null && l.getHash().startsWith("TR:"); }

    /**
     * To'liq yurishda (2026-10-09, user qarori: perevodlar endi Adesk'da kiritiladi, eski MoySklad perevodlari Adesk'da
     * ham bitta perevod bo'lsin): MoySklad'dagi chiqim «Перемещение» (agent — o'z firmamiz) va unga mos kirim juftlanadi,
     * Adesk'da bitta perevod yaratiladi, leglari ro'yxatdan topilib bog'lanadi, shundan keyingina eski ikki operatsiya o'chiriladi.
     * Jufti buzilgan (hujjat o'zgargan/o'chgan) perevod Adesk'dan o'chiriladi — hujjat oddiy operatsiya bo'lib qaytadi.
     * Perevod yaratilib, legi topilmasa — dublikat xavfi: to'xtaydi. Natija: oddiy oqim o'tkazib yuboradigan hujjatlar.
     */
    Set<String> transfers(AdeskRun r, Map<String, AdeskLink> L, List<MsMoneyDoc> docs) {
        List<TrPair> pairs = pairTransfers(r, L, docs);
        boolean anyTr = L.values().stream().anyMatch(l -> linked(l) && isTr(l));
        Set<String> skip = new HashSet<>();
        if (pairs.isEmpty() && !anyTr) return skip;
        r.progress = "perevodlar";
        Map<String, String> wantHash = new HashMap<>();
        for (TrPair p : pairs) {
            String h = trHash(r, p);
            wantHash.put(p.out().id(), h);
            wantHash.put(p.in().id(), h);
        }
        List<AdTx> adList = ad.transactions(cfg.start(), cfg.effectiveEnd());
        Map<Long, AdTx> byId = new HashMap<>();
        adList.forEach(t -> byId.put(t.id(), t));

        // A. jufti buzilgan perevodlar — Adesk'dan o'chiriladi (ikkala legi), tekshiriladi
        List<AdeskLink> broken = new ArrayList<>();
        Set<Long> legs = new LinkedHashSet<>();
        for (AdeskLink l : L.values())
            if (linked(l) && isTr(l) && !l.getHash().equals(wantHash.get(l.getMsKey()))) {
                broken.add(l);
                AdTx t = byId.get(l.getAdeskId());
                if (t != null) { legs.add(t.id()); if (t.pairedId() != null) legs.add(t.pairedId()); }
            }
        if (!broken.isEmpty()) {
            String err = legs.isEmpty() ? null : dropTransfer(new ArrayList<>(new TreeSet<>(legs)), broken);
            for (AdeskLink l : broken) {
                if (err == null) { l.setStatus(DELETED); l.setHash(null); l.setError(null); }
                else { l.setStatus(ERROR); l.setError(err); skip.add(l.getMsKey()); }
                save(r, l);
            }
            if (err == null) r.inc("tr.dropped", broken.size() / 2 + broken.size() % 2);
            else { r.inc("tr.error"); r.note(err); }
        }

        // B. juftlar → perevod
        Set<Long> taken = new HashSet<>();
        for (AdeskLink l : L.values()) if (linked(l)) taken.add(l.getAdeskId());
        long maxId = adList.stream().mapToLong(AdTx::id).max().orElse(0);
        int fails = 0;
        for (TrPair p : pairs) {
            if (r.stopped()) break;
            String o = p.out().id(), i = p.in().id();
            if (skip.contains(o) || skip.contains(i)) continue;
            String h = wantHash.get(o);
            AdeskLink lo = L.get(o), li = L.get(i);
            long from = r.account.get(p.out().accountKey()), to = r.account.get(p.in().accountKey());
            long tiyin = p.out().sumTiyin();
            LocalDate date = p.out().date();
            if (linked(lo) && linked(li) && h.equals(lo.getHash()) && h.equals(li.getHash())) {
                boolean present = byId.containsKey(lo.getAdeskId()) && byId.containsKey(li.getAdeskId());
                if (!present) {   // umumiy ro'yxatda ko'rinmadi — shu kun alohida tekshiriladi (chala ro'yxat dublikat bermasin)
                    Set<Long> day = new HashSet<>();
                    ad.transactions(date, date).forEach(t -> day.add(t.id()));
                    present = day.contains(lo.getAdeskId()) && day.contains(li.getAdeskId());
                }
                if (present) { skip.add(o); skip.add(i); continue; }   // perevod joyida
                taken.remove(lo.getAdeskId());   // Adesk'da o'chirilgan — qayta yaratiladi
                taken.remove(li.getAdeskId());
            }
            String desc = trDesc(p);
            // oldingi yurish yaratib, bog'lay olmay qolgan perevod — izoh/hisob/summa/sana bo'yicha qayta bog'lanadi
            AdTx[] found = findLegs(adList, from, to, tiyin, date, desc, taken, 0);
            boolean created = false;
            if (found == null) {
                if (fails >= 3) continue;   // ketma-ket xato — qolganlari oddiy operatsiya bo'lib qoladi (keyingi to'liq yurishda yana)
                try {
                    ad.createTransfer(from, to, som(tiyin), date, desc);
                    created = true;
                } catch (AdeskException e) {
                    if (e.fatal) throw e;
                    fails++;
                    r.inc("tr.error");
                    r.note("Perevod yaratilmadi (" + p.out().number() + " → " + p.in().number() + "): " + e.getMessage());
                    continue;
                }
                found = findLegs(ad.transactions(date, date), from, to, tiyin, date, desc, taken, maxId);
                if (found == null) {
                    // perevod yaratildi, lekin legi topilmadi: eski operatsiyalar bilan birga ikki marta sanalishi mumkin — to'xtaymiz
                    String err = "Adesk'da perevod yaratildi, lekin ro'yxatda topilmadi (" + p.out().number() + " → " + p.in().number()
                            + ", " + som(tiyin).toPlainString() + ") — Adesk'da tekshiring, ikki marta sanalmasin";
                    for (AdeskLink l : new AdeskLink[]{lo, li}) if (l != null) { l.setStatus(ERROR); l.setError(err); save(r, l); }
                    skip.add(o); skip.add(i);
                    r.inc("tr.error");
                    r.note(err);
                    fails = 3;
                    continue;
                }
            }
            List<Long> old = new ArrayList<>();
            for (AdeskLink l : new AdeskLink[]{lo, li}) if (linked(l) && !isTr(l)) old.add(l.getAdeskId());
            trLink(r, p.out(), lo, found[0].id(), h);
            trLink(r, p.in(), li, found[1].id(), h);
            taken.add(found[0].id());
            taken.add(found[1].id());
            maxId = Math.max(maxId, Math.max(found[0].id(), found[1].id()));
            skip.add(o); skip.add(i);
            r.inc(created ? "tr.created" : "tr.relinked");
            if (!old.isEmpty()) {
                try { ad.removeTransactions(old); r.inc("tr.oldRemoved", old.size()); }
                catch (AdeskException e) {
                    if (e.fatal) throw e;
                    r.note("Perevodga aylantirilgan eski operatsiyalar Adesk'dan o'chirilmadi " + old + " — qo'lda o'chiring: " + e.getMessage());
                }
            }
        }
        return skip;
    }

    /** Perevod juftlari: chiqim «Перемещение» (agent — o'z firmamiz) ↔ kirim; summa teng, firmalar mos, hisoblar har xil, sana bir xil. */
    List<TrPair> pairTransfers(AdeskRun r, Map<String, AdeskLink> L, List<MsMoneyDoc> docs) {
        List<MsMoneyDoc> outs = new ArrayList<>(), ins = new ArrayList<>();
        for (MsMoneyDoc d : docs) {
            if (!d.applicable() || d.sumTiyin() <= 0 || adeskOrigin(d) != null || !d.currencyIso().isBlank()) continue;
            AdeskLink l = L.get(d.id());
            if (l != null && FROM_AD.equals(l.getOrigin())) continue;
            if (!r.account.containsKey(d.accountKey())) continue;
            if (d.income()) { if (d.incomeTransfer()) ins.add(d); }
            else if ("organization".equals(d.agentType())
                    && norm(r.expenseItems.getOrDefault(d.expenseItemId(), "")).equals(norm(cfg.catTransfer()))) outs.add(d);
        }
        return pairTransfers(outs, ins);
    }

    static List<TrPair> pairTransfers(List<MsMoneyDoc> outs, List<MsMoneyDoc> ins) {
        List<MsMoneyDoc> os = new ArrayList<>(outs);
        os.sort(Comparator.comparing(MsMoneyDoc::date).thenComparing(MsMoneyDoc::number));
        List<MsMoneyDoc> free = new ArrayList<>(ins);
        free.sort(Comparator.comparing(MsMoneyDoc::date).thenComparing(MsMoneyDoc::number));
        List<TrPair> res = new ArrayList<>();
        for (MsMoneyDoc o : os) {
            MsMoneyDoc best = null;
            // chiqimda agent — qabul qiluvchi firma; yoki firmaning o'zi (2026-09: «KOJ р/с → KOJ», kirim «Касса · 001 NSB ← KOJ»)
            boolean selfAgent = o.agentId().equals(o.orgId());
            for (MsMoneyDoc i : free) {
                if (i.sumTiyin() != o.sumTiyin() || i.accountKey().equals(o.accountKey())) continue;
                boolean inFromOut = "organization".equals(i.agentType()) && o.orgId().equals(i.agentId());
                if ("organization".equals(i.agentType()) && !inFromOut) continue;
                if (!i.orgId().equals(o.agentId()) && !(selfAgent && inFromOut)) continue;
                // faqat bir kunda: Adesk perevodi bitta sanali — boshqa kunga o'tgan kirim kunlik qoldiqni siljitardi
                if (i.date().equals(o.date())) { best = i; break; }
            }
            if (best != null) { free.remove(best); res.add(new TrPair(o, best)); }
        }
        return res;
    }

    /** Perevod izohi: chiqim izohi (bo'lmasa kirimniki) + «MS Исходящий платёж №… → Входящий платёж №…» (belgi kesilmaydi). Max 510. */
    static String trDesc(TrPair p) {
        String base = !p.out().description().isBlank() ? p.out().description() : p.in().description();
        String ref = "MS " + ruName(p.out().entity()) + " №" + p.out().number() + " → " + ruName(p.in().entity()) + " №" + p.in().number();
        base = base.replaceAll("\\s+", " ").trim();
        int room = 510 - ref.length() - 3;
        if (base.length() > room) base = base.substring(0, Math.max(0, room - 1)) + "…";
        return base.isEmpty() ? ref : base + " · " + ref;
    }

    private String trHash(AdeskRun r, TrPair p) {
        return "TR:" + sha(String.valueOf(r.account.get(p.out().accountKey())), String.valueOf(r.account.get(p.in().accountKey())),
                String.valueOf(p.out().sumTiyin()), p.out().date().toString(), trDesc(p), p.out().id(), p.in().id());
    }

    /**
     * Perevod leglari: chiqim (hisob from) va kirim (hisob to), isTransfer, summa va sana teng, bir-biriga juft.
     * minId == 0 — mavjud perevod (izoh ham teng bo'lishi shart); minId > 0 — hozir yaratilgan (id minId dan katta).
     */
    static AdTx[] findLegs(List<AdTx> txs, long from, long to, long tiyin, LocalDate date, String desc, Set<Long> taken, long minId) {
        for (AdTx o : txs) {
            if (!o.transfer() || o.income() || o.accountId() == null || o.accountId() != from || taken.contains(o.id())) continue;
            if (o.id() <= minId || tiyin(o.amount()) != tiyin || !date.equals(o.date())) continue;
            if (minId == 0 && !desc.trim().equals(o.description() == null ? "" : o.description().trim())) continue;
            for (AdTx i : txs) {
                if (!i.transfer() || !i.income() || i.accountId() == null || i.accountId() != to || taken.contains(i.id())) continue;
                boolean pair = o.pairedId() != null ? o.pairedId() == i.id()
                        : i.id() > minId && tiyin(i.amount()) == tiyin && date.equals(i.date());
                if (pair) return new AdTx[]{o, i};
            }
        }
        return null;
    }

    private void trLink(AdeskRun r, MsMoneyDoc d, AdeskLink l, long legId, String hash) {
        if (l == null) l = AdeskLink.builder().kind(MONEY).msKey(d.id()).build();
        l.setAdeskId(legId); l.setHash(hash); l.setStatus(OK); l.setError(null);
        l.setName(d.number()); l.setMsType(d.entity()); l.setDocDate(d.date()); l.setSumTiyin(d.signedTiyin()); l.setAccountKey(d.accountKey());
        save(r, l);
    }

    /** Adesk perevodini (leglarini) o'chiradi va ro'yxatdan tekshiradi. null — o'chdi; aks holda sabab (qo'lda o'chirish kerak). */
    private String dropTransfer(List<Long> legIds, List<AdeskLink> links) {
        String what = links.stream().map(l -> l.getName() == null ? l.getMsKey() : l.getName()).distinct().collect(java.util.stream.Collectors.joining(", "));
        try { ad.removeTransactions(legIds); }
        catch (AdeskException e) {
            if (e.fatal) throw e;
            return "Adesk perevodi o'chirilmadi (" + what + "; Adesk " + legIds + "): " + e.getMessage() + " — Adesk'da qo'lda o'chiring";
        }
        LocalDate lo = null, hi = null;
        for (AdeskLink l : links) if (l.getDocDate() != null) {
            if (lo == null || l.getDocDate().isBefore(lo)) lo = l.getDocDate();
            if (hi == null || l.getDocDate().isAfter(hi)) hi = l.getDocDate();
        }
        if (lo != null) {
            Set<Long> left = new HashSet<>();
            for (AdTx t : ad.transactions(lo.minusDays(3), hi.plusDays(3))) if (legIds.contains(t.id())) left.add(t.id());
            if (!left.isEmpty()) return "Adesk perevodi o'chmadi (" + what + "; Adesk " + left + ") — Adesk'da qo'lda o'chiring";
        }
        return null;
    }

    private TxWant want(AdeskRun r, MsMoneyDoc d, AdeskLink l) {
        Long acc = r.account.get(d.accountKey());
        if (acc == null) throw new IllegalStateException("hisob Adesk'da bog'lanmagan (" + d.accountKey() + ")");
        String expense = d.income() ? null : r.expenseItems.getOrDefault(d.expenseItemId(), OTHER_EXPENSE);
        if (expense != null && expense.isBlank()) expense = OTHER_EXPENSE;
        // Chiqim «Перемещение» faqat qabul qiluvchi o'z firmamiz bo'lsa (garov, qarz, kontragentga berilgan pul — o'tkazma emas)
        if (expense != null && norm(expense).equals(norm(cfg.catTransfer())) && !"organization".equals(d.agentType())) expense = OTHER_EXPENSE;
        boolean transfer = d.income()
                ? d.incomeTransfer()
                : norm(expense).equals(norm(cfg.catTransfer()));
        String catName = d.income() ? (transfer ? cfg.catTransfer() : cfg.catIncome()) : expense;
        Map<String, Long> cats = d.income() ? r.catIn : r.catOut;
        Long cat = cats.get(catName);
        if (cat == null) cat = category(r, d.income() ? 1 : 2, catName, ad.categories(), null, links(r, CATEGORY));
        // majburiyatli statya kontragentsiz qabul qilinmaydi — agent o'z firmamiz bo'lsa ham kontragent sifatida qo'yiladi
        Long ctr = transfer ? null : contractorFor(r, d.agentType(), d.agentId(), d.orgId(), cat != null && cfg.needCtrCategories().contains(cat));
        boolean origAd = l != null && FROM_AD.equals(l.getOrigin());
        String amount = som(d.sumTiyin()).toPlainString();
        String desc = txDesc(d);

        ObjectNode n = JN.objectNode();
        n.put("type", d.income() ? "income" : "outcome");
        n.put("bankAccountId", acc);
        n.put("amount", amount);
        n.put("date", d.date().toString());
        n.put("description", desc);
        if (cat != null) n.put("categoryId", cat); else n.putNull("categoryId");
        if (ctr != null) n.put("contractorId", ctr); else n.putNull("contractorId");
        n.put("isCommitment", ctr != null);
        n.put("importedId", "ms:" + d.id());
        if (r.projectId != null) n.put("projectId", r.projectId); else n.putNull("projectId");
        String hash = origAd ? sha("AD", String.valueOf(acc), amount, d.date().toString(), String.valueOf(r.projectId))
                : sha(n.path("type").asText(), String.valueOf(acc), amount, d.date().toString(), desc, String.valueOf(cat), String.valueOf(ctr), String.valueOf(r.projectId));
        return new TxWant(d, n, hash, acc, cat, ctr, origAd);
    }

    /** Izoh: MoySklad izohi (bo'lmasa to'lov maqsadi) + hujjat turi va raqami (+ valyuta). Max 510. */
    static String txDesc(MsMoneyDoc d) {
        String base = !d.description().isBlank() ? d.description() : d.purpose();
        String ref = "MS " + ruName(d.entity()) + " №" + d.number();
        if (!d.currencyIso().isBlank())
            ref += " · " + som(d.origTiyin()).stripTrailingZeros().toPlainString() + " " + d.currencyIso() + " × " + BigDecimal.valueOf(d.rate()).stripTrailingZeros().toPlainString();
        String s = base.isBlank() ? ref : base.replaceAll("\\s+", " ") + " · " + ref;
        return s.length() > 510 ? s.substring(0, 507) + "…" : s;
    }

    public static String ruName(String entity) {
        return switch (entity) {
            case "cashin" -> "Приходный ордер";
            case "cashout" -> "Расходный ордер";
            case "paymentin" -> "Входящий платёж";
            case "paymentout" -> "Исходящий платёж";
            case "supply" -> "Приёмка";
            case "demand" -> "Отгрузка";
            case "salesreturn" -> "Возврат покупателя";
            case "purchasereturn" -> "Возврат поставщику";
            default -> entity;
        };
    }

    private void createTx(AdeskRun r, List<TxWant> list) { createTx(r, list, "tx.created"); }

    private void createTx(AdeskRun r, List<TxWant> list, String counter) {
        for (int i = 0; i < list.size(); i += BATCH) {
            if (r.stopped()) return;
            List<TxWant> chunk = list.subList(i, Math.min(list.size(), i + BATCH));
            r.progress = "yaratish " + Math.min(list.size(), i + BATCH) + "/" + list.size();
            try {
                Map<String, Long> ids = ad.createTransactions(chunk.stream().map(TxWant::node).toList());
                for (TxWant w : chunk) {
                    Long id = ids.get(w.importedId());
                    if (id == null || id == 0) id = existingTx(r, w);   // Adesk importedId takror bo'lsa yangisini yaratmay javobdan tushirib qoldiradi
                    if (id == null || id == 0) moneyErr(r, w.d(), links(r, MONEY).get(w.d().id()), "Adesk javobida operatsiya yo'q");
                    else { moneyOk(r, w, id); r.inc(counter); }
                }
            } catch (AdeskException e) {
                if (e.fatal) throw e;
                if (chunk.size() == 1) {
                    TxWant w2 = withContractor(r, chunk.get(0), e);
                    if (w2 != null) createTx(r, List.of(w2), counter);
                    else moneyErr(r, chunk.get(0).d(), links(r, MONEY).get(chunk.get(0).d().id()), e.getMessage());
                    continue;
                }
                for (TxWant w : chunk) createTx(r, List.of(w), counter);   // xatoli hujjatni ajratish
            }
        }
    }

    /** Adesk: «Нельзя назначить статьи … без контрагента … в обязательствах» — statya majburiyatli, kontragent shart. */
    static boolean needsContractor(String msg) {
        return msg != null && msg.replace("&nbsp;", " ").replace(' ', ' ').contains("без контрагента");
    }

    /**
     * Majburiyatli statya kontragentsiz rad etildi: statya eslab qolinadi (keyingi hujjatlarda xato bo'lmaydi) va hujjat
     * agent (o'z firma bo'lsa ham) kontragent bilan qayta quriladi. Qayta qurib bo'lmasa (agent yo'q) — null, xato yoziladi.
     */
    private TxWant withContractor(AdeskRun r, TxWant w, AdeskException e) {
        if (!needsContractor(e.getMessage()) || w.ctr() != null || w.cat() == null || w.origAd()) return null;
        cfg.addNeedCtrCategory(w.cat());
        try {
            TxWant w2 = want(r, w.d(), links(r, MONEY).get(w.d().id()));
            if (w2.ctr() == null) return null;
            r.inc("tx.ctrAdded");
            log.info("Adesk statya #{} majburiyatli — MS {} kontragent bilan qayta yuboriladi", w.cat(), w.d().number());
            return w2;
        } catch (RuntimeException ex) {
            log.warn("Kontragent bilan qayta qurilmadi (MS {}): {}", w.d().number(), ex.getMessage());
            return null;
        }
    }

    /**
     * Adesk'da allaqachon bor operatsiya — bog'lanishi yo'qolgan bo'lsa qayta bog'lanadi, dublikat yaratilmaydi.
     * Adesk v1 ro'yxati importedId'ni qaytarmaydi, shuning uchun izoh («MS Приходный ордер №07318 …») + hisob + summa + sana bo'yicha.
     */
    private Long existingTx(AdeskRun r, TxWant w) {
        if (r.existingTx == null) {
            r.existingTx = new HashMap<>();
            LocalDate to = cfg.effectiveEnd().isBefore(cfg.today()) ? cfg.today() : cfg.effectiveEnd();
            for (AdTx t : ad.transactions(cfg.start().minusDays(1), to))
                r.existingTx.putIfAbsent(txKey(t.description(), t.accountId(), tiyin(t.amount()), t.date()), t.id());
        }
        Long id = r.existingTx.get(txKey(w.node().path("description").asText(""), w.acc(), w.d().sumTiyin(), w.d().date()));
        if (id != null) r.inc("tx.relinked");
        return id;
    }

    private static String txKey(String desc, Long acc, long tiyin, LocalDate date) {
        return (desc == null ? "" : desc.trim()) + "|" + acc + "|" + tiyin + "|" + date;
    }

    private void updateTx(AdeskRun r, List<TxWant> list) { updateTx(r, list, "tx.updated"); }

    private void updateTx(AdeskRun r, List<TxWant> list, String counter) {
        for (int i = 0; i < list.size(); i += BATCH) {
            if (r.stopped()) return;
            List<TxWant> chunk = list.subList(i, Math.min(list.size(), i + BATCH));
            try {
                ad.updateTransactions(chunk.stream().map(w -> updNode(w, links(r, MONEY).get(w.d().id()).getAdeskId())).toList());
                for (TxWant w : chunk) { moneyOk(r, w, links(r, MONEY).get(w.d().id()).getAdeskId()); r.inc(counter); }
            } catch (AdeskException e) {
                if (e.fatal) throw e;
                if (chunk.size() == 1) {
                    TxWant w2 = withContractor(r, chunk.get(0), e);
                    if (w2 != null) updateTx(r, List.of(w2), counter);
                    else moneyErr(r, chunk.get(0).d(), links(r, MONEY).get(chunk.get(0).d().id()), e.getMessage());
                    continue;
                }
                for (TxWant w : chunk) updateTx(r, List.of(w), counter);
            }
        }
    }

    /** Yangilash tanasi. Adesk'da kiritilgan (origin AD) operatsiyada faqat summa/sana/hisob — statya, kontragent, izoh Adesk'dagicha qoladi. */
    private static ObjectNode updNode(TxWant w, long id) {
        ObjectNode n = w.node().deepCopy();
        n.remove("importedId");
        if (w.origAd()) { n.remove("description"); n.remove("categoryId"); n.remove("contractorId"); n.remove("isCommitment"); n.remove("projectId"); }
        n.put("id", id);
        return n;
    }

    private void removeTx(AdeskRun r, List<AdeskLink> list) {
        for (int i = 0; i < list.size(); i += BATCH) {
            if (r.stopped()) return;
            List<AdeskLink> chunk = list.subList(i, Math.min(list.size(), i + BATCH));
            try {
                ad.removeTransactions(chunk.stream().map(AdeskLink::getAdeskId).toList());
                for (AdeskLink l : chunk) { l.setStatus(DELETED); l.setError(null); save(r, l); r.inc("tx.removed"); }
            } catch (AdeskException e) {
                if (e.fatal) throw e;
                if (chunk.size() == 1) {   // Adesk'da allaqachon yo'q — bog'lanish baribir yopiladi
                    AdeskLink l = chunk.get(0);
                    l.setStatus(DELETED); l.setError("Adesk: " + e.getMessage()); save(r, l);
                    continue;
                }
                for (AdeskLink l : chunk) removeTx(r, List.of(l));
            }
        }
    }

    /**
     * To'liq yurishda Adesk tomonini tekshirish: bog'langan operatsiya Adesk'da o'chirilgan bo'lsa — qayta yaratiladi,
     * o'zgartirilgan bo'lsa (summa/sana/hisob/statya/kontragent) — MoySklad holatiga qaytariladi.
     * Bog'lanmagan (Adesk'da qo'lda kiritilgan) operatsiyalar {@link AdeskReverseService} ga beriladi.
     */
    private void restore(AdeskRun r, LocalDate from, LocalDate to, Map<String, TxWant> wants) {
        r.progress = "Adesk tomoni tekshirilmoqda";
        List<AdTx> txs = ad.transactions(from, to);
        Map<Long, AdTx> byId = new HashMap<>();
        txs.forEach(t -> byId.put(t.id(), t));
        Map<String, AdeskLink> L = links(r, MONEY);
        List<TxWant> recreate = new ArrayList<>(), fix = new ArrayList<>();
        for (TxWant w : wants.values()) {
            AdeskLink l = L.get(w.d().id());
            if (!linked(l) || ERROR.equals(l.getStatus())) continue;
            if (l.getUpdatedAt() != null && !l.getUpdatedAt().isBefore(r.startedInstant)) continue;   // shu yurishda yozilgan — ishonchli
            AdTx t = byId.get(l.getAdeskId());
            if (t == null) recreate.add(w);
            else if (differs(t, w)) fix.add(w);
        }
        if (recreate.size() > 20 && recreate.size() * 10 > wants.size()) {   // ro'yxat chala o'qilgan bo'lishi mumkin — dublikat xavfi
            r.note("Adesk operatsiyalar ro'yxatida " + recreate.size() + " ta bog'langan operatsiya ko'rinmadi — avtomatik tiklash o'tkazib yuborildi");
            recreate.clear();
        }
        for (TxWant w : recreate) { L.get(w.d().id()).setAdeskId(null); }
        createTx(r, recreate, "tx.restored");
        updateTx(r, fix, "tx.fixed");
        if (!r.stopped()) reverse.syncEdits(r, txs, from, to);   // Adesk'da tahrirlangan/o'chirilgan (origin AD) → MoySklad
        Set<Long> linkedIds = new HashSet<>();
        for (AdeskLink l : L.values()) if (linked(l)) linkedIds.add(l.getAdeskId());
        if (cfg.reverse()) reverse.clearResolved(txs, from, to, linkedIds);
        List<AdTx> manual = txs.stream().filter(t -> !t.planned() && !linkedIds.contains(t.id())).toList();
        manual = dropBotDupes(r, manual);
        if (!r.stopped()) reverse.handle(r, manual);
    }

    private static boolean differs(AdTx t, TxWant w) {
        if (t.type() != (w.d().income() ? 1 : 2)) return true;
        if (!Objects.equals(t.accountId(), w.acc())) return true;
        if (tiyin(t.amount()) != w.d().sumTiyin()) return true;
        if (!Objects.equals(t.date(), w.d().date())) return true;
        if (w.origAd()) return false;
        Long wp = w.node().hasNonNull("projectId") ? w.node().path("projectId").asLong() : null;
        return !Objects.equals(t.categoryId(), w.cat()) || !Objects.equals(t.contractorId(), w.ctr()) || !Objects.equals(t.projectId(), wp);
    }

    private void moneyOk(AdeskRun r, TxWant w, long adeskId) {
        MsMoneyDoc d = w.d();
        AdeskLink l = links(r, MONEY).get(d.id());
        if (l == null) l = AdeskLink.builder().kind(MONEY).msKey(d.id()).build();
        l.setAdeskId(adeskId); l.setHash(w.hash()); l.setStatus(OK); l.setError(null);
        l.setName(d.number()); l.setMsType(d.entity()); l.setDocDate(d.date()); l.setSumTiyin(d.signedTiyin()); l.setAccountKey(d.accountKey());
        save(r, l);
    }

    private void moneyErr(AdeskRun r, MsMoneyDoc d, AdeskLink l, String msg) {
        if (l == null) l = AdeskLink.builder().kind(MONEY).msKey(d.id()).build();
        l.setStatus(ERROR); l.setError(msg);
        l.setName(d.number()); l.setMsType(d.entity()); l.setDocDate(d.date()); l.setSumTiyin(d.signedTiyin()); l.setAccountKey(d.accountKey());
        save(r, l);
        r.inc("tx.error");
    }

    /* ==================== 7. tovar hujjatlari → majburiyatlar ==================== */

    void commitments(AdeskRun r) {
        LocalDate from = cfg.start(), to = cfg.effectiveEnd();
        if (to.isBefore(from)) return;
        Map<String, AdeskLink> L = links(r, COMMIT);
        LocalDateTime cur = cursor("commit");
        boolean only = r.only != null;
        boolean all = !only && (r.full || cur == null || L.isEmpty());
        ProdCtx pc = new ProdCtx();
        List<MsGoodsDoc> docs = new ArrayList<>();
        if (only) {   // 🤖 MCP resync: id bo'yicha; izi tozalanadi — yangisi yaratiladi, eskisi o'chadi (Adesk'da yo'q bo'lsa ham)
            for (var e : r.only.entrySet()) {
                if (!AdeskMsReader.GOODS_ENTITIES.containsKey(e.getValue())) continue;
                Optional<MsGoodsDoc> g = msr.goodsDoc(e.getValue(), e.getKey());
                if (g.isEmpty()) continue;
                docs.add(g.get());
                AdeskLink gl = L.get(g.get().id());
                if (linked(gl)) gl.setHash(null);
            }
        } else for (String e : AdeskMsReader.GOODS_ENTITIES.keySet())
            docs.addAll(msr.goodsDocs(e, from, to, all ? null : cur.minusMinutes(OVERLAP_MIN)));
        Set<String> seen = new HashSet<>();
        Map<String, Map<String, String>> params = new HashMap<>();
        Map<String, Deque<AdCommit>> free = null;   // yaratishdan oldin bir marta o'qiladi; o'zgarish bo'lmasa so'rov ketmaydi
        int i = 0;
        for (MsGoodsDoc d : docs) {
            if (r.stopped()) return;
            r.progress = (++i) + "/" + docs.size();
            seen.add(d.id());
            AdeskLink l = L.get(d.id());
            boolean empty = d.sumTiyin() <= 0;   // Adesk «amount ненулевым» talab qiladi — nol summali hujjat (tovarli bo'lsa ham) o'tmaydi
            if (!d.applicable() || empty) {
                if (linked(l)) removeCommit(r, l);
                if (d.applicable()) {   // bo'sh hujjat (0 so'm, pozitsiyasiz) — balansga ta'siri yo'q; solishtirishda alohida sanaladi
                    if (l == null) l = AdeskLink.builder().kind(COMMIT).msKey(d.id()).build();
                    if (!SKIP.equals(l.getStatus())) {
                        l.setStatus(SKIP); l.setError("бўш ҳужжат (0 сўм)");
                        l.setName(d.number()); l.setMsType(d.entity()); l.setDocDate(d.date()); l.setSumTiyin(0L);
                        save(r, l);
                    }
                } else if (l != null && ERROR.equals(l.getStatus())) { l.setStatus(SKIP); save(r, l); }
                continue;
            }
            try {
                Map<String, String> p = commitParams(r, pc, d);
                params.put(d.id(), p);
                String hash = sha(p.toString());
                if (linked(l) && hash.equals(l.getHash()) && !ERROR.equals(l.getStatus())) continue;
                boolean upd = linked(l);
                Long old = upd ? l.getAdeskId() : null;
                // pozitsiyalar to'g'ri almashishi uchun qayta yaratiladi: AVVAL yangisi — Adesk rad etsa eskisi joyida qoladi (yo'qolmaydi),
                // keyin eskisi o'chiriladi; o'chmasa — dublikat ⚠️ eslatmada (Adesk'da qo'lda o'chiriladi)
                if (free == null) free = freeIndex(ad.commitments(minDate(docs, from), maxDate(docs, to)), L);
                AdCommit same = takeFree(free, d, p);   // Adesk'da aynan shu hujjat bor (boshqa nusxa yozgan, bog'lanish yo'qolgan) — nusxa yaratilmaydi
                long id = same != null ? same.id() : ad.createCommitment(p);
                commitOk(r, d, l, id, hash);
                r.inc(same != null ? "cm.adopted" : upd ? "cm.updated" : "cm.created");
                if (old != null && old != id && !dropCommit(old)) {
                    r.inc("cm.error");
                    r.note("Adesk'da eski majburiyat #" + old + " o'chirilmadi (" + ruName(d.entity()) + " №" + d.number() + ") — qo'lda o'chiring");
                }
            } catch (AdeskException e) {
                if (e.fatal) throw e;
                commitErr(r, d, l, e.getMessage());
            } catch (Exception e) {
                commitErr(r, d, l, e.getMessage());
            }
        }
        if (all && !r.stopped()) {
            for (AdeskLink l : new ArrayList<>(L.values()))
                if (linked(l) && !seen.contains(l.getMsKey())) removeCommit(r, l);
            Set<Long> present = new HashSet<>();
            List<AdCommit> listed = ad.commitments(from, to);
            listed.forEach(c -> present.add(c.id()));
            Map<String, Deque<AdCommit>> freeNow = freeIndex(listed, L);
            long missing = docs.stream().map(d -> L.get(d.id())).filter(l -> linked(l) && !ERROR.equals(l.getStatus()) && !present.contains(l.getAdeskId())
                    && (l.getUpdatedAt() == null || l.getUpdatedAt().isBefore(r.startedInstant))).count();
            if (missing > 20 && missing * 10 > L.size()) {   // ro'yxat chala o'qilgan bo'lishi mumkin — dublikat yaratmaslik uchun tiklanmaydi
                r.note("Adesk majburiyatlar ro'yxatida " + missing + " ta bog'langan yozuv ko'rinmadi — avtomatik tiklash o'tkazib yuborildi");
                docs = List.of();
            }
            for (MsGoodsDoc d : docs) {
                AdeskLink l = L.get(d.id());
                Map<String, String> p = params.get(d.id());
                if (!linked(l) || ERROR.equals(l.getStatus()) || p == null || present.contains(l.getAdeskId())) continue;
                if (l.getUpdatedAt() != null && !l.getUpdatedAt().isBefore(r.startedInstant)) continue;   // shu yurishda yaratilgan
                AdCommit same = takeFree(freeNow, d, p);
                if (same != null) { commitOk(r, d, l, same.id(), l.getHash()); r.inc("cm.adopted"); continue; }
                try { commitOk(r, d, l, ad.createCommitment(p), l.getHash()); r.inc("cm.restored"); }
                catch (AdeskException e) { if (e.fatal) throw e; commitErr(r, d, l, e.getMessage()); }
            }
        }
        if (!r.stopped() && !only) setCursor("commit", r.startedAt);
    }

    /** Izoh boshi: «MS Отгрузка №14998». Bir xil hujjatni boshqa nusxa yozgan yozuvda ham aniqlash kaliti. */
    static String commitHead(MsGoodsDoc d) { return "MS " + ruName(d.entity()) + " №" + d.number(); }

    private static final java.util.regex.Pattern GOODS_HEAD =
            java.util.regex.Pattern.compile("MS (Отгрузка|Приёмка|Возврат покупателя|Возврат поставщику) №.+");

    /** Otgruzka/priyomka formatidagi izohdan bosh qism; boshqa yozuv (pul operatsiyasi asosidagi, qo'lda) — null. */
    static String goodsHead(String description) {
        if (description == null) return null;
        int i = description.indexOf(" · ");
        String h = (i < 0 ? description : description.substring(0, i)).trim();
        return GOODS_HEAD.matcher(h).matches() ? h : null;
    }

    private static String commitKey(String head, LocalDate date, long tiyin) { return head + "|" + date + "|" + tiyin; }

    /** Bog'lanmagan otgruzka/priyomka yozuvlari: hujjat kaliti (bosh qism, sana, summa) bo'yicha. */
    private static Map<String, Deque<AdCommit>> freeIndex(List<AdCommit> list, Map<String, AdeskLink> L) {
        Set<Long> used = usedIds(L);
        Map<String, Deque<AdCommit>> m = new HashMap<>();
        for (AdCommit c : list) {
            String h = goodsHead(c.description());
            if (h == null || !c.shipment() || c.date() == null || used.contains(c.id())) continue;
            m.computeIfAbsent(commitKey(h, c.date(), tiyin(c.amount())), k -> new ArrayDeque<>()).add(c);
        }
        return m;
    }

    /**
     * Shu hujjatning bog'lanmagan yozuvi: proyekti ham kutilgandek bo'lishi shart. Proyektsiz eski yetim yozuvga bog'lansa,
     * hujjat Adesk Выручка'sidan tushib qolardi. Har yozuv bir marta beriladi (bir xil raqamli ikki hujjat).
     */
    private static AdCommit takeFree(Map<String, Deque<AdCommit>> free, MsGoodsDoc d, Map<String, String> params) {
        Deque<AdCommit> q = free.get(commitKey(commitHead(d), d.date(), d.sumTiyin()));
        if (q == null) return null;
        Long project = params.containsKey("project") ? Long.valueOf(params.get("project")) : null;
        for (Iterator<AdCommit> it = q.iterator(); it.hasNext(); ) {
            AdCommit c = it.next();
            if (Objects.equals(c.projectId(), project)) { it.remove(); return c; }
        }
        return null;
    }

    private static LocalDate minDate(List<MsGoodsDoc> docs, LocalDate fallback) {
        return docs.stream().map(MsGoodsDoc::date).filter(Objects::nonNull).min(Comparator.naturalOrder()).orElse(fallback);
    }

    private static LocalDate maxDate(List<MsGoodsDoc> docs, LocalDate fallback) {
        return docs.stream().map(MsGoodsDoc::date).filter(Objects::nonNull).max(Comparator.naturalOrder()).orElse(fallback);
    }

    private Map<String, String> commitParams(AdeskRun r, ProdCtx pc, MsGoodsDoc d) {
        Long le = r.orgLe.get(d.orgId());
        if (le == null) throw new IllegalStateException("yuridik shaxs Adesk'da yo'q");
        Long ctr = contractorFor(r, d.agentType(), d.agentId(), d.orgId(), true);
        if (ctr == null) throw new IllegalStateException("kontragent sifatida tashkilotning o'zi turibdi — MoySklad'da xaridor/yetkazuvchini tanlang");
        Map<String, String> p = new LinkedHashMap<>();
        p.put("amount", som(d.sumTiyin()).toPlainString());
        p.put("type", AdeskMsReader.GOODS_ENTITIES.get(d.entity()));
        p.put("date", d.date().toString());
        p.put("contractor", String.valueOf(ctr));
        p.put("legal_entity", String.valueOf(le));
        p.put("currency", cfg.currency());
        // 2026-10-10: otgruzka/priyomka ham operatsiyalar kabi «Asosiy» proyektida — proyekt sahifasida (Отгрузки, Выручка) ko'rinsin
        // 2026-11-04: yetkazuvchiga qaytarish tushum emas: proyektli «out» Adesk Выручка'siga kiradi, proyektsizi faqat ombor va kontragent qarzini o'zgartiradi
        if (r.projectId != null && !"purchasereturn".equals(d.entity())) p.put("project", String.valueOf(r.projectId));
        p.put("description", commitDesc(d));
        // Adesk bitta hujjatda bir xil tovarni ikki qatorda qabul qilmaydi («identichnym id») — bir tovar qatorlari birlashtiladi:
        // soni yig'iladi, narx = jami summa / jami son (hujjat summasi o'zgarmaydi)
        Map<String, double[]> merged = new LinkedHashMap<>();   // "type:id" → {son, summa(tiyin)}
        Map<String, MsPos> first = new LinkedHashMap<>();
        for (MsPos ps : d.positions()) {
            if (!"product".equals(ps.assortmentType()) && !"service".equals(ps.assortmentType()))
                throw new IllegalStateException("pozitsiya turi qo'llanmaydi: " + ps.assortmentType());
            String k = ps.assortmentType() + ":" + ps.assortmentId();
            double[] a = merged.computeIfAbsent(k, x -> new double[2]);
            a[0] += ps.quantity();
            a[1] += ps.quantity() * ps.priceTiyin();
            first.putIfAbsent(k, ps);
        }
        int i = 0;
        for (var e : merged.entrySet()) {
            MsPos ps = first.get(e.getKey());
            double q = e.getValue()[0];
            long avg = q == 0 ? ps.priceTiyin() : Math.round(e.getValue()[1] / q);
            if (q != 0 && Math.abs(e.getValue()[1] / q - avg) > 0.0001)   // butun tiyinga bo'linmasa — 4 xonagacha aniq narx
                p.put("product-" + i + "-price", BigDecimal.valueOf(e.getValue()[1] / q / 100).setScale(4, java.math.RoundingMode.HALF_UP).stripTrailingZeros().toPlainString());
            else p.put("product-" + i + "-price", som(avg).toPlainString());
            Long pid = productFor(r, pc, ps.assortmentType(), ps.assortmentId());
            p.put("product-" + i + "-product_id", String.valueOf(pid));
            p.put("product-" + i + "-quantity", qty(q));
            i++;
        }
        return p;
    }

    /**
     * Majburiyat izohi: «MS Отгрузка №14998 · Карз перечисление · <MoySklad kommentariyasi>» (2026-10-10 user talabi: Adesk'da
     * status yo'q — kommentariya oldidan MoySklad statusi). Bo'lmaganlari tushib qoladi. Max 510; belgi («MS … №») kesilmaydi.
     */
    static String commitDesc(MsGoodsDoc d) {
        String head = "MS " + ruName(d.entity()) + " №" + d.number();
        String state = d.state() == null ? "" : d.state().trim();
        String s = head + (state.isEmpty() ? "" : " · " + state);
        if (d.currencyIso() != null && !d.currencyIso().isBlank())   // valyutadagi hujjat — so'mga qaysi kurs bilan o'girilgani
            s += " · " + som(d.origTiyin()).stripTrailingZeros().toPlainString() + " " + d.currencyIso()
                    + " × " + BigDecimal.valueOf(d.rate()).stripTrailingZeros().toPlainString();
        String note = d.description() == null ? "" : d.description().replaceAll("\\s+", " ").trim();
        if (note.isEmpty()) return s.length() > 510 ? s.substring(0, 510) : s;
        int room = 510 - s.length() - 3;
        if (room <= 1) return s.length() > 510 ? s.substring(0, 510) : s;
        if (note.length() > room) note = note.substring(0, room - 1) + "…";
        return s + " · " + note;
    }

    /** true — o'chdi yoki Adesk'da allaqachon yo'q («Не удается найти»); false — boshqa xato (majburiyat Adesk'da qolgan). */
    private boolean dropCommit(long id) {
        try { ad.removeCommitment(id); return true; }
        catch (AdeskException e) {
            if (e.fatal) throw e;
            if (e.getMessage() != null && e.getMessage().contains("Не удается найти")) return true;
            log.warn("Adesk majburiyati {} o'chirilmadi: {}", id, e.getMessage());
            return false;
        }
    }

    private void removeCommit(AdeskRun r, AdeskLink l) {
        if (!dropCommit(l.getAdeskId())) {   // Adesk'da qoldi — bog'lanish saqlanadi, ⚠️ Xatolar'da ko'rinadi, keyingi yurishda yana uriniladi
            l.setStatus(ERROR); l.setError("MoySklad'da o'chirilgan, Adesk'dan majburiyat o'chirilmadi");
            save(r, l);
            r.inc("cm.error");
            return;
        }
        l.setStatus(DELETED); l.setError(null);
        save(r, l);
        r.inc("cm.removed");
    }

    private void commitOk(AdeskRun r, MsGoodsDoc d, AdeskLink l, long id, String hash) {
        if (l == null) l = AdeskLink.builder().kind(COMMIT).msKey(d.id()).build();
        l.setAdeskId(id); l.setHash(hash); l.setStatus(OK); l.setError(null);
        l.setName(d.number()); l.setMsType(d.entity()); l.setDocDate(d.date()); l.setSumTiyin(d.sumTiyin());
        save(r, l);
    }

    private void commitErr(AdeskRun r, MsGoodsDoc d, AdeskLink l, String msg) {
        if (l == null) l = AdeskLink.builder().kind(COMMIT).msKey(d.id()).build();
        l.setStatus(ERROR); l.setError(msg);
        l.setName(d.number()); l.setMsType(d.entity()); l.setDocDate(d.date()); l.setSumTiyin(d.sumTiyin());
        save(r, l);
        r.inc("cm.error");
    }

    /* ==================== bog'lanishlar ==================== */

    Map<String, AdeskLink> links(AdeskRun r, String kind) {
        Map<String, AdeskLink> m = r.links(kind);
        if (m == null) {
            m = new HashMap<>();
            for (AdeskLink l : repo.findByKind(kind)) m.put(l.getMsKey(), l);
            r.putLinks(kind, m);
        }
        return m;
    }

    /** Bog'langan va o'chirilmagan (Adesk'da obyekt bor deb hisoblanadi; ERROR — oxirgi yangilash o'tmagan). */
    public static boolean linked(AdeskLink l) {
        return l != null && l.getAdeskId() != null && !DELETED.equals(l.getStatus()) && !SKIP.equals(l.getStatus());
    }

    private static Set<Long> usedIds(Map<String, AdeskLink> m) {
        Set<Long> s = new HashSet<>();
        for (AdeskLink l : m.values()) if (linked(l)) s.add(l.getAdeskId());
        return s;
    }

    AdeskLink save(AdeskRun r, AdeskLink l) {
        l.setUpdatedAt(Instant.now());
        AdeskLink s = repo.save(l);
        links(r, s.getKind()).put(s.getMsKey(), s);
        return s;
    }

    AdeskLink ok(AdeskRun r, String kind, String key, long adeskId, String name, String hash) {
        AdeskLink l = links(r, kind).get(key);
        if (l == null) l = AdeskLink.builder().kind(kind).msKey(key).build();
        l.setAdeskId(adeskId); l.setName(cut(name)); l.setHash(hash); l.setStatus(OK); l.setError(null);
        return save(r, l);
    }

    private void err(AdeskRun r, String kind, String key, String name, String msg) {
        AdeskLink l = links(r, kind).get(key);
        if (l == null) l = AdeskLink.builder().kind(kind).msKey(key).build();
        l.setName(cut(name)); l.setStatus(ERROR); l.setError(msg);
        save(r, l);
        r.inc("err." + kind);
        log.warn("Adesk {} {} ({}): {}", kind, key, name, msg);
    }

    private LocalDateTime cursor(String stage) {
        try { return cfg.get(AdeskConfig.CURSOR + stage).map(LocalDateTime::parse).orElse(null); }
        catch (Exception e) { return null; }
    }

    private void setCursor(String stage, LocalDateTime t) { cfg.set(AdeskConfig.CURSOR + stage, t.toString()); }

    /** Davr boshi o'zgarganda — keyingi yurish hammasini qaytadan solishtirsin. */
    public void resetCursors() {
        for (String s : List.of("contractor", "product", "money", "commit")) cfg.set(AdeskConfig.CURSOR + s, "");
    }

    /* ==================== yordamchilar ==================== */

    static BigDecimal som(long tiyin) { return BigDecimal.valueOf(tiyin, 2); }

    public static long tiyin(BigDecimal som) {
        return som == null ? 0 : som.movePointRight(2).setScale(0, java.math.RoundingMode.HALF_UP).longValue();
    }

    static String qty(double q) { return BigDecimal.valueOf(q).stripTrailingZeros().toPlainString(); }

    static String norm(String s) {
        return s == null ? "" : s.toLowerCase().replace('ё', 'е').replaceAll("[\"'«»`]", "").replaceAll("\\s+", " ").trim();
    }

    static String digits(String s) { return s == null ? "" : s.replaceAll("\\D", ""); }

    private static String cut(String s) { return s == null ? null : s.length() > 300 ? s.substring(0, 300) : s; }

    static String sha(String... parts) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-1");
            for (String p : parts) { md.update((p == null ? "∅" : p).getBytes(StandardCharsets.UTF_8)); md.update((byte) 1); }
            return HexFormat.of().formatHex(md.digest());
        } catch (Exception e) { throw new IllegalStateException(e); }
    }
}
