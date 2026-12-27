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
import uz.kassa.service.moysklad.MsAuthException;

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
    /** 🤖 avtomat 📝 (ixtiyoriy): MoySklad audit'i — korrektirovka sanasi va raqami. Konstruktorda emas: ~10 test fayli 5 argumentli. */
    private MsAuditReader auditReader;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setAudit(MsAuditReader a) { this.auditReader = a; }

    private static final int BATCH = 50;
    private static final long OVERLAP_MIN = 15;
    private static final String OTHER_EXPENSE = "Прочие расходы";
    private static final JsonNodeFactory JN = JsonNodeFactory.instance;

    /** Barcha bosqichlar. Fatal Adesk xatosi (token/obuna) — {@link AdeskException} tashqariga chiqadi. */
    public void run(AdeskRun r) {
        if (fenced(r, true)) return;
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
        stepOr403(r, "kontragentlar", () -> contractors(r));
        stepOr403(r, "tovar va xizmatlar", () -> products(r));
        step(r, "pul hujjatlari", () -> money(r));
        step(r, "korrektirovkalar", () -> adjustments(r));   // B4: faqat to'liq yurishda va muzlatilgan bo'lsa ishlaydi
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

    /**
     * Ro'yxati 403 bo'lishi mumkin bo'lgan bosqich (kontragentlar, tovarlar): 403 — faqat shu bosqich o'tkazib yuboriladi (kursori joyida,
     * kursor bosqich oxirida yoziladi), qolganlari davom etadi. 401 — butun yurish to'xtaydi. Yuridik shaxs, hisob, statya ro'yxatlari
     * esa majburiy — ular 403 bo'lsa yurish to'xtaydi (hisobsiz har hujjat «xato» bo'lib ketardi).
     */
    private void stepOr403(AdeskRun r, String name, Runnable body) {
        try { step(r, name, body); }
        catch (MsAuthException e) {
            if (!e.forbidden()) throw e;
            r.forbidden.add(e.entity());
            r.note("MoySklad ruxsat bermadi (403): " + e.entity() + " — «" + name + "» bosqichi o'tkazib yuborildi");
        }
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

    /**
     * B2.2 (AUDIT §2): nusxa himoyasi majburiyatlarni ham sanaydi — 4 384 ta takror aynan majburiyatlar edi, staleInstance esa faqat
     * pul operatsiyalarini ko'rardi. Bot formatidagi («MS Отгрузка №…») otgruzka/priyomka yozuvlaridan bog'lanmagani 3% dan ko'p
     * (va kamida 5 ta) bo'lsa — to'xtash. Adesk pul operatsiyasi asosida o'zi yaratgan yozuvlar (isShipment=false) sanalmaydi.
     */
    public String staleCommitments() {
        if (cfg.fenceOff()) return null;
        Set<Long> linkedIds = new HashSet<>();
        for (AdeskLink l : repo.findByKind(COMMIT)) if (linked(l)) linkedIds.add(l.getAdeskId());
        long total = 0, free = 0;
        for (AdCommit c : ad.commitments(cfg.start(), cfg.today())) {
            if (!c.shipment() || goodsHead(c.description()) == null) continue;
            total++;
            if (!linkedIds.contains(c.id())) free++;
        }
        if (free < 5 || free * 100 <= total * 3) return null;
        return "Adesk'da bog'lanmagan otgruzka/priyomka yozuvlari: " + free + " ta (jami " + total + ", 3% dan ko'p). "
                + "Boshqa bot nusxasi yaratgan bo'lishi mumkin, shuning uchun Adesk'ka hech narsa yozilmadi. "
                + "Tekshiring: 📒 Adesk → 🧹 Ortiqcha yozuvlar; baza qonuniy tiklangan bo'lsa: ⚙️ Sozlamalar → 🛡 Nusxa himoyasi";
    }

    /** B2.7: ommaviy o'chirish tasdig'i — «adesk.massDeleteOk.&lt;kind&gt;» = tasdiqlangan son (bir marta ishlatiladi). */
    public static final String MASS_OK = "adesk.massDeleteOk.";

    /**
     * B2.7: bir yurishda o'chirish max(20, 1%) dan oshsa bajarilmaydi — Telegram'da tasdiq so'raladi (AdeskRunner). Chala yoki xato
     * o'qilgan ro'yxat (401 dagi «bo'sh ro'yxat» kabi) Adesk'ni bo'shatib yubormasin. Tasdiqlangan son ≥ rejadagi — bajariladi.
     */
    boolean allowRemoval(AdeskRun r, String kind, int planned, long linkedCount) {
        int limit = (int) Math.max(20, linkedCount / 100);
        if (planned <= limit) return true;
        if (approved(kind) >= planned) {
            cfg.set(MASS_OK + kind, "");
            r.approvalsUsed.add(kind);
            r.note("Tasdiqlangan ommaviy o'chirish: " + planned + " ta (" + kind + ")");
            return true;
        }
        r.massDelete.put(kind, new int[]{planned, limit});
        r.note("O'chirish to'xtatildi: " + planned + " ta (" + kind + ", chegara " + limit + ") — Telegram'da tasdiq so'raldi");
        log.warn("Adesk: {} ta {} o'chirilishi kerak (chegara {}) — tasdiq kutilmoqda", planned, kind, limit);
        return false;
    }

    /** Tasdiq amal qilish muddati: ✅ bosilgandan keyin shu vaqt ichida (tasdiq zahoti to'liq sinxron boshlanadi). */
    static final long APPROVAL_TTL_MS = 2 * 3_600_000L;

    /** Amaldagi tasdiqlangan son («son|vaqt»); eskirgan yoki noto'g'ri — 0 (eski ✅ keyingi xato o'qishga ruxsat bo'lmasin). */
    private long approved(String kind) { return approvedCount(cfg, kind); }

    static long approvedCount(AdeskConfig cfg, String kind) {
        String v = cfg.get(MASS_OK + kind).orElse("").trim();
        int bar = v.indexOf('|');
        if (bar <= 0) return 0;
        try {
            long n = Long.parseLong(v.substring(0, bar).trim()), at = Long.parseLong(v.substring(bar + 1).trim());
            return System.currentTimeMillis() - at <= APPROVAL_TTL_MS ? n : 0;
        } catch (NumberFormatException e) { return 0; }
    }

    /** To'liq yurish tasdiqni ishlatmagan bo'lsa ham — tozalanadi: tasdiq faqat o'zi uchun berilgan yurishga tegishli. */
    private void dropUnusedApproval(AdeskRun r, String kind) {
        if (r.approvalsUsed.contains(kind)) return;
        if (cfg.get(MASS_OK + kind).filter(v -> !v.isBlank()).isPresent()) cfg.set(MASS_OK + kind, "");
    }

    private static long linkedCount(Map<String, AdeskLink> m) {
        return m.values().stream().filter(AdeskSyncService::linked).count();
    }

    /** Eskirgan bazada yurish hech narsaga tegmay to'xtaydi. */
    private boolean fenced(AdeskRun r) { return fenced(r, false); }

    /** Majburiyatlar himoyasi natijasi: butun davr ro'yxati (~100 sahifa) har 10 daqiqada o'qilmasin — 1 soat, to'liq yurishda har doim yangi. */
    private volatile long commitFenceAt = 0;
    private volatile String commitFenceWhy;
    static final long COMMIT_FENCE_TTL_MS = 3_600_000L;

    /** commitments=true — majburiyatlar ham sanaladi (to'liq ro'yxat o'qiladi; tezkor Adesk → MoySklad'da emas). */
    private boolean fenced(AdeskRun r, boolean commitments) {
        String why = staleInstance();
        if (why == null && commitments) {
            if (r.full || commitFenceAt == 0 || System.currentTimeMillis() - commitFenceAt > COMMIT_FENCE_TTL_MS || commitFenceWhy != null) {
                commitFenceWhy = staleCommitments();
                commitFenceAt = System.currentTimeMillis();
            }
            why = commitFenceWhy;
        }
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

    /**
     * «Asosiy» proyekt id'si (nom bo'yicha); ro'yxatda bunday nom bo'lmasa — eslatma va proyektsiz.
     * 2026-12-03: ro'yxatning o'zi o'qilmasa (5xx / tarmoq, qayta urinishlardan keyin) — yurish to'xtaydi, hech narsa yozilmaydi.
     * Avval xato yutilardi: projectId=null → har hujjat xeshi o'zgarib, hamma otgruzka «Asosiy»siz qayta yaratilardi (Adesk Выручка ≈ 0).
     */
    Long resolveProject(AdeskRun r) {
        String name = cfg.project();
        if (name == null || name.equals("-")) return null;
        List<AdeskClient.AdProject> list;
        try { list = ad.projects(); }
        catch (AdeskException e) {
            if (e.fatal) throw e;   // token / obuna / ADESK_HOST — o'z matni bilan
            throw new AdeskException(e.http, e.code, "Adesk proyektlari o'qilmadi (" + e.getMessage() + ") — «" + name
                    + "»siz yozilmasin deb sinxron to'xtatildi, keyingi yurishda qayta uriniladi. Proyektsiz ishlash kerak bo'lsa: sozlama adesk.project = -",
                    false);
        }
        for (AdeskClient.AdProject p : list) if (norm(p.name()).equals(norm(name))) return p.id();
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
        boolean opTried = false;   // openings() null qaytarsa (403) — qayta-qayta o'qilmasin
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
                    if (!opTried) { opening = openings(r); opTried = true; }
                    Long wantL = openingOf(opening, a.key(), r);   // null — 403, noma'lum
                    long want = wantL == null ? 0L : wantL;
                    AdAccount m = ads.stream().filter(x -> !used.contains(x.id()) && (norm(x.name()).equals(norm(name))
                            || (norm(x.name()).equals(norm(a.rawName())) && Objects.equals(x.legalEntityId(), le)))).findFirst().orElse(null);
                    if (m == null) {
                        m = ad.createBankAccount(name, cfg.currency(), le, type, a.number(), a.bankName(), som(want), od);
                        r.inc("acc.created");
                    } else {
                        r.inc("acc.linked");
                        if (wantL != null && (tiyin(m.initialAmount()) != want || !od.equals(m.initialDate()))) {
                            ad.updateBankAccount(m.id(), m.name(), le, type, som(want), od);
                            r.inc("acc.opening");
                        }
                    }
                    used.add(m.id());
                    AdeskLink s = ok(r, ACCOUNT, a.key(), m.id(), name, wantL == null ? null : String.valueOf(want));
                    s.setAccountKey(a.key());
                    repo.save(s);
                    cur = m;
                } else {
                    // Bog'langan hisob: nomi MoySklad nomiga, yuridik shaxsi tashkilotiga moslanadi (user qarori 2026-10-05),
                    // to'liq yurishda boshlang'ich qoldiq tekshiriladi. Turi (naqd/bank) Adesk'dagicha qoladi.
                    boolean rename = !norm(cur.name()).equals(norm(name)) || (cur.legalEntityId() != null && !cur.legalEntityId().equals(le));
                    if (rename || r.full) {
                        if (!opTried) { opening = openings(r); opTried = true; }
                        Long wantL = openingOf(opening, a.key(), r);   // null — 403: qoldiqqa tegilmaydi
                        // 2026-12-03: muzlatilmagan holatda farq boshlang'ich qoldiq bilan YOPILMAYDI — bot avval yozgan qiymat (iz) saqlanadi,
                        // qayta hisob boshqacha bo'lsa ⚠️ eslatma (davr ichidagi korrektirovka yoki davrdan chiqqan hujjat). Avval har to'liq
                        // sinxronda qayta yozilardi: «Касса · 001 NSB» 54 845 000 → 264 479 (31.10 dagi −54 580 521 korrektirovkasi singib ketdi).
                        Long kept = cfg.openingFrozen() ? null : longOrNull(l.getHash());
                        if (wantL != null && kept != null && !kept.equals(wantL)) {
                            r.inc("acc.openingDiff");
                            long d = wantL - kept;
                            r.note("⚠️ «" + name + "»: boshlang'ich qoldiq qayta hisobda " + uz.kassa.bot.TextUtil.fmtTiyin(wantL) + ", Adesk'da "
                                    + uz.kassa.bot.TextUtil.fmtTiyin(kept) + " — farq " + (d < 0 ? "−" : "+") + uz.kassa.bot.TextUtil.fmtTiyin(Math.abs(d))
                                    + " so'm (davr ichidagi korrektirovka yoki davrdan chiqqan hujjat). Qoldiq o'zgartirilmadi — 🧊 Muzlatish kerak");
                            wantL = kept;
                        }
                        boolean openDiff = wantL != null && (tiyin(cur.initialAmount()) != wantL || !od.equals(cur.initialDate()));
                        if (rename || openDiff) {
                            BigDecimal amt = wantL != null ? som(wantL) : cur.initialAmount() == null ? BigDecimal.ZERO : cur.initialAmount();
                            LocalDate at = wantL != null || cur.initialDate() == null ? od : cur.initialDate();
                            ad.updateBankAccount(cur.id(), name, le, adType(cur, type), amt, at);
                            if (rename) { r.inc("acc.renamed"); r.note("Hisob: «" + cur.name() + "» → «" + name + "»"); }
                            if (openDiff) r.inc("acc.opening");
                            if (wantL != null) l.setHash(String.valueOf(wantL));
                            l.setName(name);
                            save(r, l);
                        } else if (wantL != null && longOrNull(l.getHash()) == null) {
                            // 2026-12-03: Adesk allaqachon to'g'ri — lekin qiymat izga yozilmagan edi: 🧊 ekranida «—» (noma'lum) turardi
                            // va muzlatish rad etilardi. Endi to'liq sinxron uni yozib qo'yadi (Adesk'ka so'rov ketmaydi).
                            l.setHash(String.valueOf(wantL));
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

    /**
     * Davr boshidagi qoldiq har hisob uchun: joriy qoldiq − (davr boshidan bugungacha harakat). TIYIN.
     * null — hisoblab bo'lmaydi (biror pul turi yoki qoldiq hisoboti 403): Adesk'dagi boshlang'ich qoldiqqa tegilmaydi.
     */
    private Map<String, Long> openings(AdeskRun r) {
        if (!r.openingsBlocked && (r.balances == null || r.allMoney == null)) snapshot(r);
        Map<String, Long> out = null;
        if (!r.openingsBlocked) {
            out = new HashMap<>(r.balances);
            for (MsMoneyDoc d : r.allMoney) if (d.applicable()) out.merge(d.accountKey(), -d.signedTiyin(), Long::sum);
            // B4: Adesk'ka yozilgan korrektirovkalar ham harakat — muzlatish bekor qilinsa ham ikki marta sanalmasin
            for (AdeskLink l : links(r, ADJUST).values())
                if (linked(l) && l.getAccountKey() != null && l.getSumTiyin() != null) out.merge(l.getAccountKey(), -l.getSumTiyin(), Long::sum);
        }
        // B4: muzlatilgan qiymat ustun — davr ichidagi korrektirovka boshlang'ich qoldiqqa singib ketmaydi (alohida operatsiya bo'ladi)
        if (cfg.openingFrozen()) {
            Map<String, Long> f = frozenOpenings(r);
            if (out == null) out = f.isEmpty() ? null : new HashMap<>(f);
            else out.putAll(f);
        }
        return out;
    }

    /** B4: muzlatilgan boshlang'ich qoldiqlar — ACCOUNT bog'lanishining hash'i (tiyin). */
    private Map<String, Long> frozenOpenings(AdeskRun r) {
        Map<String, Long> m = new HashMap<>();
        for (AdeskLink l : links(r, ACCOUNT).values()) {
            if (!linked(l) || l.getHash() == null) continue;
            try { m.put(l.getMsKey(), Long.parseLong(l.getHash().trim())); } catch (NumberFormatException ignored) { }
        }
        return m;
    }

    /** Hisobning boshlang'ich qoldig'i: ro'yxatda bor — o'sha; yo'q — 0 (to'liq hisoblangan bo'lsa) yoki noma'lum (403, faqat muzlatilganlar). */
    /**
     * 7-band: davr boshidan oldinga ko'chirilgan pul hujjati Adesk'dan olindi — bu tushuntirilgan farq: 31.08 qoldig'i hujjat summasiga
     * o'zgaradi. Muzlatilmagan holatda hisob izi (bot yozgan boshlang'ich qoldiq) shu summaga suriladi — keyingi to'liq yurishda Adesk'ka
     * yoziladi va «🧊 Muzlatish kerak» ogohlantirishi chiqmaydi. Muzlatilganda tegilmaydi — farqni korrektirovka bosqichi yozadi.
     */
    private void shiftOpenings(AdeskRun r, List<MsMoneyDoc> moved) {
        if (moved.isEmpty() || cfg.openingFrozen()) return;
        Map<String, AdeskLink> A = links(r, ACCOUNT);
        for (MsMoneyDoc d : moved) {
            AdeskLink a = A.get(d.accountKey());
            Long kept = a == null ? null : longOrNull(a.getHash());
            if (kept == null) continue;
            long s = d.signedTiyin();
            a.setHash(String.valueOf(kept + s));
            save(r, a);
            r.inc("acc.openingShift");
            r.note("«" + (a.getName() == null ? d.accountKey() : a.getName()) + "»: MS " + ruName(d.entity()) + " №" + d.number() + " davr boshidan oldinga ko'chirildi ("
                    + d.date().format(java.time.format.DateTimeFormatter.ofPattern("dd.MM.yyyy")) + ") — boshlang'ich qoldiq "
                    + (s < 0 ? "−" : "+") + uz.kassa.bot.TextUtil.fmtTiyin(Math.abs(s)) + " so'mga o'zgaradi (keyingi to'liq sinxronda)");
        }
    }

    /** Hisob bog'lanishi izi — bot oxirgi yozgan boshlang'ich qoldiq (tiyin); izsiz yoki son emas — null. */
    static Long longOrNull(String s) {
        if (s == null || s.isBlank()) return null;
        try { return Long.parseLong(s.trim()); } catch (NumberFormatException e) { return null; }
    }

    private static Long openingOf(Map<String, Long> opening, String key, AdeskRun r) {
        if (opening == null) return null;
        Long v = opening.get(key);
        return v != null ? v : r.openingsBlocked ? null : 0L;
    }

    /** Qoldiq va hujjatlarni bir suratda o'qish (oradagi yangi hujjat boshlang'ich qoldiqni siljitmasin). */
    private void snapshot(AdeskRun r) {
        try {
            AdeskMsReader.MoneySnap s = msr.moneySnapshot(cfg.start(), cfg.today(), r.currencies);
            r.allMoney = s.docs();
            r.balances = s.balances();
            r.snapshotStable = s.stable();
            if (!s.stable()) r.note("MoySklad'da pul harakati to'xtamadi — boshlang'ich qoldiq keyingi to'liq sinxronda qayta tekshiriladi");
        } catch (MsPartialRead p) {   // 403: o'qilgan turlar ishlaydi, qoldiq hisoblanmaydi (to'liq bo'lmagan hujjatlar bilan noto'g'ri chiqadi)
            r.allMoney = p.docs();
            r.balances = null;
            r.openingsBlocked = true;
            r.forbidden.addAll(p.entities());
            r.note("MoySklad ruxsat bermadi (403): " + String.join(", ", p.entities()) + " — shu bo'lim o'tmadi, boshlang'ich qoldiqlar o'zgartirilmadi");
        } catch (MsAuthException e) {
            if (!e.forbidden()) throw e;
            r.balances = null;
            r.openingsBlocked = true;
            r.forbidden.add(e.entity());
            r.note("MoySklad ruxsat bermadi (403): " + e.entity() + " — boshlang'ich qoldiqlar o'zgartirilmadi");
        }
    }

    /* ==================== 6a. korrektirovkalar (B4, E2) ==================== */

    private static final java.time.format.DateTimeFormatter RU_DATE = java.time.format.DateTimeFormatter.ofPattern("dd.MM.yyyy");

    /**
     * Har to'liq sinxronda (boshlang'ich qoldiq muzlatilgan bo'lsa) har hisob uchun:
     * {@code delta = MS qoldig'i − (muzlatilgan boshlang'ich + MS pul hujjatlari) − (avval yozilgan korrektirovkalar)}.
     * delta ≠ 0 — Adesk'da «Корректировка остатков» operatsiyasi (importedId «msadj:&lt;hisob&gt;:&lt;sana&gt;», bog'lanish ADJUST).
     * Ma'lum korrektirovka (🧊 ekranida kiritilgan sana va №) o'sha sana/raqam bilan, qolgan farq — aniqlangan kun bilan. Ikkinchi
     * yurishda delta = 0, takror bo'lmaydi. Qoldiq o'qish davomida o'zgargan bo'lsa (snapshot beqaror) — keyinga qoldiriladi.
     */
    void adjustments(AdeskRun r) {
        if (!r.full) return;
        int n0 = r.notes.size();
        try { adjustmentsFull(r); }
        finally { saveAdjLog(r, n0); }
    }

    /** Korrektirovka bosqichi eslatmalari (shu yurish) — MCP adesk_ms_corrections ertasiga ham ko'rsatsin (lastRun har 10 daqiqada almashadi). */
    private void saveAdjLog(AdeskRun r, int n0) {
        if (!cfg.openingFrozen()) return;
        List<String> mine;
        synchronized (r.notes) { mine = new ArrayList<>(r.notes.subList(Math.min(n0, r.notes.size()), r.notes.size())); }
        String mode = cfg.autoAdj() == null ? "off" : cfg.autoAdj();
        StringBuilder head = new StringBuilder().append(r.startedAt).append(" · rejim: ").append(mode)
                .append(" · audit: ").append(auditReader == null ? "yo'q" : "bor")
                .append(" · hisoblar: ").append(r.get("adj.checked")).append(" · farqli: ").append(r.get("adj.diff"));
        // eslatmalar 40 ta bilan cheklangan — sarlavha ulardan qat'i nazar nima bo'lganini aytadi
        new TreeMap<>(r.stats).forEach((key, v) -> {
            if (key.startsWith("adj.") && !key.equals("adj.checked") && !key.equals("adj.diff")) head.append(" · ").append(key).append('=').append(v);
        });
        String text = head + "\n" + (mine.isEmpty() ? "Eslatma yo'q" : String.join("\n", mine));
        cfg.set(AdeskConfig.AUTO_ADJ_LOG, text.length() > 3500 ? text.substring(0, 3499) + "…" : text);
    }

    private void adjustmentsFull(AdeskRun r) {
        restoreAdjustments(r);   // Adesk'da o'chirilgan/o'zgartirilgan korrektirovka — boshqa MoySklad yozuvlari kabi tiklanadi
        if (!cfg.openingFrozen()) return;
        if (r.openingsBlocked || r.balances == null || r.allMoney == null) {
            r.note("Korrektirovka tekshirilmadi — MoySklad qoldig'i yoki pul hujjatlari to'liq o'qilmadi");
            return;
        }
        if (!r.snapshotStable) {
            r.note("Korrektirovka keyingi to'liq sinxronda — o'qish paytida MoySklad'da pul harakati bo'ldi");
            return;
        }
        Map<String, Long> frozen = frozenOpenings(r);
        Map<String, Long> docs = new HashMap<>();
        for (MsMoneyDoc d : r.allMoney) if (d.applicable()) docs.merge(d.accountKey(), d.signedTiyin(), Long::sum);
        Map<String, AdeskLink> J = links(r, ADJUST);
        // yozilgan (OK) va yozilishi kutilayotgan (ERROR — javob yo'qolgan bo'lishi mumkin) korrektirovkalar: ikkinchisi takror yaratilmasin
        Map<String, Long> done = new HashMap<>();
        for (AdeskLink l : J.values())
            if ((linked(l) || pendingAdj(l)) && l.getAccountKey() != null && l.getSumTiyin() != null) done.merge(l.getAccountKey(), l.getSumTiyin(), Long::sum);
        for (AdeskLink l : new ArrayList<>(J.values())) {   // avval kutilayotganlar — Adesk'da topilsa bog'lanadi, bo'lmasa o'sha kalit bilan qayta
            if (r.stopped()) return;
            Long acc = pendingAdj(l) ? r.account.get(l.getAccountKey()) : null;
            if (acc != null) writeAdjustment(r, acc, l.getAccountKey(), l.getDocDate(), l.getHash(), l.getSumTiyin(), l.getMsKey(), true);
        }
        List<AdeskOpeningService.KnownAdj> known = AdeskOpeningService.parseKnown(cfg.get(AdeskConfig.KNOWN_ADJ).orElse(""));
        Set<String> off = cfg.offAccounts();
        String mode = cfg.autoAdj();
        AutoAdj auto = mode == null || "off".equals(mode) ? null : new AutoAdj(mode, autoSince(cfg));
        for (var e : new TreeMap<>(r.account).entrySet()) {
            if (r.stopped()) return;
            String k = e.getKey();
            Long opening = frozen.get(k);
            if (off.contains(k) || opening == null) continue;
            long delta = r.balances.getOrDefault(k, 0L) - opening - docs.getOrDefault(k, 0L) - done.getOrDefault(k, 0L);
            r.inc("adj.checked");
            if (delta != 0) r.inc("adj.diff");
            delta = syncKnownChanges(r, e.getValue(), k, J, known, delta);
            delta = adoptUndated(r, e.getValue(), k, J, known, delta);
            if (delta != 0 && auto != null) delta = autoLabel(r, e.getValue(), k, J, known, delta, auto);
            if (delta == 0) continue;
            for (AdeskOpeningService.KnownAdj ka : known) {
                if (!ka.accountKey().equals(k) || linked(J.get(ka.key())) || pendingAdj(J.get(ka.key()))) continue;
                // farqqa mos keladigan bo'lsagina (ishorasi bir xil, farqdan katta emas): minus unutilgan yoki noto'g'ri summa ±X juftlik bermasin
                if (Long.signum(ka.signedTiyin()) != Long.signum(delta) || Math.abs(ka.signedTiyin()) > Math.abs(delta)) {
                    r.note("Ma'lum korrektirovka №" + ka.number() + " (" + som(ka.signedTiyin()).toPlainString() + ") farqqa mos kelmadi (farq "
                            + som(delta).toPlainString() + ") — yozilmadi, 🧊 ekranida tekshiring");
                    continue;
                }
                if (writeAdjustment(r, e.getValue(), k, ka.date(), ka.number(), ka.signedTiyin(), ka.key(), true)) delta -= ka.signedTiyin();
            }
            if (delta == 0) continue;
            String key = "msadj:" + k + ":" + cfg.today();
            for (int n = 2; linked(J.get(key)); n++) key = "msadj:" + k + ":" + cfg.today() + ":" + n;
            writeAdjustment(r, e.getValue(), k, cfg.today(), "", delta, key, true);
        }
        // bosqich oxirigacha yetdi: keyingi audit oynasi shu yurish boshidan (o'qish shu paytdagi MoySklad holati)
        cfg.set(AdeskConfig.AUTO_ADJ_FROM, r.startedAt.toString());
    }

    /* ==================== 🤖 avtomat 📝 (2026-12-04) ==================== */

    /** Bitta yurish uchun: rejim, audit oynasi boshi, audit holatlari (bir marta, kerak bo'lganda o'qiladi), ishlatilgan korrektirovkalar. */
    private static final class AutoAdj {
        final String mode;
        final LocalDateTime since;
        List<MsAuditReader.MsAdjState> states;
        String failed;
        final Set<String> used = new HashSet<>();
        AutoAdj(String mode, LocalDateTime since) { this.mode = mode; this.since = since; }
    }

    private record AutoCand(String rule, MsAuditReader.MsAdjState s, AdeskOpeningService.KnownAdj ka) {}

    /** Audit oynasi boshi: oxirgi tugagan korrektirovka bosqichi; birinchi marta — oxirgi muvaffaqiyatli to'liq sinxron. */
    public static LocalDateTime autoSince(AdeskConfig cfg) {
        for (String key : List.of(AdeskConfig.AUTO_ADJ_FROM, AdeskConfig.LAST_FULL_OK)) {
            String v = cfg.get(key).orElse("").trim();
            if (v.isEmpty()) continue;
            try { return LocalDateTime.parse(v); } catch (Exception ignored) { }
        }
        return null;
    }

    /**
     * 2026-12-04 (user: «қўлда иш қолмасин», Б): hisobdagi tushuntirilmagan farq MoySklad audit'idagi BITTA korrektirovkaga aniq teng
     * bo'lsa — 📝 ro'yxatiga yoziladi (Adesk'ka yozish avvalgi yo'l bilan): yangi korrektirovka (01.09 dan, since dan keyin yaratilgan) —
     * o'z sanasi va raqami; ro'yxatdagisining summasi o'zgargan — ro'yxat yangilanadi; 01.09 dan oldingi korrektirovka (yaratilgan yoki
     * summasi o'zgargan) — 01.09 sanasi bilan, shu hisobning 01.09 qatoriga qo'shiladi. Moslik yo'q yoki bir nechta — avvalgidek
     * (aniqlangan kun) + eslatma. «preview» — faqat eslatma. Qaytadi — qolgan farq.
     */
    private long autoLabel(AdeskRun r, long accId, String k, Map<String, AdeskLink> J, List<AdeskOpeningService.KnownAdj> known, long delta,
                           AutoAdj a) {
        long pending = 0;   // ro'yxatdagi hali yozilmagan qatorlar farqning bir qismini tushuntiradi
        for (AdeskOpeningService.KnownAdj ka : known)
            if (ka.accountKey().equals(k) && !linked(J.get(ka.key())) && !pendingAdj(J.get(ka.key()))) pending += ka.signedTiyin();
        long rest = delta - pending;
        if (rest == 0) return delta;
        if (a.states == null && a.failed == null) {
            if (auditReader == null) a.failed = "audit o'quvchisi yo'q";
            else try { a.states = MsAuditReader.states(auditReader.corrections(cfg.start().atStartOfDay()), a.since); }
            catch (RuntimeException ex) { a.failed = String.valueOf(ex.getMessage()); }
            if (a.failed != null) r.note("🤖 MoySklad audit'i o'qilmadi (" + a.failed + ") — korrektirovka avvalgidek aniqlangan kun bilan");
        }
        if (a.failed != null) return delta;
        String acc = Optional.ofNullable(links(r, ACCOUNT).get(k)).map(AdeskLink::getName).orElse(k);
        boolean cash = k.endsWith(":" + AdeskMsReader.CASH);
        LocalDate start = cfg.start();
        Set<String> listed = new HashSet<>();
        for (AdeskOpeningService.KnownAdj ka : known)
            for (String n : ka.number().split(",")) listed.add((ka.accountKey().endsWith(":" + AdeskMsReader.CASH) ? "c:" : "a:") + n.trim());
        List<AutoCand> c = new ArrayList<>();
        for (MsAuditReader.MsAdjState s : a.states) {
            if (!s.consistent() || s.deleted() || s.cash() != cash || a.used.contains(s.type() + "|" + s.number())) continue;
            if (!s.date().isBefore(start)) {
                AdeskOpeningService.KnownAdj ka = null;
                for (AdeskOpeningService.KnownAdj x : known)
                    if (x.accountKey().equals(k) && x.number().equals(s.number()) && x.date().equals(s.date())) ka = x;
                if (ka != null) { if (s.sumTiyin() != ka.signedTiyin() && s.sumTiyin() - ka.signedTiyin() == rest) c.add(new AutoCand("edit", s, ka)); }
                else if (s.createdSince() && !listed.contains((cash ? "c:" : "a:") + s.number()) && s.sumTiyin() == rest) c.add(new AutoCand("new", s, null));
            } else if (s.changeSince() != null && s.changeSince() != 0 && s.changeSince() == rest) c.add(new AutoCand("pre", s, null));
        }
        if (c.size() != 1) {
            r.note("🤖 " + acc + ": farq " + som(rest).toPlainString() + " — MoySklad audit'ida mos korrektirovka "
                    + (c.isEmpty() ? "topilmadi" : c.size() + " ta (bittasi bo'lishi kerak)") + " — avvalgidek aniqlangan kun bilan");
            return delta;
        }
        AutoCand x = c.get(0);
        MsAuditReader.MsAdjState s = x.s();
        a.used.add(s.type() + "|" + s.number());
        String what = switch (x.rule()) {
            case "edit" -> "№" + s.number() + " (" + s.date().format(RU_DATE) + ") summasi MoySklad'da o'zgargan: "
                    + som(x.ka().signedTiyin()).toPlainString() + " → " + som(s.sumTiyin()).toPlainString();
            case "new" -> "№" + s.number() + " (" + s.date().format(RU_DATE) + ") " + som(s.sumTiyin()).toPlainString();
            default -> "№" + s.number() + " (" + s.date().format(RU_DATE) + ", 01.09 dan oldingi) " + (rest > 0 ? "+" : "")
                    + som(rest).toPlainString() + " — " + start.format(RU_DATE) + " sanasi bilan";
        };
        if (!"on".equals(a.mode)) {
            r.note("🤖 sinov: " + acc + " — " + what + " (yoqilsa 📝 ro'yxatiga yozilardi)");
            return delta;
        }
        switch (x.rule()) {
            case "edit" -> known.set(known.indexOf(x.ka()), new AdeskOpeningService.KnownAdj(k, x.ka().date(), x.ka().number(), s.sumTiyin()));
            case "new" -> {
                String key = new AdeskOpeningService.KnownAdj(k, s.date(), s.number(), 0).key();
                if (known.stream().anyMatch(y -> y.key().equals(key))) {
                    r.note("🤖 " + acc + ": " + what + " — shu sanada 📝 qatori bor, avvalgidek aniqlangan kun bilan");
                    return delta;
                }
                known.add(new AdeskOpeningService.KnownAdj(k, s.date(), s.number(), s.sumTiyin()));
            }
            default -> {
                AdeskOpeningService.KnownAdj old = null;
                for (AdeskOpeningService.KnownAdj y : known) if (y.accountKey().equals(k) && y.date().equals(start)) old = y;
                long sum = (old == null ? 0 : old.signedTiyin()) + rest;
                String nums = old == null ? s.number() : old.number() + (("," + old.number() + ",").contains("," + s.number() + ",") ? "" : "," + s.number());
                AdeskOpeningService.KnownAdj neu = new AdeskOpeningService.KnownAdj(k, start, nums, sum);
                if (old == null) known.add(neu);
                else if (sum == 0) known.remove(old);   // o'zgarishlar bir-birini yopdi — 01.09 yozuvi o'chadi
                else known.set(known.indexOf(old), neu);
            }
        }
        cfg.set(AdeskConfig.KNOWN_ADJ, AdeskOpeningService.formatKnown(known));
        r.inc("adj.auto");
        r.note("🤖 " + acc + ": korrektirovka " + what + " — MoySklad audit'idan, 📝 ro'yxatiga yozildi");
        // yozilgan qator o'zgargan bo'lsa — Adesk'dagi yozuv shu yurishda yangilanadi; yangi qatorni pastdagi odatiy yo'l yozadi
        return syncKnownChanges(r, accId, k, J, known, delta);
    }

    /**
     * 2026-12-03 (1-band): MoySklad JSON API'da «Корректировка остатков в кассе / на счете» hujjati yo'q (hujjat turlari ro'yxatida
     * faqat counterpartyadjustment) — korrektirovka qoldiq farqidan topiladi. Uning MoySklad'dagi o'zgarishi 🧊 ro'yxati orqali yetadi:
     * yozilgan ma'lum korrektirovkaning summasi yoki raqami ro'yxatda o'zgarsa — Adesk'dagi yozuv yangilanadi; ro'yxatdan olib tashlansa
     * (summa 0) — o'chiriladi. Faqat MoySklad qoldig'idagi farqqa mos kelsa (ishorasi bir xil, farqdan katta emas) — aks holda eslatma.
     * Avval bunday o'zgarish yangi bugungi «farq» yozuvi bo'lib qo'shilardi. Qaytadi — qolgan farq.
     */
    private long syncKnownChanges(AdeskRun r, long accId, String accKey, Map<String, AdeskLink> J, List<AdeskOpeningService.KnownAdj> known,
                                  long delta) {
        Map<String, AdeskOpeningService.KnownAdj> byKey = new HashMap<>();
        for (AdeskOpeningService.KnownAdj ka : known) if (ka.accountKey().equals(accKey)) byKey.put(ka.key(), ka);
        // faqat raqamli (ma'lum) korrektirovka — farqdan aniqlangani (raqamsiz) ro'yxatda bo'lmaydi
        List<AdeskLink> mine = new ArrayList<>();
        for (AdeskLink l : J.values())
            if (linked(l) && accKey.equals(l.getAccountKey()) && l.getSumTiyin() != null && l.getHash() != null && !l.getHash().isBlank()) mine.add(l);
        // birgalikda tekshiruv: o'zgarishlar + hali yozilmagan ro'yxat qatorlari jami farqqa teng bo'lsa — hammasi qo'llanadi
        // (sana o'zgarishi: eski sana 0, yangi sana bilan qayta — qoldiq o'zgarmaydi, juftlik farqni nolga keltiradi)
        long pairSum = 0;
        Set<String> written = new HashSet<>();
        for (AdeskLink l : mine) {
            written.add(l.getMsKey());
            AdeskOpeningService.KnownAdj ka = byKey.get(l.getMsKey());
            pairSum += (ka == null ? 0 : ka.signedTiyin()) - l.getSumTiyin();
        }
        for (AdeskOpeningService.KnownAdj ka : byKey.values())
            if (!written.contains(ka.key()) && !linked(J.get(ka.key())) && !pendingAdj(J.get(ka.key()))) pairSum += ka.signedTiyin();
        boolean together = pairSum == delta;
        for (AdeskLink l : mine) {
            if (r.stopped()) break;
            AdeskOpeningService.KnownAdj ka = byKey.get(l.getMsKey());
            long want = ka == null ? 0 : ka.signedTiyin();
            String num = ka == null ? l.getHash() : ka.number();
            long diff = want - l.getSumTiyin();
            if (diff == 0 && num.equals(l.getHash())) continue;   // o'zgarmagan
            if (diff != 0 && !together && (Long.signum(diff) != Long.signum(delta) || Math.abs(diff) > Math.abs(delta))) {
                r.note("Korrektirovka №" + l.getHash() + ": 🧊 ro'yxatida " + (ka == null ? "olib tashlangan" : som(want).toPlainString())
                        + ", Adesk'da " + som(l.getSumTiyin()).toPlainString() + ", lekin MoySklad qoldig'idagi farq (" + som(delta).toPlainString()
                        + ") mos emas — Adesk'dagi yozuvga tegilmadi");
                continue;
            }
            try {
                if (ka == null) {
                    ad.removeTransactions(List.of(l.getAdeskId()));
                    l.setStatus(DELETED);
                    r.inc("adj.removed");
                    r.note("Korrektirovka №" + l.getHash() + " (" + som(l.getSumTiyin()).toPlainString() + ") MoySklad'da yo'q — Adesk'dan o'chirildi");
                } else {
                    ObjectNode n = adjNode(r, accId, l.getDocDate(), num, want, l.getMsKey());
                    n.remove("importedId");
                    n.put("id", l.getAdeskId());
                    ad.updateTransactions(List.of(n));
                    r.note("Korrektirovka №" + num + ": " + som(l.getSumTiyin()).toPlainString() + " → " + som(want).toPlainString() + " — Adesk'da yangilandi");
                    l.setSumTiyin(want);
                    l.setHash(num);
                    l.setName("Корректировка №" + num);
                    r.inc("adj.updated");
                }
                save(r, l);
                delta -= diff;
            } catch (AdeskException ex) {
                if (ex.fatal) throw ex;
                r.note("Korrektirovka №" + l.getHash() + " Adesk'da o'zgartirilmadi: " + ex.getMessage());
            }
        }
        return delta;
    }

    /**
     * 2026-12-04 (user: «қўлда иш қолмасин»): bot aniqlagan kuni bilan yozilgan raqamsiz korrektirovka keyin 🧊 → 📝 ga MoySklad'dagi
     * sana va raqam bilan kiritilsa — o'zi o'sha sanaga ko'chadi: eski yozuv o'chiriladi, ma'lum korrektirovka o'z sanasi va raqami bilan
     * yoziladi; sana bir xil bo'lsa — yozuv joyida qoladi, raqam qo'shiladi. Avval bunday qator e'tiborsiz qolardi (farq 0, raqamsiz yozuv
     * syncKnownChanges'ga kirmaydi). Faqat summalar aniq mos kelsa: juftlik (summasi teng) yoki hammasi birga (ro'yxatdagilar − raqamsizlar =
     * MoySklad qoldig'idagi yangi farq). Mos kelmasa — hech narsaga tegilmaydi. Qaytadi — qolgan farq.
     */
    private long adoptUndated(AdeskRun r, long accId, String accKey, Map<String, AdeskLink> J, List<AdeskOpeningService.KnownAdj> known,
                              long delta) {
        List<AdeskLink> undated = new ArrayList<>();
        for (AdeskLink l : J.values())
            if (linked(l) && accKey.equals(l.getAccountKey()) && l.getSumTiyin() != null && l.getDocDate() != null
                    && (l.getHash() == null || l.getHash().isBlank())) undated.add(l);
        if (undated.isEmpty()) return delta;
        undated.sort(Comparator.comparing(AdeskLink::getDocDate).thenComparing(AdeskLink::getMsKey));
        List<AdeskOpeningService.KnownAdj> open = new ArrayList<>();
        for (AdeskOpeningService.KnownAdj ka : known) {
            if (!ka.accountKey().equals(accKey)) continue;
            AdeskLink same = J.get(ka.key());   // sana bir xil — kalit raqamsiz yozuvniki bilan bir xil
            // yangi farqqa o'zi sig'adigan qator — bu yangi korrektirovka: odatiy yo'l yozadi, eski yozuvning sanasi o'zgarmaydi
            boolean fitsNew = delta != 0 && Long.signum(ka.signedTiyin()) == Long.signum(delta) && Math.abs(ka.signedTiyin()) <= Math.abs(delta);
            if (fitsNew && !undated.contains(same)) continue;
            if (undated.contains(same) || (!linked(same) && !pendingAdj(same))) open.add(ka);
        }
        if (open.isEmpty()) return delta;
        List<AdeskLink> restU = new ArrayList<>(undated);
        List<AdeskOpeningService.KnownAdj> restK = new ArrayList<>();
        for (AdeskOpeningService.KnownAdj ka : open) {   // 1) juftlik: summasi teng
            if (r.stopped()) return delta;
            AdeskLink u = J.get(ka.key());
            if (u == null || !restU.contains(u) || u.getSumTiyin() != ka.signedTiyin()) {
                u = null;
                for (AdeskLink x : restU) if (x.getSumTiyin() == ka.signedTiyin()) { u = x; break; }
            }
            if (u != null && adopt(r, accId, accKey, List.of(u), List.of(ka))) restU.remove(u);
            else restK.add(ka);
        }
        if (restK.isEmpty() || restU.isEmpty() || r.stopped()) return delta;
        long kSum = restK.stream().mapToLong(AdeskOpeningService.KnownAdj::signedTiyin).sum();
        long uSum = restU.stream().mapToLong(AdeskLink::getSumTiyin).sum();
        if (kSum - uSum == delta && adopt(r, accId, accKey, restU, restK)) return 0;   // 2) hammasi birga (summa ham o'zgargan)
        return delta;
    }

    /** Raqamsiz yozuv(lar) → ma'lum korrektirovka(lar). true — bajarildi; Adesk xatosida eslatma, false (keyingi to'liq sinxronda qayta). */
    private boolean adopt(AdeskRun r, long accId, String accKey, List<AdeskLink> us, List<AdeskOpeningService.KnownAdj> ks) {
        String was = us.stream().map(u -> u.getDocDate().format(RU_DATE)).distinct().collect(java.util.stream.Collectors.joining(", "));
        String nums = ks.stream().map(k -> "№" + k.number() + " (" + k.date().format(RU_DATE) + ")").collect(java.util.stream.Collectors.joining(", "));
        try {
            if (us.size() == 1 && ks.size() == 1 && us.get(0).getMsKey().equals(ks.get(0).key()) && us.get(0).getSumTiyin() == ks.get(0).signedTiyin()) {
                AdeskLink l = us.get(0);   // sana bir xil — joyida raqam qo'shiladi
                AdeskOpeningService.KnownAdj ka = ks.get(0);
                ObjectNode n = adjNode(r, accId, l.getDocDate(), ka.number(), ka.signedTiyin(), l.getMsKey());
                n.remove("importedId");
                n.put("id", l.getAdeskId());
                ad.updateTransactions(List.of(n));
                l.setHash(ka.number());
                l.setName("Корректировка №" + ka.number());
                save(r, l);
                r.inc("adj.numbered");
                r.note("Korrektirovka " + nums + ": MoySklad raqami Adesk'dagi yozuvga qo'shildi");
                return true;
            }
            ad.removeTransactions(us.stream().map(AdeskLink::getAdeskId).toList());
            for (AdeskLink u : us) { u.setStatus(DELETED); save(r, u); }
        } catch (AdeskException ex) {
            if (ex.fatal) throw ex;
            r.note("Korrektirovka " + nums + " ko'chirilmadi: " + ex.getMessage() + " — keyingi to'liq sinxronda qayta uriniladi");
            return false;
        }
        for (AdeskOpeningService.KnownAdj ka : ks) writeAdjustment(r, accId, accKey, ka.date(), ka.number(), ka.signedTiyin(), ka.key(), false);
        r.inc("adj.moved");
        r.note("Korrektirovka " + nums + ": bot " + was + " sanasi bilan yozgan edi — MoySklad sanasiga ko'chirildi");
        return true;
    }

    /**
     * 2026-11-29 (user qo'shimchasi): bot yozgan korrektirovka Adesk'da o'chirilsa yoki o'zgartirilsa, to'liq sinxron uni boshqa
     * MoySklad yozuvlari kabi tiklaydi: o'chirilgani (Adesk id bo'yicha «topilmadi» desa) — o'sha kalit bilan qayta yaratiladi, o'zgartirilgani
     * (tur, hisob, summa, sana, statya) — asl holiga qaytariladi. Tiklash yangi korrektirovka emas — SuperAdmin'ga e'lon qilinmaydi.
     */
    private void restoreAdjustments(AdeskRun r) {
        List<AdeskLink> mine = new ArrayList<>();
        for (AdeskLink l : links(r, ADJUST).values())
            if (linked(l) && l.getDocDate() != null && l.getSumTiyin() != null && r.account.containsKey(l.getAccountKey())) mine.add(l);
        if (mine.isEmpty() || r.stopped()) return;
        LocalDate lo = mine.stream().map(AdeskLink::getDocDate).min(Comparator.naturalOrder()).orElseThrow();
        LocalDate hi = mine.stream().map(AdeskLink::getDocDate).max(Comparator.naturalOrder()).orElseThrow();
        Map<Long, AdTx> byId = new HashMap<>();
        for (AdTx t : ad.transactions(lo, hi)) byId.put(t.id(), t);
        int asked = 0;
        for (AdeskLink l : mine) {
            if (r.stopped()) return;
            long acc = r.account.get(l.getAccountKey());
            AdTx t = byId.get(l.getAdeskId());
            if (t == null) {   // ro'yxatda ko'rinmadi — id bo'yicha aniq so'raladi (chala ro'yxat yozuvni «o'chirilgan» qilmasin)
                if (asked++ >= 30) { r.note("Ko'rinmagan korrektirovkalar ko'p — qolgani keyingi to'liq sinxronda tekshiriladi"); return; }
                Optional<AdTx> one;
                try { one = ad.transaction(l.getAdeskId()); }
                catch (AdeskException e) { if (e.fatal) throw e; continue; }
                if (one.isEmpty()) {
                    log.info("Adesk: korrektirovka #{} o'chirilgan — qayta yaratilmoqda ({})", l.getAdeskId(), l.getMsKey());
                    if (writeAdjustment(r, acc, l.getAccountKey(), l.getDocDate(), l.getHash(), l.getSumTiyin(), l.getMsKey(), false)) r.inc("adj.restored");
                    continue;
                }
                t = one.get();
            }
            ObjectNode want = adjNode(r, acc, l.getDocDate(), l.getHash(), l.getSumTiyin(), l.getMsKey());
            Long cat = want.hasNonNull("categoryId") ? want.path("categoryId").asLong() : null;
            boolean differs = t.income() != (l.getSumTiyin() > 0) || !Objects.equals(t.accountId(), acc) || tiyin(t.amount()) != Math.abs(l.getSumTiyin())
                    || !Objects.equals(t.date(), l.getDocDate()) || (cat != null && !Objects.equals(t.categoryId(), cat));
            if (!differs) continue;
            try {
                want.remove("importedId");
                want.put("id", l.getAdeskId());
                ad.updateTransactions(List.of(want));
                r.inc("adj.fixed");
                log.info("Adesk: korrektirovka #{} Adesk'da o'zgartirilgan — asl holiga qaytarildi", l.getAdeskId());
            } catch (AdeskException e) {
                if (e.fatal) throw e;
                r.note("Korrektirovka #" + l.getAdeskId() + " tiklanmadi: " + e.getMessage());
            }
        }
    }

    private static String adjDesc(LocalDate date, String number) {
        return number == null || number.isBlank()
                ? "Корректировка остатков · MoySklad qoldig'i bilan farq (" + date.format(RU_DATE) + " da aniqlandi)"
                : "MS Корректировка остатков №" + number + " · " + date.format(RU_DATE);
    }

    /** Korrektirovka operatsiyasi tanasi (yaratish va tiklash uchun bir xil). */
    private ObjectNode adjNode(AdeskRun r, long accId, LocalDate date, String number, long signed, String key) {
        boolean in = signed > 0;
        Long cat = (in ? r.catIn : r.catOut).get(cfg.catAdjust());
        ObjectNode n = JN.objectNode();
        n.put("type", in ? "income" : "outcome");
        n.put("bankAccountId", accId);
        n.put("amount", som(Math.abs(signed)).toPlainString());
        n.put("date", date.toString());
        n.put("description", adjDesc(date, number));
        if (cat != null) n.put("categoryId", cat); else n.putNull("categoryId");
        n.putNull("contractorId");
        n.put("isCommitment", false);
        n.put("importedId", key);
        n.putNull("projectId");
        return n;
    }

    /** Yozilishi kutilayotgan korrektirovka: avvalgi urinish xato bergan (javob yo'qolgan bo'lishi mumkin) — summa va sana saqlangan. */
    private static boolean pendingAdj(AdeskLink l) {
        return l != null && ERROR.equals(l.getStatus()) && l.getAdeskId() == null && l.getSumTiyin() != null && l.getDocDate() != null;
    }

    /**
     * Bitta korrektirovka operatsiyasi. Adesk'da allaqachon bo'lsa (importedId, yoki Adesk ro'yxatda importedId bermasa izoh + hisob +
     * summa + tur) — bog'lanadi, takror yaratilmaydi. Xatoda bog'lanish ERROR (kalit, sana, summa saqlanadi) — keyingi yurish o'sha kalit
     * bilan qayta uriniladi; true — yozildi yoki kutilmoqda (summa farqdan ayiriladi), false — umuman yozilmadi.
     */
    private boolean writeAdjustment(AdeskRun r, long accId, String accKey, LocalDate date, String number, long signed, String key, boolean announce) {
        boolean in = signed > 0;
        String desc = adjDesc(date, number);
        ObjectNode n = adjNode(r, accId, date, number, signed, key);
        Map<String, AdeskLink> J = links(r, ADJUST);
        AdeskLink l = J.get(key);
        if (l == null) l = AdeskLink.builder().kind(ADJUST).msKey(key).build();
        l.setSumTiyin(signed); l.setAccountKey(accKey); l.setDocDate(date); l.setMsType("adjust");
        l.setHash(number == null ? "" : number);   // ADJUST'da hash — MoySklad raqami (qayta urinishda kerak)
        l.setName("Корректировка" + (number == null || number.isBlank() ? "" : " №" + number));
        try {
            Set<Long> taken = usedIds(J);
            taken.addAll(usedIds(links(r, MONEY)));
            Long id = null;
            for (AdTx t : ad.transactions(date, date)) {
                if (taken.contains(t.id()) || t.transfer()) continue;
                boolean byImported = key.equals(t.importedId());
                boolean byText = desc.equals(t.description() == null ? "" : t.description().trim()) && Objects.equals(t.accountId(), accId)
                        && tiyin(t.amount()) == Math.abs(signed) && t.income() == in;
                if (byImported || byText) { id = t.id(); break; }
            }
            if (id == null) id = ad.createTransactions(List.of(n)).get(key);
            if (id == null || id == 0) throw new AdeskException(0, 0, "Adesk javobida operatsiya yo'q", false);
            l.setAdeskId(id); l.setStatus(OK); l.setError(null);
            save(r, l);
            String acc = Optional.ofNullable(links(r, ACCOUNT).get(accKey)).map(AdeskLink::getName).orElse(accKey);
            if (announce) {   // yangi korrektirovka — SuperAdmin'ga aytiladi (AdeskRunner); tiklash — yo'q
                r.inc("adj.created");
                r.adjustmentsWritten.add(new AdeskRun.AdjNote(acc, date, signed, number == null ? "" : number));
                r.note("Корректировка: " + acc + " " + (in ? "+" : "−") + som(Math.abs(signed)).toPlainString() + " (" + date.format(RU_DATE)
                        + (number == null || number.isBlank() ? "" : " №" + number) + ")");
            }
            return true;
        } catch (AdeskException ex) {
            if (ex.fatal) throw ex;
            // javob yo'qolgan bo'lishi mumkin — kutilayotgan bo'lib qoladi, keyingi yurish shu kalit bilan Adesk'da qidirib/qayta yozadi
            l.setAdeskId(null); l.setStatus(ERROR); l.setError("Adesk: " + ex.getMessage());
            save(r, l);
            r.inc("adj.error");
            r.note("Korrektirovka yozilmadi (" + accKey + ", " + date + "): " + ex.getMessage() + " — keyingi to'liq sinxronda qayta uriniladi");
            return true;
        }
    }

    /** B5: MoySklad statyasi → Adesk statyasi jadvali (V48). Bo'lmasa — nom bo'yicha, avvalgidek. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private uz.kassa.repo.AdeskCatMapRepo catMap;

    /** B5 dan oldingi iz (statya va kontragent bilan) — tanilsa ommaviy yangilash yuborilmaydi, iz jimgina almashtiriladi. */
    static String legacyTxHash(String type, long acc, String amount, LocalDate date, String desc, Long cat, Long ctr, Long project) {
        return sha(type, String.valueOf(acc), amount, date.toString(), desc, String.valueOf(cat), String.valueOf(ctr), String.valueOf(project));
    }

    /** B5 izi: statya, kontragent va majburiyat belgisi kirmaydi — ular faqat yaratishda yuboriladi, keyin Adesk egasiniki. */
    static String txHash(String type, long acc, String amount, LocalDate date, String desc, Long project) {
        return sha("v2", type, String.valueOf(acc), amount, date.toString(), desc, String.valueOf(project));
    }

    /**
     * 2026-11-29 user: Adesk «Перемещение» — faqat o'z hisoblar orasidagi o'tkazma. Oluvchi firma bo'lmagan MS «Перемещение» uchun
     * jadvalda alohida qator (MoySklad'da bunday statya yo'q — kalit shartli), standart «Прочие расходы», kontragent bilan.
     */
    public static final String NONFIRM_TRANSFER = "~nonfirm-transfer";
    public static final String NONFIRM_TRANSFER_NAME = "Перемещение — oluvchi firma emas";

    /** B5: MoySklad'da o'zgargan statya (Adesk'ka ko'chirilmaydi, kunlik hisobotda ko'rsatiladi). */
    public record CatChange(String msId, String number, LocalDate date, String from, String to, String entity) {
        public CatChange(String msId, String number, LocalDate date, String from, String to) { this(msId, number, date, from, to, ""); }
    }

    public static List<CatChange> parseCatChanges(String raw) {
        List<CatChange> out = new ArrayList<>();
        if (raw == null || raw.isBlank()) return out;
        for (String line : raw.split("\n")) {
            String[] p = line.split("\\|", -1);
            if (p.length < 5) continue;
            try { out.add(new CatChange(p[0], p[1], LocalDate.parse(p[2]), p[3], p[4], p.length > 5 ? p[5] : "")); } catch (Exception ignored) { }
        }
        return out;
    }

    static String formatCatChanges(List<CatChange> list) {
        StringBuilder sb = new StringBuilder();
        for (CatChange c : list) {
            if (sb.length() > 0) sb.append('\n');
            sb.append(clean(c.msId())).append('|').append(clean(c.number())).append('|').append(c.date()).append('|')
                    .append(clean(c.from())).append('|').append(clean(c.to())).append('|').append(clean(c.entity()));
        }
        return sb.toString();
    }

    private static String clean(String s) { return s == null ? "" : s.replace('|', '/').replace('\n', ' ').replace('\r', ' '); }

    static final int CAT_CHANGES_MAX = 300;

    /** Bitta hujjat uchun bitta qator: qayta o'zgarsa «qaysidan» saqlanadi, asl holiga qaytsa qator olib tashlanadi. */
    private void catChange(AdeskRun r, MsMoneyDoc d, String was, String now) {
        try {
            String from = catLabel(r, was), to = catLabel(r, now);
            List<CatChange> list = parseCatChanges(cfg.get(AdeskConfig.CAT_CHANGES).orElse(""));
            CatChange prev = list.stream().filter(c -> c.msId().equals(d.id())).findFirst().orElse(null);
            if (prev != null) { list.remove(prev); from = prev.from(); }
            if (!norm(from).equals(norm(to))) list.add(new CatChange(d.id(), d.number(), d.date(), from, to, d.entity()));
            while (list.size() > CAT_CHANGES_MAX) list.remove(0);
            cfg.set(AdeskConfig.CAT_CHANGES, formatCatChanges(list));
            r.inc("tx.catChanged");
        } catch (Exception e) {   // faqat hisobot uchun yozuv — pul sinxronini to'xtatmaydi
            log.warn("Adesk: statya o'zgarishi yozilmadi ({}): {}", d.number(), e.toString());
        }
    }

    private static String catLabel(AdeskRun r, String id) {
        if (id == null || id.isBlank()) return "Статьясиз";
        String n = r.expenseItems.get(id);
        return n == null ? "ўчирилган статья" : n.isBlank() ? "Статьясиз" : n;
    }

    /** MoySklad statyasini kuzatish (faqat chiqim). true — bog'lanish yozuvi o'zgardi. */
    private boolean trackCat(AdeskRun r, MsMoneyDoc d, AdeskLink l) {
        if (d.income()) return false;
        String now = d.expenseItemId() == null ? "" : d.expenseItemId();
        String was = l.getMsCat();
        if (now.equals(was)) return false;
        if (was != null) catChange(r, d, was, now);   // null — V48 dan oldingi bog'lanish, birinchi ko'rish
        l.setMsCat(now);
        return true;
    }

    /** Faqat bot hisobi (iz, statya) — updatedAt o'zgarmaydi: to'liq sinxronning Adesk tekshiruvi bu yozuvni o'tkazib yubormasin. */
    private void keep(AdeskRun r, AdeskLink l) {
        AdeskLink s = repo.save(l);
        links(r, s.getKind()).put(s.getMsKey(), s);
    }

    /**
     * B5: jadvalga yangi MoySklad statyalari nom bo'yicha qo'shiladi. Mavjud qatorning Adesk statyasi qayta yozilmaydi —
     * u Adesk egasining tanlovi («🏷 Statyalar jadvali»); MoySklad'da nomi o'zgarsa faqat nom yangilanadi.
     */
    void catTable(AdeskRun r) {
        if (catMap == null) return;
        Map<String, uz.kassa.domain.AdeskCatMap> have = new HashMap<>();
        for (uz.kassa.domain.AdeskCatMap m : catMap.findAll()) have.put(m.getMsExpenseItemId(), m);
        Map<String, String> items = new LinkedHashMap<>();
        for (Map.Entry<String, String> e : r.expenseItems.entrySet())
            if (!norm(e.getValue()).equals(norm(cfg.catTransfer()))) items.put(e.getKey(), e.getValue());   // firma o'tkazmasi — doim Adesk «Перемещение»
        items.put(NONFIRM_TRANSFER, NONFIRM_TRANSFER_NAME);
        for (Map.Entry<String, String> e : items.entrySet()) {
            uz.kassa.domain.AdeskCatMap m = have.get(e.getKey());
            if (m == null) {
                Long id = r.catOut.get(NONFIRM_TRANSFER.equals(e.getKey()) ? OTHER_EXPENSE : e.getValue());
                if (id == null) continue;
                m = catMap.save(uz.kassa.domain.AdeskCatMap.builder().msExpenseItemId(e.getKey()).msName(e.getValue()).adeskCategoryId(id).build());
                r.inc("cat.mapped");
            } else if (!Objects.equals(m.getMsName(), e.getValue())) {
                m.setMsName(e.getValue());
                m.setUpdatedAt(Instant.now());
                m = catMap.save(m);
            }
            if (m != null && m.getAdeskCategoryId() != null) r.catTable.put(e.getKey(), m.getAdeskCategoryId());
        }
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
        if (cfg.openingFrozen()) {   // B4: korrektirovka statyasi (kirim va chiqim) — muzlatilgandan keyin kerak bo'ladi
            category(r, 1, cfg.catAdjust(), cats, byId, L);
            category(r, 2, cfg.catAdjust(), cats, byId, L);
        }
        catTable(r);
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
            boolean adjust = norm(name).equals(norm(cfg.catAdjust()));   // B4: P&L'dan tashqari (sozlamadagi Adesk maydoni bilan)
            if (m == null) {
                Map<String, String> pnl = cfg.pnlExcludeParam();
                // B6.3 (E7): «Перемещение» ham P&L'dan tashqari (sozlamada Adesk maydoni berilgan bo'lsa)
                m = adjust ? ad.createCategory(name, type, 1, false, pnl)
                        : owner && pnl != null && !pnl.isEmpty() ? ad.createCategory(name, type, 3, true, pnl)
                        : ad.createCategory(name, type, owner ? 3 : kindOf(name), owner);
                r.inc("cat.created");
            }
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
                m.put("initial_batch_price", batchPrice(st.costTiyin()));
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
    /** Tovarning Adesk id'si (kerak bo'lsa yaratiladi) — 📦 ombor hujjatlari uchun. */
    Long productId(AdeskRun r, String type, String id) { return productFor(r, new ProdCtx(), type, id); }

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
    /** legacy/legacyCat — B5 dan oldingi kod shu hujjat uchun hisoblagan iz va statya (eski bog'lanishni tanish uchun). */
    record TxWant(MsMoneyDoc d, ObjectNode node, String hash, String legacy, long acc, Long cat, Long ctr, boolean origAd, Long legacyCat) {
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
        List<MsMoneyDoc> movedOut = List.of();   // 7-band: davr boshidan oldinga ko'chirilgan (inkremental yurishda)
        Set<String> lagDone = new HashSet<>();   // orqada qolgan (avval 403) turlardan shu yurishda o'qilganlari
        if (only) docs = forcedMoney(r, L);
        else if (all) {
            if (r.allMoney == null) {
                try { r.allMoney = msr.moneyDocs(from, cfg.today(), null, r.currencies); }
                catch (MsPartialRead p) { r.allMoney = p.docs(); r.forbidden.addAll(p.entities()); r.openingsBlocked = true; }
            }
            docs = r.allMoney.stream().filter(d -> !d.date().isBefore(from) && !d.date().isAfter(to)).toList();
            for (String e : AdeskMsReader.MONEY_ENTITIES) if (!r.forbidden.contains(e)) lagDone.add(e);
        } else {
            try { docs = msr.moneyDocs(from, to, cur.minusMinutes(OVERLAP_MIN), r.currencies); }
            catch (MsPartialRead p) { docs = p.docs(); r.forbidden.addAll(p.entities()); }
            docs = new ArrayList<>(docs);
            // 403 dan keyin orqada qolgan tur — o'z kursoridan qayta o'qiladi (tiklanganda o'tmagan hujjatlari yo'qolmasin)
            for (String e : AdeskMsReader.MONEY_ENTITIES) {
                LocalDateTime lag = cursor("money." + e);
                if (lag == null || r.forbidden.contains(e)) continue;
                try {
                    Set<String> have = new HashSet<>();
                    docs.forEach(d -> have.add(d.id()));
                    for (MsMoneyDoc d : msr.moneyDocs(e, from, to, lag.minusMinutes(OVERLAP_MIN), r.currencies)) if (have.add(d.id())) docs.add(d);
                    lagDone.add(e);
                } catch (MsAuthException ex) { if (!ex.forbidden()) throw ex; r.forbidden.add(e); }
            }
        }
        // 2026-12-03 (7-band): davr boshidan oldinga ko'chirilgan hujjat (masalan birlashtirishda) — inkremental yurishda ham Adesk'dan
        // olinadi (avval faqat 21:00 dagi to'liq yurishda); to'liq yurishda ham kursordan beri ko'chirilganlari o'qiladi — qoldiq izi
        // surilishi uchun (bot o'chiq paytida ko'chirilgani ham). O'qilmasa — bu yurish to'xtamaydi.
        if (!only && cur != null) {
            try { movedOut = msr.moneyMovedBefore(from, cur.minusMinutes(OVERLAP_MIN), r.currencies); }
            catch (MsAuthException ex) { if (!ex.forbidden()) throw ex; }
            catch (RuntimeException ex) { log.warn("Adesk: davrdan oldinga ko'chirilgan pul hujjatlari o'qilmadi: {}", ex.toString()); }
        }
        Set<String> off = cfg.offAccounts();
        if (!off.isEmpty()) docs = docs.stream().filter(d -> !off.contains(d.accountKey())).toList();
        // Sozlamada yoqilgan bo'lsa (standart o'chiq), to'liq yurishda MoySklad'dagi perevod juftlari (chiqim «Перемещение» + kirim)
        // Adesk'da bitta «Перевод между счетами» bo'ladi; ular quyidagi oddiy oqimda o'tkazib yuboriladi.
        // O'chiq bo'lsa hech narsa o'zgarmaydi; avval aylantirilgan perevodlar ham joyida qoladi (isTr — tegilmaydi).
        // 403 bilan biror tur o'qilmagan bo'lsa — perevod juftlari to'liq emas, perevodlarga tegilmaydi (aks holda «buzilgan» deb o'chirardi).
        boolean moneyPartial = AdeskMsReader.MONEY_ENTITIES.stream().anyMatch(r.forbidden::contains);
        Set<String> trSkip = all && cfg.trConvert() && !moneyPartial ? transfers(r, L, docs) : Set.of();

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
            catch (MsAuthException e) { if (!e.forbidden()) throw e; moneyErr(r, d, l, e.getMessage()); continue; }   // 401 — yurish to'xtaydi; 403 (bitta bo'lim, masalan kontragent) — shu hujjat xatosi, qolganlari davom etadi
            catch (Exception e) { moneyErr(r, d, l, e.getMessage()); continue; }
            wants.put(d.id(), w);
            if (!linked(l)) { create.add(w); continue; }
            boolean dirty = !w.origAd() && trackCat(r, d, l);   // B5: statya o'zgarishi faqat hisobotga
            if (!w.origAd() && l.getAdCat() == null && w.legacyCat() != null) { l.setAdCat(w.legacyCat()); dirty = true; }   // V48 dan oldingi bog'lanish
            if (ERROR.equals(l.getStatus())) update.add(w);
            else if (!w.hash().equals(l.getHash())) {
                if (w.legacy() != null && w.legacy().equals(l.getHash())) { l.setHash(w.hash()); dirty = true; r.inc("tx.rehashed"); }   // B5: faqat iz formulasi o'zgardi
                else update.add(w);
            }
            if (dirty) keep(r, l);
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
                catch (MsAuthException e) { if (!e.forbidden()) throw e; moneyErr(r, d, l, e.getMessage()); }
                catch (Exception e) { moneyErr(r, d, l, e.getMessage()); }
            }
        }
        // o'qilmagan (403) turning hujjatlari «MoySklad'da yo'q» degani emas — bog'lanishlari o'chirilmaydi
        if (all) for (AdeskLink l : L.values())
            if (linked(l) && !isTr(l) && !seen.contains(l.getMsKey()) && readable(r, l, AdeskMsReader.MONEY_ENTITIES)) remove.add(l);
        List<MsMoneyDoc> moved = new ArrayList<>();   // qoldiq izi suriladiganlar
        for (MsMoneyDoc d : movedOut) {
            AdeskLink l = L.get(d.id());
            // Adesk'da kiritilgan (manba Adesk) yozuvga bu yo'l tegmaydi — B6: Adesk manba
            if (!linked(l) || isTr(l) || FROM_AD.equals(l.getOrigin()) || seen.contains(d.id())) continue;
            if (!remove.contains(l)) remove.add(l);
            // проведён emas (birlashtirilgan asl hujjat) — MoySklad uni hech qayerda sanamaydi: 31.08 qoldig'i o'zgarmaydi
            if (d.applicable() && d.sumTiyin() > 0) moved.add(d);
        }

        if (!remove.isEmpty() && !allowRemoval(r, MONEY, remove.size(), linkedCount(L))) remove = List.of();   // B2.7
        if (all) dropUnusedApproval(r, MONEY);
        r.progress = "o'chirish " + remove.size();
        removeTx(r, remove);
        shiftOpenings(r, moved.stream().filter(d -> DELETED.equals(L.get(d.id()).getStatus())).toList());
        r.progress = "yaratish " + create.size();
        List<TxWant> adoptedFix = new ArrayList<>();
        create = adoptExisting(r, create, adoptedFix);   // B2.3: Adesk'da allaqachon bor — bog'lanadi, yaratilmaydi
        createTx(r, create);
        updateTx(r, adoptedFix, "tx.fixed");   // topilgani MoySklad'dagidan farq qilsa — MoySklad holatiga
        r.progress = "yangilash " + update.size();
        updateTx(r, update);
        if (only) return;   // MCP resync: kursor, restore va Adesk → MoySklad tegilmaydi
        if (all && !r.stopped()) restore(r, from, to, wants);
        if (!r.stopped() && cfg.reverse()) reverseRecent(r, L, all ? to : null);
        if (!r.stopped()) advanceCursor(r, "money", cur, AdeskMsReader.MONEY_ENTITIES, lagDone);
    }

    /**
     * Bog'lanish o'qilgan turga tegishlimi: 403 bilan o'qilmagan tur (yoki turi noma'lum eski bog'lanish, biror tur o'qilmaganda)
     * uchun false — u hujjatlar «MoySklad'da o'chirilgan» deb hisoblanmaydi.
     */
    private static boolean readable(AdeskRun r, AdeskLink l, java.util.Collection<String> stageEntities) {
        boolean partial = stageEntities.stream().anyMatch(r.forbidden::contains);
        if (!partial) return true;
        return l.getMsType() != null && !r.forbidden.contains(l.getMsType());
    }

    /**
     * Bosqich kursori suriladi; 403 bergan tur uchun «orqada qolgan» kursor (adesk.cur.&lt;bosqich&gt;.&lt;tur&gt;) eski joyida saqlanadi —
     * tiklangach shu tur o'sha joydan o'qiladi. Shu yurishda o'qilgan orqadagi tur — belgisi tozalanadi.
     */
    private void advanceCursor(AdeskRun r, String stage, LocalDateTime before, java.util.Collection<String> entities, Set<String> done) {
        for (String e : entities) {
            if (r.forbidden.contains(e)) {
                if (cursor(stage + "." + e) == null) {
                    LocalDateTime keep = before != null ? before : cfg.start().atStartOfDay();
                    cfg.set(AdeskConfig.CURSOR + stage + "." + e, keep.toString());
                }
            } else if (done.contains(e) && cursor(stage + "." + e) != null) cfg.set(AdeskConfig.CURSOR + stage + "." + e, "");
        }
        setCursor(stage, r.startedAt);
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
        for (AdeskLink l : links(r, ADJUST).values()) if (linked(l)) linkedIds.add(l.getAdeskId());   // B4: korrektirovka — «qo'lda» emas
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
            String err = legs.isEmpty() ? null : dropTransfer(new ArrayList<>(new TreeSet<>(legs)), broken, List.of());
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
                AdTx co = byId.get(lo.getAdeskId()), ci = byId.get(li.getAdeskId());
                if (co == null || ci == null) {   // umumiy ro'yxatda ko'rinmadi — shu kun alohida tekshiriladi (chala ro'yxat dublikat bermasin)
                    Map<Long, AdTx> day = new HashMap<>();
                    ad.transactions(date, date).forEach(t -> day.put(t.id(), t));
                    if (co == null) co = day.get(lo.getAdeskId());
                    if (ci == null) ci = day.get(li.getAdeskId());
                }
                try {   // B6.1: boshqa sanaga (davrdan tashqariga ham) surilgan bo'lishi mumkin — id bo'yicha
                    if (co == null) co = ad.transaction(lo.getAdeskId()).orElse(null);
                    if (ci == null) ci = ad.transaction(li.getAdeskId()).orElse(null);
                } catch (RuntimeException e) {   // Adesk xatosi yoki kutilmagan javob — pul bosqichi to'xtamaydi
                    if (e instanceof AdeskException ae && ae.fatal) throw e;
                    skip.add(o); skip.add(i);   // o'chirilgan deb hisoblanmaydi — dublikat yaratilmaydi
                    r.note("Perevod " + p.out().number() + " → " + p.in().number() + " Adesk'da tekshirilmadi (" + e.getMessage() + ") — keyingi to'liq sinxronda");
                    continue;
                }
                if (co == null && ci == null) {   // Adesk'da o'chirilgan — qayta yaratiladi
                    taken.remove(lo.getAdeskId());
                    taken.remove(li.getAdeskId());
                } else {
                    String drift = co != null && ci != null ? trDrift(co, ci, from, to, tiyin, date) : "bitta legi yo'q";
                    if (drift == null) { skip.add(o); skip.add(i); continue; }   // perevod joyida
                    // B6.1 (E5): Adesk'da o'zgartirilgan, manba — MoySklad. Adesk perevod legini tahrirlashga ruxsat bermaydi:
                    // eskisi o'chiriladi va MoySklad bo'yicha qayta yaratiladi
                    List<Long> oldLegs = new ArrayList<>();
                    List<LocalDate> oldDates = new ArrayList<>();
                    for (AdTx t : new AdTx[]{co, ci}) if (t != null) { oldLegs.add(t.id()); oldDates.add(t.date()); }
                    String err = dropTransfer(oldLegs, List.of(lo, li), oldDates);
                    if (err != null) {
                        for (AdeskLink l : new AdeskLink[]{lo, li}) { l.setStatus(ERROR); l.setError(err); save(r, l); }
                        skip.add(o); skip.add(i);
                        r.inc("tr.error");
                        r.note(err);
                        continue;
                    }
                    for (AdeskLink l : new AdeskLink[]{lo, li}) { l.setStatus(DELETED); l.setHash(null); l.setError(null); save(r, l); }
                    taken.addAll(oldLegs);
                    r.inc("tr.fixed");
                    r.note("Adesk'da o'zgartirilgan perevod MoySklad bo'yicha tiklandi: " + p.out().number() + " → " + p.in().number() + " (" + drift + ")");
                }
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
    /** B6.1: Adesk perevod leglari MoySklad juftidan farqi (sana, summa, hisob); null — teng. */
    static String trDrift(AdTx o, AdTx i, long from, long to, long tiyin, LocalDate date) {
        List<String> d = new ArrayList<>();
        if (!date.equals(o.date()) || !date.equals(i.date())) d.add("Adesk sanasi " + o.date());
        if (tiyin(o.amount()) != tiyin || tiyin(i.amount()) != tiyin) d.add("summa");
        if (!Objects.equals(o.accountId(), from) || !Objects.equals(i.accountId(), to)) d.add("hisob");
        return d.isEmpty() ? null : String.join(", ", d);
    }

    /** extraDates — tekshiruv oynasiga qo'shimcha sanalar (Adesk'da boshqa sanaga surilgan leglar). */
    private String dropTransfer(List<Long> legIds, List<AdeskLink> links, Collection<LocalDate> extraDates) {
        String what = links.stream().map(l -> l.getName() == null ? l.getMsKey() : l.getName()).distinct().collect(java.util.stream.Collectors.joining(", "));
        try { ad.removeTransactions(legIds); }
        catch (AdeskException e) {
            if (e.fatal) throw e;
            return "Adesk perevodi o'chirilmadi (" + what + "; Adesk " + legIds + "): " + e.getMessage() + " — Adesk'da qo'lda o'chiring";
        }
        LocalDate lo = null, hi = null;
        List<LocalDate> dates = new ArrayList<>(extraDates);
        for (AdeskLink l : links) if (l.getDocDate() != null) dates.add(l.getDocDate());
        for (LocalDate d : dates) if (d != null) {
            if (lo == null || d.isBefore(lo)) lo = d;
            if (hi == null || d.isAfter(hi)) hi = d;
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
        boolean trName = expense != null && norm(expense).equals(norm(cfg.catTransfer()));
        // Chiqim «Перемещение» o'tkazma faqat qabul qiluvchi o'z firmamiz bo'lsa (garov, qarz, kontragentga berilgan pul — o'tkazma emas)
        boolean transfer = d.income() ? d.incomeTransfer() : trName && "organization".equals(d.agentType());
        Long cat, legacyCat;
        if (d.income()) cat = legacyCat = catByName(r, 1, transfer ? cfg.catTransfer() : cfg.catIncome());
        else if (transfer) cat = legacyCat = catByName(r, 2, cfg.catTransfer());
        else {
            String byName = trName ? OTHER_EXPENSE : expense;   // B5 dan oldingi qoida (jadval bo'lmasa — avvalgidek)
            // B5: jadvaldagi statya; firma bo'lmagan oluvchiga «Перемещение» — o'z qatori (standart «Прочие расходы»)
            Long table = r.catTable.get(trName ? NONFIRM_TRANSFER : d.expenseItemId());
            cat = table != null ? table : catByName(r, 2, byName);
            legacyCat = table != null ? r.catOut.get(byName) : cat;
        }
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
        String type = n.path("type").asText();
        String hash = origAd ? sha("AD", String.valueOf(acc), amount, d.date().toString(), String.valueOf(r.projectId))
                : txHash(type, acc, amount, d.date(), desc, r.projectId);
        String legacy = origAd ? null : legacyTxHash(type, acc, amount, d.date(), desc, legacyCat, ctr, r.projectId);
        return new TxWant(d, n, hash, legacy, acc, cat, ctr, origAd, legacyCat);
    }

    private Long catByName(AdeskRun r, int type, String name) {
        Long cat = (type == 1 ? r.catIn : r.catOut).get(name);
        return cat != null ? cat : category(r, type, name, ad.categories(), null, links(r, CATEGORY));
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
            case "retaildemand" -> "Розничная продажа";
            case "retailsalesreturn" -> "Розничный возврат";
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
                    boolean made = id != null && id != 0;   // shu so'rov yaratdi — statya bizniki
                    if (!made) id = existingTx(r, w);   // Adesk importedId takror bo'lsa yangisini yaratmay javobdan tushirib qoldiradi
                    if (id == null || id == 0) moneyErr(r, w.d(), links(r, MONEY).get(w.d().id()), "Adesk javobida operatsiya yo'q");
                    else { moneyOk(r, w, id, made ? w.cat() : null); r.inc(counter); }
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
        } catch (MsAuthException ex) {
            if (!ex.forbidden()) throw ex;   // B1: 401 — yurish to'xtaydi; 403 — shu hujjat xatosi
            log.warn("Kontragent bilan qayta qurilmadi (MS {}): {}", w.d().number(), ex.getMessage());
            return null;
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
        // 2026-11-29: boshqa MoySklad hujjatiga bog'langan operatsiya olinmaydi (ikki hujjat bitta operatsiyaga bog'lanib qolmasin)
        if (id != null && usedIds(links(r, MONEY)).contains(id)) id = null;
        if (id != null) r.inc("tx.relinked");
        return id;
    }

    /**
     * B2.3 (E10): MS → Adesk yaratishdan OLDIN Adesk'da shu hujjat qidiriladi — importedId «ms:&lt;id&gt;» bo'yicha, Adesk ro'yxatda uni
     * bermasa izoh («… · MS Приходный ордер №01307») + hisob + summa + sana bo'yicha. Topilsa (va boshqa hujjatga bog'lanmagan bo'lsa) —
     * bog'lanadi, yaratilmaydi: boshqa nusxa yoki javobi yo'qolgan oldingi so'rov yaratgan operatsiya takrorlanmaydi.
     * Faqat yaratiladiganlar sanalari oralig'i o'qiladi (inkremental yurishda arzon). Qaytadi — hali yaratilishi kerak bo'lganlar.
     */
    private List<TxWant> adoptExisting(AdeskRun r, List<TxWant> list, List<TxWant> fixOut) {
        if (list.isEmpty() || r.stopped()) return list;
        LocalDate lo = list.stream().map(w -> w.d().date()).min(Comparator.naturalOrder()).orElseThrow();
        LocalDate hi = list.stream().map(w -> w.d().date()).max(Comparator.naturalOrder()).orElseThrow();
        Set<Long> taken = usedIds(links(r, MONEY));
        Map<String, AdTx> byImported = new HashMap<>(), byKey = new HashMap<>();
        for (AdTx t : ad.transactions(lo, hi)) {
            if (t.planned() || t.transfer() || taken.contains(t.id())) continue;
            if (t.importedId() != null && !t.importedId().isBlank()) byImported.putIfAbsent(t.importedId().trim(), t);
            byKey.putIfAbsent(txKey(t.description(), t.accountId(), tiyin(t.amount()), t.date()), t);
        }
        if (byImported.isEmpty() && byKey.isEmpty()) return list;
        List<TxWant> rest = new ArrayList<>();
        for (TxWant w : list) {
            AdTx t = byImported.get(w.importedId());
            if (t == null) t = byKey.get(txKey(w.node().path("description").asText(""), w.acc(), w.d().sumTiyin(), w.d().date()));
            if (t != null && taken.add(t.id())) {
                moneyOk(r, w, t.id(), t.categoryId());   // statya — Adesk'dagisi
                r.inc("tx.relinked");
                if (differs(t, w)) fixOut.add(w);   // importedId mos, lekin summa/sana/hisob boshqa — yashirin qolmasin (statya — Adesk'niki, B5)
            } else rest.add(w);
        }
        return rest;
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

    /**
     * Yangilash tanasi. B5: statya, kontragent va «Учитывать в обязательствах» hech qachon yuborilmaydi — ular faqat yaratishda,
     * keyin Adesk egasiniki. Adesk'da kiritilgan (origin AD) operatsiyada izoh va loyiha ham Adesk'dagicha qoladi.
     */
    private static ObjectNode updNode(TxWant w, long id) {
        ObjectNode n = w.node().deepCopy();
        n.remove("importedId");
        n.remove("categoryId"); n.remove("contractorId"); n.remove("isCommitment");
        if (w.origAd()) { n.remove("description"); n.remove("projectId"); }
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
                if (chunk.size() == 1) {
                    AdeskLink l = chunk.get(0);
                    if (notFound(e.getMessage())) {   // Adesk'da allaqachon yo'q — bog'lanish yopiladi
                        l.setStatus(DELETED); l.setError("Adesk: " + e.getMessage());
                    } else {   // B2.6 (AUDIT 3.9-5): boshqa xato — Adesk'da hali bor; ERROR, keyingi yurishda qayta uriniladi
                        l.setStatus(ERROR); l.setError("Adesk'dan o'chirilmadi: " + e.getMessage());
                        r.inc("tx.error");
                    }
                    save(r, l);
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
        List<TxWant> recreate = new ArrayList<>(), fix = new ArrayList<>(), agents = new ArrayList<>();
        for (TxWant w : wants.values()) {
            AdeskLink l = L.get(w.d().id());
            if (!linked(l) || ERROR.equals(l.getStatus())) continue;
            if (l.getUpdatedAt() != null && !l.getUpdatedAt().isBefore(r.startedInstant)) continue;   // shu yurishda yozilgan — ishonchli
            AdTx t = byId.get(l.getAdeskId());
            if (t == null) recreate.add(w);
            else {
                if (differs(t, w)) fix.add(w);
                if (agentDiffers(t, w)) agents.add(w);
            }
        }
        if (recreate.size() > 20 && recreate.size() * 10 > wants.size()) {   // ro'yxat chala o'qilgan bo'lishi mumkin — dublikat xavfi
            r.note("Adesk operatsiyalar ro'yxatida " + recreate.size() + " ta bog'langan operatsiya ko'rinmadi — avtomatik tiklash o'tkazib yuborildi");
            recreate.clear();
        }
        for (TxWant w : recreate) { L.get(w.d().id()).setAdeskId(null); }
        createTx(r, recreate, "tx.restored");
        updateTx(r, fix, "tx.fixed");
        updateAgents(r, agents, byId);
        if (!r.stopped()) reverse.syncEdits(r, txs, from, to);   // Adesk'da tahrirlangan/o'chirilgan (origin AD) → MoySklad
        Set<Long> linkedIds = new HashSet<>();
        for (AdeskLink l : L.values()) if (linked(l)) linkedIds.add(l.getAdeskId());
        for (AdeskLink l : links(r, ADJUST).values()) if (linked(l)) linkedIds.add(l.getAdeskId());   // B4: korrektirovka — «qo'lda» emas
        if (cfg.reverse()) reverse.clearResolved(txs, from, to, linkedIds);
        List<AdTx> manual = txs.stream().filter(t -> !t.planned() && !linkedIds.contains(t.id())).toList();
        manual = dropBotDupes(r, manual);
        if (!r.stopped()) reverse.handle(r, manual);
    }

    /**
     * 2026-12-26 (user: qarzlar MoySklad bilan bir xil bo'lsin): MoySklad'da to'lovning egasi almashtirilsa, Adesk'da ham almashadi. Avval faqat
     * yaratishda yozilardi: xodimga yozilib, ertasiga ta'minotchiga o'tkazilgan to'lov Adesk'da xodim qarzi bo'lib qolardi.
     */
    static boolean agentDiffers(AdTx t, TxWant w) {
        return !w.origAd() && !t.transfer() && w.ctr() != null && !w.ctr().equals(t.contractorId());
    }

    /** Ko'pi bilan: bundan ortig'i egasi almashgani emas, kontragent bog'lanishlari buzilganining belgisi. */
    static final int AGENTS_MAX = 300;

    /** Oxirgi to'liq sinxronda egasi MoySklad'dagidan farq qilgan to'lovlar (yozilmaganlari). null — bot yongandan beri to'liq sinxron bo'lmagan. */
    public record AgentDiff(LocalDate date, String number, boolean income, long tiyin, String was, String now, long adeskId) {}
    private volatile List<AgentDiff> agentDiffs;
    public List<AgentDiff> agentDiffs() { return agentDiffs; }

    private void updateAgents(AdeskRun r, List<TxWant> list, Map<Long, AdTx> byId) {
        Map<Long, String> names = new HashMap<>();
        for (String k : List.of(CONTRACTOR, EMPLOYEE, ORGC)) for (AdeskLink l : links(r, k).values()) if (linked(l) && l.getName() != null) names.put(l.getAdeskId(), l.getName());
        Map<Long, TxWant> left = new LinkedHashMap<>();
        for (TxWant w : list) left.put(links(r, MONEY).get(w.d().id()).getAdeskId(), w);
        try {
            if (list.isEmpty()) return;
            if (!cfg.payAgents()) {   // tasdiqlanmaguncha faqat ro'yxat: 💳 Eski qarzlar → 👤 To'lov egalari
                r.note("Egasi MoySklad'dagidan farq qiladigan to'lovlar: " + list.size() + " ta — 💳 Eski qarzlar → 👤 To'lov egalari");
                return;
            }
            if (list.size() > AGENTS_MAX) {
                r.note("Egasi farq qiladigan to'lovlar juda ko'p (" + list.size() + ") — o'zgartirilmadi, kontragent bog'lanishlarini tekshiring");
                return;
            }
            // birinchisi yozilib tekshiriladi: Adesk rad etsa yoki boshqa maydonni ham o'zgartirsa, qolganiga tegilmaydi
            List<Map.Entry<Long, TxWant>> todo = new ArrayList<>(left.entrySet());
            if (!sendAgents(r, todo.subList(0, 1), byId, left)) {
                if (todo.size() > 1) r.note("Birinchi to'lov egasi to'g'ri almashmadi — qolgan " + (todo.size() - 1) + " tasiga tegilmadi");
                return;
            }
            sendAgents(r, todo.subList(1, todo.size()), byId, left);
        } finally {
            List<AgentDiff> out = new ArrayList<>();
            left.forEach((id, w) -> {
                AdTx t = byId.get(id);
                String was = t.contractorId() == null ? "—" : t.contractorName() != null && !t.contractorName().isBlank() ? t.contractorName() : names.getOrDefault(t.contractorId(), "#" + t.contractorId());
                out.add(new AgentDiff(w.d().date(), w.d().number(), w.d().income(), w.d().sumTiyin(), was, names.getOrDefault(w.ctr(), "#" + w.ctr()), id));
            });
            agentDiffs = List.copyOf(out);
        }
    }

    /** Yozadi va Adesk'dan qayta o'qib tekshiradi; to'g'ri almashgani left'dan chiqadi. false — bittasi bo'lsa ham o'tmadi. */
    private boolean sendAgents(AdeskRun r, List<Map.Entry<Long, TxWant>> part, Map<Long, AdTx> byId, Map<Long, TxWant> left) {
        List<Map.Entry<Long, TxWant>> sent = new ArrayList<>();
        boolean ok = true;
        for (var e : part) {
            if (r.stopped()) break;
            TxWant w = e.getValue();
            ObjectNode n = updNode(w, e.getKey());
            n.put("contractorId", w.ctr());
            if (byId.get(e.getKey()).contractorId() == null) n.put("isCommitment", true);   // kontragentsiz edi — yaratilgandagi qoida
            try { ad.updateTransactions(List.of(n)); sent.add(Map.entry(e.getKey(), w)); }
            catch (AdeskException x) {
                if (x.fatal) throw x;
                ok = false;
                r.inc("tx.agentError");
                r.note("MS №" + w.d().number() + " egasi almashmadi: " + x.getMessage());
            }
        }
        if (sent.isEmpty()) return ok;
        LocalDate lo = sent.stream().map(e -> e.getValue().d().date()).min(Comparator.naturalOrder()).orElseThrow();
        LocalDate hi = sent.stream().map(e -> e.getValue().d().date()).max(Comparator.naturalOrder()).orElseThrow();
        Map<Long, AdTx> now = new HashMap<>();
        for (AdTx t : ad.transactions(lo, hi)) now.put(t.id(), t);
        for (var e : sent) {
            AdTx was = byId.get(e.getKey()), t = now.get(e.getKey());
            String bad = t == null ? "qayta o'qilganda topilmadi" : !e.getValue().ctr().equals(t.contractorId()) ? "Adesk o'zgarishni qabul qilmadi"
                    : !Objects.equals(was.categoryId(), t.categoryId()) ? "egasi almashdi, lekin Adesk statyani ham o'zgartirdi (avval: " + was.categoryName() + ")"
                    : was.contractorId() != null && was.commitment() != null && !was.commitment().equals(t.commitment()) ? "egasi almashdi, lekin «в обязательствах» belgisi ham o'zgardi" : null;
            if (t != null && e.getValue().ctr().equals(t.contractorId())) left.remove(e.getKey());
            if (bad == null) {
                r.inc("tx.agent");
                log.info("Adesk: #{} (MS {}) egasi MoySklad bo'yicha almashtirildi: {} → {}", e.getKey(), e.getValue().d().number(), was.contractorId(), t.contractorId());
            } else {
                ok = false;
                r.inc("tx.agentError");
                r.note("MS №" + e.getValue().d().number() + " (Adesk #" + e.getKey() + "): " + bad);
            }
        }
        return ok;
    }

    private static boolean differs(AdTx t, TxWant w) {
        if (t.type() != (w.d().income() ? 1 : 2)) return true;
        if (!Objects.equals(t.accountId(), w.acc())) return true;
        if (tiyin(t.amount()) != w.d().sumTiyin()) return true;
        if (!Objects.equals(t.date(), w.d().date())) return true;
        if (w.origAd()) return false;
        // B5: statya solishtirilmaydi — Adesk'da egasi o'zgartirgan bo'lsa MoySklad'nikiga qaytarilmaydi; kontragent — agentDiffers
        Long wp = w.node().hasNonNull("projectId") ? w.node().path("projectId").asLong() : null;
        return !Objects.equals(t.projectId(), wp);
    }

    /** Yaratish/bog'lash: adCat — operatsiyaga qo'yilgan statya (noma'lum bo'lsa null). */
    private void moneyOk(AdeskRun r, TxWant w, long adeskId, Long adCat) {
        AdeskLink l = links(r, MONEY).get(w.d().id());
        if (l == null) { l = AdeskLink.builder().kind(MONEY).msKey(w.d().id()).build(); links(r, MONEY).put(w.d().id(), l); }
        l.setAdCat(adCat);
        moneyOk(r, w, adeskId);
    }

    /** Yangilash: statya yuborilmaydi — adCat o'zgarmaydi. */
    private void moneyOk(AdeskRun r, TxWant w, long adeskId) {
        MsMoneyDoc d = w.d();
        AdeskLink l = links(r, MONEY).get(d.id());
        if (l == null) l = AdeskLink.builder().kind(MONEY).msKey(d.id()).build();
        l.setAdeskId(adeskId); l.setHash(w.hash()); l.setStatus(OK); l.setError(null);
        l.setName(d.number()); l.setMsType(d.entity()); l.setDocDate(d.date()); l.setSumTiyin(d.signedTiyin()); l.setAccountKey(d.accountKey());
        if (!d.income()) l.setMsCat(d.expenseItemId() == null ? "" : d.expenseItemId());   // B5: yuborilgandagi statya (qayta yaratilganda ham)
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
        Map<String, String> ge = AdeskMsReader.goodsEntities(cfg.retail());   // B7: chakana — sozlama bilan
        ProdCtx pc = new ProdCtx();
        List<MsGoodsDoc> docs = new ArrayList<>();
        Set<String> movedOut = new LinkedHashSet<>();   // 7-band: davr boshidan oldinga ko'chirilgan (inkremental yurishda)
        Set<String> lagDone = new HashSet<>();
        if (only) {   // 🤖 MCP resync: id bo'yicha; izi tozalanadi — yangisi yaratiladi, eskisi o'chadi (Adesk'da yo'q bo'lsa ham)
            for (var e : r.only.entrySet()) {
                if (!ge.containsKey(e.getValue())) continue;
                Optional<MsGoodsDoc> g = msr.goodsDoc(e.getValue(), e.getKey());
                if (g.isEmpty()) continue;
                docs.add(g.get());
                AdeskLink gl = L.get(g.get().id());
                if (linked(gl)) gl.setHash(null);
            }
        } else for (String e : ge.keySet()) {
            // 403 — faqat shu tur to'xtaydi (kursori joyida qoladi); avval 403 bo'lgan tur o'z (orqadagi) kursoridan o'qiladi
            LocalDateTime lag = all ? null : cursor("commit." + e);
            LocalDateTime upd = all ? null : (lag != null && lag.isBefore(cur) ? lag : cur).minusMinutes(OVERLAP_MIN);
            try { docs.addAll(msr.goodsDocs(e, from, to, upd)); lagDone.add(e); }
            catch (MsAuthException ex) {
                if (!ex.forbidden()) throw ex;
                r.forbidden.add(e);
                r.note("MoySklad ruxsat bermadi (403): " + ruName(e) + " — shu tur o'tmadi, qolganlari o'tkazildi");
                continue;
            }
            // 2026-12-03 (7-band): davr boshidan oldinga ko'chirilgan otgruzka/priyomka — inkremental yurishda ham Adesk'dan olinadi
            if (!all) {
                try { movedOut.addAll(msr.goodsMovedBefore(e, from, upd)); }
                catch (MsAuthException ex) { if (!ex.forbidden()) throw ex; }
                catch (RuntimeException ex) { log.warn("Adesk: davrdan oldinga ko'chirilgan {} o'qilmadi: {}", e, ex.toString()); }
            }
        }
        Set<String> seen = new HashSet<>();
        Map<String, Map<String, String>> params = new HashMap<>();
        Map<String, Deque<AdCommit>> free = null;   // yaratishdan oldin bir marta o'qiladi; o'zgarish bo'lmasa so'rov ketmaydi
        Map<String, MsGoodsDoc> pendingRm = new LinkedHashMap<>();   // MoySklad'da o'tkazilmagan/bo'sh — Adesk'dan olinadi
        int i = 0;
        for (MsGoodsDoc d : docs) {
            if (r.stopped()) return;
            r.progress = (++i) + "/" + docs.size();
            seen.add(d.id());
            AdeskLink l = L.get(d.id());
            boolean empty = d.sumTiyin() <= 0;   // Adesk «amount ненулевым» talab qiladi — nol summali hujjat (tovarli bo'lsa ham) o'tmaydi
            if (!d.applicable() || empty) {
                if (linked(l)) { pendingRm.put(l.getMsKey(), d); continue; }   // B2.7: o'chirish ommaviy to'siqdan keyin
                markInactive(r, l, d);
                continue;
            }
            try {
                Map<String, String> p = commitParams(r, pc, d, cfg.returnsMode());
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
            } catch (MsAuthException e) {
                if (!e.forbidden()) throw e;   // 401 — yurish to'xtaydi; 403 (bitta bo'lim, masalan kontragent) — shu hujjat xatosi, qolganlari davom etadi
                commitErr(r, d, l, e.getMessage());
            } catch (Exception e) {
                commitErr(r, d, l, e.getMessage());
            }
        }
        // o'chiriladiganlar: MoySklad'da o'tkazilmagan/bo'sh bo'lib qolgan + (to'liq yurishda) MoySklad'da yo'q; o'qilmagan (403) tur — o'chirilmaydi
        List<AdeskLink> rm = new ArrayList<>();
        for (String k : pendingRm.keySet()) rm.add(L.get(k));
        for (String id : movedOut) {
            AdeskLink l = L.get(id);
            if (linked(l) && !seen.contains(id) && !rm.contains(l)) rm.add(l);
        }
        if (all && !r.stopped())
            for (AdeskLink l : new ArrayList<>(L.values()))
                // o'qilmagan tur (chakana o'chirilgan) — «MoySklad'da yo'q» emas, Adesk'dagisi qoladi
                if (linked(l) && !seen.contains(l.getMsKey()) && readable(r, l, ge.keySet())
                        && (l.getMsType() == null || ge.containsKey(l.getMsType()))) rm.add(l);
        if (!rm.isEmpty() && !r.stopped() && allowRemoval(r, COMMIT, rm.size(), linkedCount(L)))
            for (AdeskLink l : rm) {
                removeCommit(r, l);
                MsGoodsDoc d = pendingRm.get(l.getMsKey());
                AdeskLink now = L.get(l.getMsKey());
                if (d != null && now != null && DELETED.equals(now.getStatus())) markInactive(r, now, d);   // o'chmagan — ERROR, qayta uriniladi
            }
        if (all && !r.stopped()) dropUnusedApproval(r, COMMIT);
        if (all && !r.stopped()) {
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
        if (!r.stopped() && !only) advanceCursor(r, "commit", cur, ge.keySet(), lagDone);
    }

    /**
     * O'tkazilmagan yoki bo'sh hujjat (Adesk'da yo'q yoki endigina o'chirilgan): bo'sh (0 so'm) — SKIP «бўш ҳужжат» (solishtirishda alohida
     * sanaladi); o'tkazilmagan va oldin xatoli — SKIP (ro'yxatdan chiqadi).
     */
    private void markInactive(AdeskRun r, AdeskLink l, MsGoodsDoc d) {
        if (d.applicable()) {   // bo'sh hujjat (0 so'm, pozitsiyasiz) — balansga ta'siri yo'q; solishtirishda alohida sanaladi
            if (l == null) l = AdeskLink.builder().kind(COMMIT).msKey(d.id()).build();
            if (!SKIP.equals(l.getStatus())) {
                l.setStatus(SKIP); l.setError("бўш ҳужжат (0 сўм)");
                l.setName(d.number()); l.setMsType(d.entity()); l.setDocDate(d.date()); l.setSumTiyin(0L);
                save(r, l);
            }
        } else if (l != null && ERROR.equals(l.getStatus())) { l.setStatus(SKIP); save(r, l); }
    }

    /** Izoh boshi: «MS Отгрузка №14998». Bir xil hujjatni boshqa nusxa yozgan yozuvda ham aniqlash kaliti. */
    static String commitHead(MsGoodsDoc d) { return "MS " + ruName(d.entity()) + " №" + d.number(); }

    private static final java.util.regex.Pattern GOODS_HEAD =
            java.util.regex.Pattern.compile("MS (Отгрузка|Приёмка|Возврат покупателя|Возврат поставщику|Розничная продажа|Розничный возврат) №.+");

    /** Chakana savdo yozuvining bosh qismi («MS Розничная продажа №…»). */
    static boolean retailHead(String head) {
        return head != null && (head.startsWith("MS Розничная продажа №") || head.startsWith("MS Розничный возврат №"));
    }

    static final String RETAIL_BUYER = "Розничный покупатель";

    /**
     * B7: chakana savdo kontragenti — bitta «Розничный покупатель». Avval MoySklad'dagi shu nomli kontragentning Adesk bog'lanishi,
     * bo'lmasa sozlamadagi (oldin topilgan/yaratilgan), bo'lmasa Adesk'dagi shu nomli, bo'lmasa yangisi. Soxta CONTRACTOR bog'lanishi
     * yozilmaydi — Adesk → MoySklad bog'lanish kalitini MoySklad kontragenti id deb oladi.
     */
    private Long retailBuyer(AdeskRun r) {
        if (r.retailBuyer != null) return r.retailBuyer;
        Long id = null;
        for (AdeskLink l : links(r, CONTRACTOR).values())
            if (linked(l) && l.getName() != null && norm(l.getName()).equals(norm(RETAIL_BUYER))) { id = l.getAdeskId(); break; }
        if (id == null) id = cfg.get(AdeskConfig.RETAIL_BUYER).map(v -> { try { return Long.valueOf(v.trim()); } catch (NumberFormatException e) { return null; } }).orElse(null);
        if (id == null) {
            for (AdContractor c : ad.contractors()) if (norm(c.name()).equals(norm(RETAIL_BUYER))) { id = c.id(); break; }
            if (id == null) { id = ad.createContractor(RETAIL_BUYER, "", "", "MoySklad чакана савдо").id(); r.inc("ct.created"); }
            cfg.set(AdeskConfig.RETAIL_BUYER, String.valueOf(id));
        }
        r.retailBuyer = id;
        return id;
    }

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
    /**
     * «🧪 Bitta vozvratni sinash»: bitta xaridor qaytarishi uchun manfiy otgruzka variantlari ketma-ket — yaratiladi (izoh «🧪 SINOV · …»,
     * bot bog'lanishi va 🧹 unga tegmaydi), qayta o'qiladi va darhol o'chiriladi. Bog'lanish va boshqa hujjatlar o'zgarmaydi.
     */
    public String testReturnVariants(AdeskRun r, String msId) {
        AdeskLink l = links(r, COMMIT).get(msId);
        String entity = l == null || l.getMsType() == null ? "salesreturn" : l.getMsType();
        if (!customerReturn(entity)) throw new IllegalArgumentException("Faqat xaridor qaytarishi sinaladi (" + ruName(entity) + ")");
        MsGoodsDoc d = msr.goodsDoc(entity, msId).orElseThrow(() -> new IllegalArgumentException("MoySklad'da hujjat topilmadi"));
        if (!d.applicable() || d.sumTiyin() <= 0) throw new IllegalArgumentException("Hujjat o'tkazilmagan yoki bo'sh");
        r.orgs = msr.orgs();
        for (AdeskLink o : links(r, ORG).values()) if (linked(o)) r.orgLe.put(o.getMsKey(), o.getAdeskId());
        r.projectId = resolveProject(r);
        ProdCtx pc = new ProdCtx();
        StringBuilder sb = new StringBuilder("🧪 <b>Vozvrat sinovi</b> · ").append(uz.kassa.bot.TextUtil.esc(ruName(d.entity()))).append(" №")
                .append(uz.kassa.bot.TextUtil.esc(d.number())).append(" · ").append(d.date().format(java.time.format.DateTimeFormatter.ofPattern("dd.MM.yyyy")))
                .append(" · <b>").append(uz.kassa.bot.TextUtil.fmtTiyin(d.sumTiyin())).append("</b> so'm\n\n");
        for (String mode : List.of(AdeskConfig.RET_PRICE, AdeskConfig.RET_SUM)) {
            String label = AdeskConfig.RET_PRICE.equals(mode) ? "Narx manfiy, son musbat" : "Pozitsiyasiz, faqat summa";
            Map<String, String> p;
            try { p = commitParams(r, pc, d, mode); }
            catch (AdeskException e) { if (e.fatal) throw e; sb.append("❌ ").append(label).append(" — tayyorlanmadi: ").append(uz.kassa.bot.TextUtil.esc(e.getMessage())).append("\n"); continue; }
            catch (RuntimeException e) { sb.append("❌ ").append(label).append(" — tayyorlanmadi: ").append(uz.kassa.bot.TextUtil.esc(String.valueOf(e.getMessage()))).append("\n"); continue; }
            p.put("description", AdeskClient.cut("🧪 SINOV · " + p.get("description"), 510));
            long id;
            try { id = ad.createCommitment(p); }
            catch (AdeskException e) {
                if (e.fatal) throw e;
                sb.append("❌ ").append(label).append(" — Adesk rad etdi: ").append(uz.kassa.bot.TextUtil.esc(e.getMessage())).append("\n");
                continue;
            }
            // 2026-12-03: yaratilgan sinov yozuvi har qanday holatda o'chiriladi — qayta o'qish qanday xato bersa ham
            // (avval faqat AdeskException ushlanardi: «ro'yxat to'liq o'qilmadi» yoki ⏹ o'chirishni chetlab o'tib, manfiy «out» Adesk'da qolardi)
            AdCommit back = null;
            boolean readFailed = false;
            AdeskException fatal = null;
            try { back = ad.commitments(d.date(), d.date()).stream().filter(c -> c.id() == id).findFirst().orElse(null); }
            catch (AdeskException e) { readFailed = true; if (e.fatal) fatal = e; }
            catch (RuntimeException e) { readFailed = true; }
            String clean;
            boolean removed = false;
            try { ad.removeCommitment(id); removed = true; clean = "sinov yozuvi o'chirildi"; }
            catch (RuntimeException e) {
                if (fatal == null && e instanceof AdeskException ae && ae.fatal) fatal = ae;
                clean = "⚠️ sinov yozuvi #" + id + " o'chmadi — Adesk'da qo'lda o'chiring";
            }
            if (fatal != null)
                throw new AdeskException(fatal.http, fatal.code, fatal.getMessage()
                        + (removed ? " · sinov yozuvi #" + id + " o'chirildi" : " · ⚠️ sinov yozuvi #" + id + " Adesk'da qoldi — qo'lda o'chiring"), true);
            sb.append("✅ ").append(label).append(" — qabul qilindi: Adesk #").append(id);
            if (back != null) {
                long t = tiyin(back.amount());
                sb.append(" · ").append(back.type() == 2 ? "out" : "in").append(" · ").append(t < 0 ? "−" : "").append(uz.kassa.bot.TextUtil.fmtTiyin(Math.abs(t)));
            } else sb.append(readFailed ? " · qayta o'qilmadi" : " · ro'yxatda ko'rinmadi");
            sb.append(" · ").append(clean).append("\n");
            r.inc("ret.test");
        }
        return sb.append("\n<i>Ommaviy hech narsa o'zgarmadi. Ishlagan variantni «↩️ Возврат → Выручка» da tanlang va Adesk P&L'da Выручка kamayganini tekshiring.</i>").toString();
    }

    /** Xaridor qaytarishi (oddiy va chakana). */
    public static boolean customerReturn(String entity) { return "salesreturn".equals(entity) || "retailsalesreturn".equals(entity); }

    private static AdCommit takeFree(Map<String, Deque<AdCommit>> free, MsGoodsDoc d, Map<String, String> params) {
        long signed = params.containsKey("amount") ? tiyin(new BigDecimal(params.get("amount"))) : d.sumTiyin();   // manfiy qaytarish ham
        Deque<AdCommit> q = free.get(commitKey(commitHead(d), d.date(), signed));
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

    private Map<String, String> commitParams(AdeskRun r, ProdCtx pc, MsGoodsDoc d, String returnsMode) {
        Long le = r.orgLe.get(d.orgId());
        if (le == null) throw new IllegalStateException("yuridik shaxs Adesk'da yo'q");
        Long ctr = AdeskMsReader.RETAIL_ENTITIES.containsKey(d.entity()) ? retailBuyer(r)   // B7: bitta umumiy kontragent
                : contractorFor(r, d.agentType(), d.agentId(), d.orgId(), true);
        if (ctr == null) throw new IllegalStateException("kontragent sifatida tashkilotning o'zi turibdi — MoySklad'da xaridor/yetkazuvchini tanlang");
        Map<String, String> p = new LinkedHashMap<>();
        // xaridor qaytarishi (sozlama bilan) — manfiy «out»: Adesk P&L Выручка'si qaytarish oyida kamayadi, ombor/qarzga ta'siri o'sha.
        // Adesk manfiy sonni rad etdi: price — son musbat, narx manfiy; sum — pozitsiyasiz, faqat manfiy summa
        String mode = customerReturn(d.entity()) && returnsMode != null ? returnsMode : AdeskConfig.RET_OFF;
        boolean neg = !AdeskConfig.RET_OFF.equals(mode);
        p.put("amount", som(neg ? -d.sumTiyin() : d.sumTiyin()).toPlainString());
        p.put("type", neg ? "out" : AdeskMsReader.ALL_GOODS.get(d.entity()));
        p.put("date", d.date().toString());
        p.put("contractor", String.valueOf(ctr));
        p.put("legal_entity", String.valueOf(le));
        p.put("currency", cfg.currency());
        // 2026-10-10: otgruzka/priyomka ham operatsiyalar kabi «Asosiy» proyektida — proyekt sahifasida (Отгрузки, Выручка) ko'rinsin
        // 2026-11-04: yetkazuvchiga qaytarish tushum emas: proyektli «out» Adesk Выручка'siga kiradi, proyektsizi faqat ombor va kontragent qarzini o'zgartiradi
        if (r.projectId != null && !"purchasereturn".equals(d.entity())) p.put("project", String.valueOf(r.projectId));
        p.put("description", commitDesc(d));
        if (neg && AdeskConfig.RET_SUM.equals(mode)) return p;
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
            p.put("product-" + i + "-price", q == 0 ? som(neg ? -ps.priceTiyin() : ps.priceTiyin()).toPlainString()
                    : priceText((neg ? -1 : 1) * e.getValue()[1], q));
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

    /** Adesk «obyekt topilmadi» javobi — o'chirilgan deb hisoblash mumkin bo'lgan yagona xato. */
    static boolean notFound(String msg) {
        if (msg == null) return false;
        String m = msg.toLowerCase();
        return m.contains("не удается найти") || m.contains("не найден");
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
        for (String e : AdeskMsReader.MONEY_ENTITIES) cfg.set(AdeskConfig.CURSOR + "money." + e, "");   // 403 dan qolgan orqadagi kursorlar
        for (String e : AdeskMsReader.ALL_GOODS.keySet()) cfg.set(AdeskConfig.CURSOR + "commit." + e, "");
    }

    /* ==================== yordamchilar ==================== */

    static BigDecimal som(long tiyin) { return BigDecimal.valueOf(tiyin, 2); }

    /** Boshlang'ich partiya narxi: Adesk 0 ni «Обязательное поле» deb rad etadi — tannarxi yo'q tovarga 1 tiyin. */
    static String batchPrice(long tiyin) { return som(Math.max(1, tiyin)).toPlainString(); }

    public static long tiyin(BigDecimal som) {
        return som == null ? 0 : som.movePointRight(2).setScale(0, java.math.RoundingMode.HALF_UP).longValue();
    }

    /** Birlashtirilgan qator narxi (so'm): butun tiyinga bo'linmasa — 4 xonagacha. */
    static String priceText(double sumTiyin, double q) {
        long avg = Math.round(sumTiyin / q);
        if (Math.abs(sumTiyin / q - avg) > 0.0001)
            return BigDecimal.valueOf(sumTiyin / q / 100).setScale(4, java.math.RoundingMode.HALF_UP).stripTrailingZeros().toPlainString();
        return som(avg).toPlainString();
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
