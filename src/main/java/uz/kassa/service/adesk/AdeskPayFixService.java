package uz.kassa.service.adesk;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import uz.kassa.domain.AdeskLink;
import uz.kassa.repo.AdeskLinkRepo;
import uz.kassa.service.adesk.AdeskClient.AdCategory;
import uz.kassa.service.adesk.AdeskClient.AdTx;
import uz.kassa.service.adesk.AdeskHttp.AdeskException;

import java.time.Instant;
import java.time.LocalDate;
import java.util.*;

import static uz.kassa.domain.AdeskLink.*;

/**
 * 2026-12-26 «🧰 Xizmat xarajatlari»ning to'lov qismi. Xarajat statyali to'lov «Учитывать в обязательствах» bilan — foydadan ayriladi VA
 * «bizga qarz» bo'lib qoladi. Oluvchiga qarab tuzatiladi (uchalasi ham Adesk'da qo'lda sinalgan, 26.12):
 * NONE — xodim yoki o'z firmamiz, har qanday dividend: belgi olinadi — xarajat qoladi, debitorda turmaydi (user 2026-12-26);
 * SERVICE — qolgan hamma kontragent: statya «Xizmat haqi hisob-kitobi» (ОПиУ'da xarajat emas), belgi qoladi — to'lov faqat qarzni yopadi,
 *   qarzi MoySklad'dagidek (01.09 gacha bo'lgan eski qarz to'lovi ham shu yo'l bilan yopiladi; xarajat priyomkadan keladi).
 * Boshqa sanaga hisoblangan SERVICE to'lovi (user 2026-12-26): sana to'lov kuniga qaytariladi, aks holda Adesk qarzni o'zi yopadi va
 *   priyomkadagi oylik to'lanmagandek qoladi. Boshqa guruhda bunday to'lovga, Adesk'da kiritilgan yoki statyasi qo'lda o'zgartirilganiga tegilmaydi.
 * O'z firma yoki xodimga «Закупка товаров» (user 2026-12-26): MoySklad'da qarz emas — statya «Прочие расходы», belgi olinadi
 *   (faqat belgisi olinsa balans buzilardi); egasi MoySklad'da ta'minotchiga almashsa asliga qaytadi.
 * Avvalgi holat adesk_link kind=PAYFIX da: kalit — MoySklad hujjati, adCat — eski statya, msCat — eski начисление sanasi, hash — bot yozgan «statya|belgi».
 */
@Service
@RequiredArgsConstructor
public class AdeskPayFixService {

    public enum Group { NONE, SERVICE }

    /** Hisob-kitob statyasi nomi (boshlanishi bo'yicha qidiriladi). */
    static final String SETTLE_NAME = "Xizmat haqi hisob-kitobi";
    /** O'z firma va xodimga «Закупка» shu statyaga o'tadi. */
    static final String OTHER_NAME = "Прочие расходы";
    private static final int BATCH = 50;
    private static final long TRIAL_MIN = 100_000_00L;

    private final AdeskConfig cfg;
    private final AdeskClient ad;
    private final AdeskLinkRepo repo;
    private final AdeskSyncService sync;

    /** Bitta to'lovning yangi holati; original — eski statya (belgi doim yoqiq edi); accrual — eski начисление sanasi (siljitilgan bo'lsa). */
    record Change(AdTx tx, AdeskLink money, Group group, Long original, Long category, boolean flag, LocalDate accrual) {}

    /** Tegilmaydigan to'lov va sababi. */
    public record Left(AdTx tx, String why) {}

    /** shifted — boshqa sanaga hisoblangan: Adesk qarzini o'zi yopadi, balansga ta'siri yo'q. */
    public record Scan(List<Change> changes, List<Left> skipped, List<Left> shifted) {
        public int count(Group g) { return (int) changes.stream().filter(c -> c.group() == g).count(); }
        public long sum(Group g) { return changes.stream().filter(c -> c.group() == g).mapToLong(c -> -c.tx().signedTiyin()).sum(); }
        /** NONE ichidan: o'z firma yoki xodimga «Закупка» — «Прочие расходы»ga o'tadiganlar {soni, summasi}. */
        public long[] purchases() {
            long[] n = new long[2];
            for (Change c : changes) if (c.group() == Group.NONE && !c.original().equals(c.category())) { n[0]++; n[1] -= c.tx().signedTiyin(); }
            return n;
        }
        public static long sum(List<Left> l) { return l.stream().mapToLong(x -> -x.tx().signedTiyin()).sum(); }
    }

    public record Trial(Group group, LocalDate date, String contractor, String number, long tiyin) {}

    /* ==================== faqat o'qiydi ==================== */

    public Scan scan(LocalDate from, LocalDate to, Map<Long, Group> groups) {
        Map<Long, AdeskLink> money = new HashMap<>();
        for (AdeskLink l : repo.findByKind(MONEY)) if (AdeskSyncService.linked(l)) money.put(l.getAdeskId(), l);
        Map<String, AdeskLink> fixes = new HashMap<>();
        for (AdeskLink l : repo.findByKind(PAYFIX)) if (AdeskSyncService.linked(l)) fixes.put(l.getMsKey(), l);
        List<AdCategory> cats = ad.categories();
        Long settle = settle(cats);
        Long other = other(cats);
        Set<Long> owner = new HashSet<>(), goods = new HashSet<>();
        for (AdCategory c : cats) { if (c.ownerTransfer()) owner.add(c.id()); if (isPurchase(c.name())) goods.add(c.id()); }
        List<Change> out = new ArrayList<>();
        List<Left> skipped = new ArrayList<>(), shifted = new ArrayList<>();
        for (AdTx t : ad.transactions(from, to)) {
            if (t.income() || t.transfer() || t.planned() || t.contractorId() == null || t.categoryId() == null) continue;
            AdeskLink ml = money.get(t.id());
            AdeskLink fix = ml == null ? null : fixes.get(ml.getMsKey());
            boolean managed = fix != null && fix.getAdeskId().equals(t.id()) && ours(fix, t, settle, other);
            // guruhi aniq NONE (xodim yoki o'z firma) — ro'yxatda yo'q kontragentning «Закупка»siga tegilmaydi
            boolean own = groups.get(t.contractorId()) == Group.NONE;
            boolean purchase = goods.contains(managed ? fix.getAdCat() : t.categoryId());
            if (!managed && fix != null && fix.getAdeskId().equals(t.id()) && OK.equals(fix.getStatus())) {
                skipped.add(new Left(t, "bot tuzatgandan keyin Adesk'da qo'lda o'zgartirilgan"));   // odam qarori ustun
                continue;
            }
            if (!managed) {
                if (!(purchase ? own : AdeskBalanceService.isExpense(t)) || Boolean.FALSE.equals(t.commitment())) continue;
                if (t.commitment() == null) { skipped.add(new Left(t, "Adesk belgini bermadi")); continue; }
            }
            Long original = managed ? fix.getAdCat() : t.categoryId();
            Group g = isDividend(t.categoryName()) || owner.contains(original) ? Group.NONE : groups.getOrDefault(t.contractorId(), Group.NONE);
            LocalDate was = managed ? was(fix) : shifted(t) ? t.accrual() : null;
            if (shifted(t)) {
                if (managed && !(ERROR.equals(fix.getStatus()) && was != null)) {   // odam qarori ustun
                    if (Boolean.TRUE.equals(t.commitment())) skipped.add(new Left(t, "bot tuzatgandan keyin Adesk'da boshqa sanaga hisoblangan"));
                    continue;
                }
                if (!managed && (g != Group.SERVICE || ml == null || FROM_AD.equals(ml.getOrigin()))) {
                    shifted.add(new Left(t, "boshqa sanaga hisoblangan, balansga ta'siri yo'q"));
                    continue;
                }
            }
            if (ml == null || FROM_AD.equals(ml.getOrigin())) { skipped.add(new Left(t, "Adesk'da kiritilgan")); continue; }
            if ((g == Group.SERVICE || purchase) && !managed && ml.getAdCat() != null && !ml.getAdCat().equals(t.categoryId())) {
                skipped.add(new Left(t, "statyasi Adesk'da qo'lda o'zgartirilgan"));
                continue;
            }
            if (purchase && g == Group.NONE && other == null) { skipped.add(new Left(t, "Adesk'da «" + OTHER_NAME + "» statyasi bitta emas")); continue; }
            Long cat = purchase ? (g == Group.NONE ? other : original) : g == Group.SERVICE ? settle : original;
            boolean flag = g != Group.NONE;
            // javobi yo'qolgan, lekin aslida o'tgan yozuv (ERROR) — bir marta takrorlanib OK bo'ladi
            if (state(cat, flag).equals(state(t.categoryId(), t.commitment())) && !(managed && ERROR.equals(fix.getStatus()))) continue;
            out.add(new Change(t, ml, g, original, cat, flag, was));
        }
        return new Scan(out, skipped, shifted);
    }

    /** {belgisi olingan, statyasi almashtirilgan, xato}. */
    public int[] counts() {
        int[] c = new int[3];
        for (AdeskLink l : repo.findByKind(PAYFIX)) {
            if (ERROR.equals(l.getStatus())) c[2]++;
            else if (AdeskSyncService.linked(l)) c[l.getHash() != null && l.getHash().endsWith("|1") ? 1 : 0]++;
        }
        return c;
    }

    /** Adesk kontragentsiz (majburiyatsiz) qabul qilmasligi mumkin bo'lgan statyalar — belgisi olinadiganlar orasida. */
    public Set<String> forced(Scan s) {
        Set<String> n = new TreeSet<>();
        for (Change x : s.changes()) if (x.group() == Group.NONE && cfg.needCtrCategories().contains(x.category())) n.add(String.valueOf(x.tx().categoryName()));
        return n;
    }

    /** Yozadi va qayta o'qib tekshiradi: Adesk «ok» deb javob berib, belgini o'zgartirmagan bo'lishi mumkin. {tuzatildi, xato}. */
    int[] fix(AdeskRun r, LocalDate from, LocalDate to, Map<Long, Group> groups) {
        List<Change> list = probe(scan(from, to, groups).changes());
        if (list.isEmpty()) return new int[2];
        int[] c = write(r, list);
        if (c[0] == 0) return c;
        Map<Long, AdTx> now = new HashMap<>();
        for (AdTx t : ad.transactions(from, to)) now.put(t.id(), t);
        for (Change x : list) {
            AdeskLink l = repo.findByKindAndMsKey(PAYFIX, x.money().getMsKey()).orElse(null);
            if (l == null || !OK.equals(l.getStatus()) || !state(x.category(), x.flag()).equals(l.getHash())) continue;   // yozilmagan
            AdTx t = now.get(x.tx().id());
            boolean date = t == null || x.accrual() == null || !shifted(t);
            if (t != null && date && state(t.categoryId(), t.commitment()).equals(l.getHash())) continue;
            save(r, x, ERROR, t == null ? "yozilgach Adesk ro'yxatida ko'rinmadi" : t.commitment() == null ? "Adesk belgini bermadi — tekshirib bo'lmadi"
                    : !date ? "Adesk начисление sanasini o'zgartirmadi" : "Adesk o'zgarishni qabul qilmadi (statya yoki belgi eskicha)");
            if (t != null) moneyCat(r, x.money(), t.categoryId());
            c[0]--; c[1]++;
            r.inc("pf.error");
        }
        return c;
    }

    /** Sanasi siljitilgan to'lovlar: birinchisi Adesk'da tasdiqlanmaguncha bir yurishda faqat bittasi (eng kichigi) yoziladi. */
    private List<Change> probe(List<Change> all) {
        for (AdeskLink l : repo.findByKind(PAYFIX)) if (l.ok() && was(l) != null) return all;
        Change one = all.stream().filter(x -> shifted(x.tx())).min(Comparator.comparingLong((Change x) -> -x.tx().signedTiyin()).thenComparing(x -> x.tx().id())).orElse(null);
        return one == null ? all : all.stream().filter(x -> x == one || !shifted(x.tx())).toList();
    }

    /* ==================== yozish ==================== */

    /** {o'zgartirildi, xato}. */
    int[] write(AdeskRun r, List<Change> list) {
        int[] c = new int[2];
        for (int i = 0; i < list.size() && !r.stopped(); i += BATCH) {
            List<Change> chunk = list.subList(i, Math.min(list.size(), i + BATCH));
            r.progress = "to'lovlar " + Math.min(list.size(), i + BATCH) + "/" + list.size();
            chunk(r, chunk, c);
        }
        return c;
    }

    private void chunk(AdeskRun r, List<Change> chunk, int[] c) {
        // eski holat so'rovdan OLDIN saqlanadi: javob yo'qolsa ham ortga qaytarish mumkin, keyingi o'qishda haqiqiy holat aniqlanadi
        for (Change x : chunk) save(r, x, ERROR, "to'lov tuzatilmoqda edi — tugmani qayta bosing");
        try {
            ad.updateTransactions(chunk.stream().map(x -> node(x.tx(), x.category(), x.flag(), x.accrual() != null ? x.tx().date() : null)).toList());
            for (Change x : chunk) { save(r, x, OK, null); moneyCat(r, x.money(), x.category()); c[0]++; r.inc("pf.updated"); }
        } catch (AdeskException e) {
            if (e.fatal) throw e;
            if (chunk.size() > 1) { for (Change x : chunk) if (!r.stopped()) chunk(r, List.of(x), c); return; }
            save(r, chunk.get(0), ERROR, e.getMessage());
            c[1]++;
            r.inc("pf.error");
        }
    }

    /**
     * Sinov: har guruhdan bitta — yopilgan oydagi eng kichik to'lov. Yozilgach qayta o'qiladi: statya va belgidan boshqa hech narsa
     * o'zgarmagan bo'lishi shart, aks holda darhol eski holatiga qaytariladi va xato beriladi.
     */
    public List<Trial> trial(AdeskRun r, Map<Long, Group> groups) {
        LocalDate month = cfg.today().withDayOfMonth(1);
        LocalDate from = cfg.start().withDayOfMonth(1).plusMonths(1);   // birinchi oy farqi boshlang'ich kapitalga singadi
        if (!from.isBefore(month)) throw new IllegalStateException("sinov uchun yopilgan oy hali yo'q");
        Scan s = scan(from, month.minusDays(1), groups);
        List<Trial> out = new ArrayList<>();
        for (Group g : List.of(Group.NONE, Group.SERVICE)) {
            Change x = s.changes().stream().filter(y -> y.group() == g && -y.tx().signedTiyin() >= TRIAL_MIN)
                    .min(Comparator.comparing((Change y) -> !(g == Group.NONE && cfg.needCtrCategories().contains(y.category())))   // rad etilishi mumkin bo'lgani avval sinaladi
                            .thenComparingLong(y -> -y.tx().signedTiyin()).thenComparing(y -> y.tx().id())).orElse(null);
            if (x == null) continue;
            int[] c = write(r, List.of(x));
            if (c[0] == 0) throw new IllegalStateException("sinov to'lovi o'zgarmadi — sababi 📒 Adesk → ⚠️ Xatolar'da");
            AdTx now = ad.transaction(x.tx().id()).orElse(null);
            String bad = now == null ? "to'lov Adesk'da topilmadi" : difference(x, now);
            if (bad != null) {
                if (now != null) revert(r, x.tx(), x.original(), repo.findByKindAndMsKey(PAYFIX, x.money().getMsKey()).orElse(null), x.money());
                throw new IllegalStateException("sinov to'xtatildi (№" + x.money().getName() + "): " + bad
                        + (now == null ? "" : " — eski holatiga qaytarildi, Adesk'da tekshiring"));
            }
            out.add(new Trial(g, x.tx().date(), x.tx().contractorName(), String.valueOf(x.money().getName()), -x.tx().signedTiyin()));
        }
        return out;
    }

    private static String difference(Change x, AdTx now) {
        AdTx was = x.tx();
        if (was.amount().compareTo(now.amount()) != 0) return "summa o'zgarib qoldi";
        if (!was.date().equals(now.date())) return "sana o'zgarib qoldi";
        if (!Objects.equals(was.accountId(), now.accountId())) return "hisob o'zgarib qoldi";
        if (!Objects.equals(was.contractorId(), now.contractorId())) return "kontragent o'zgarib qoldi";
        if (!Objects.equals(was.projectId(), now.projectId())) return "proyekt o'zgarib qoldi";
        if (!Objects.equals(was.description(), now.description())) return "izoh o'zgarib qoldi";
        if (!Objects.equals(was.importedId(), now.importedId())) return "import belgisi o'zgarib qoldi";
        if (x.accrual() != null ? shifted(now) : !Objects.equals(was.accrual(), now.accrual())) return "начисление sanasi o'zgarib qoldi";
        if (!Objects.equals(x.category(), now.categoryId())) return "statya kutilgandek emas";
        if (now.commitment() == null) return "Adesk javobida belgi yo'q, tekshirib bo'lmadi";
        if (now.commitment() != x.flag()) return "belgi kutilgandek emas";
        return null;
    }

    /** Ortga: bot o'zgartirgan va hali o'sha holatda turgan to'lovlar eski statya va belgisiga qaytadi. {qaytdi, xato, qo'lda o'zgargan/yo'q}. */
    public int[] removeAll(AdeskRun r) {
        int[] c = new int[3];
        Map<Long, AdeskLink> fixes = new LinkedHashMap<>();
        for (AdeskLink l : repo.findByKind(PAYFIX)) if (AdeskSyncService.linked(l)) fixes.put(l.getAdeskId(), l);
        if (fixes.isEmpty()) return c;
        Map<Long, AdeskLink> money = new HashMap<>();
        for (AdeskLink l : repo.findByKind(MONEY)) if (AdeskSyncService.linked(l)) money.put(l.getAdeskId(), l);
        List<AdCategory> cats = ad.categories();
        Long settle, other = other(cats);
        try { settle = settle(cats); } catch (IllegalStateException e) { settle = null; }   // statya o'chirilgan bo'lsa ham qaytarish ishlaydi
        LocalDate lo = fixes.values().stream().map(AdeskLink::getDocDate).min(Comparator.naturalOrder()).orElseThrow();
        Map<Long, AdTx> txs = new HashMap<>();
        for (AdTx t : ad.transactions(lo.minusDays(3), cfg.today())) txs.put(t.id(), t);
        for (AdeskLink l : fixes.values()) {
            if (r.stopped()) break;
            AdTx t = txs.get(l.getAdeskId());
            if (t == null || !ours(l, t, settle, other)) {
                boolean untouched = t != null && state(t.categoryId(), t.commitment()).equals(state(l.getAdCat(), true));   // yozilmay qolgan — allaqachon eski holatida
                close(l);
                if (!untouched) c[2]++;
                continue;
            }
            if (revert(r, t, l.getAdCat(), l, money.get(t.id()))) c[0]++; else c[1]++;
            r.progress = String.valueOf(c[0] + c[1]);
        }
        return c;
    }

    private boolean revert(AdeskRun r, AdTx t, Long category, AdeskLink fix, AdeskLink money) {
        try {
            ad.updateTransactions(List.of(node(t, category, true, fix == null ? null : was(fix))));
            moneyCat(r, money, category);
            if (fix != null) close(fix);
            return true;
        } catch (AdeskException e) {
            if (e.fatal) throw e;
            if (fix != null) { fix.setStatus(ERROR); fix.setError("eski holatiga qaytmadi: " + e.getMessage()); fix.setUpdatedAt(Instant.now()); repo.save(fix); }
            return false;
        }
    }

    /* ==================== yordamchilar ==================== */

    /** Adesk egasi ochgan statya. Topilmasa yozilmaydi: noto'g'ri turdagi statya xarajatni yana ikki marta sanaydi. */
    Long settleCategory() { return settle(ad.categories()); }

    private static Long settle(List<AdCategory> cats) {
        String want = AdeskSyncService.norm(SETTLE_NAME);
        List<AdCategory> found = cats.stream().filter(c -> c.type() == 2 && !c.archived() && AdeskSyncService.norm(c.name()).startsWith(want)).toList();
        if (found.size() != 1) throw new IllegalStateException(found.isEmpty() ? "Adesk'da «" + SETTLE_NAME + "» statyasi topilmadi"
                : "Adesk'da «" + SETTLE_NAME + "» nomli statya " + found.size() + " ta — bittasini qoldiring");
        return found.get(0).id();
    }

    /** «Прочие расходы»; topilmasa yoki bittadan ko'p bo'lsa null — faqat «Закупка»lar kutib turadi. */
    private static Long other(List<AdCategory> cats) {
        String want = AdeskSyncService.norm(OTHER_NAME);
        List<AdCategory> found = cats.stream().filter(c -> c.type() == 2 && !c.archived() && AdeskSyncService.norm(c.name()).equals(want)).toList();
        return found.size() == 1 ? found.get(0).id() : null;
    }

    private static boolean isPurchase(String category) { return category != null && category.toLowerCase().startsWith("закуп"); }

    private static boolean shifted(AdTx t) { return t.accrual() != null && !t.accrual().equals(t.date()); }

    /** PAYFIX'da saqlangan eski начисление sanasi. */
    private static LocalDate was(AdeskLink fix) { return fix.getMsCat() == null ? null : LocalDate.parse(fix.getMsCat()); }

    private static boolean isDividend(String category) { return category != null && category.toLowerCase().contains("дивиденд"); }

    private static String state(Long category, Boolean flag) { return category + "|" + (flag == null ? "?" : flag ? "1" : "0"); }

    /**
     * To'lov bot qo'ygan holatda turibdimi. Oxirgi yozish xato bo'lgan bo'lsa (rad yoki javobsiz) saqlangan iz aniq emas —
     * bot qo'yishi mumkin bo'lgan hamma holat tan olinadi, aks holda avvalgi tuzatish ortga qaytmay qolardi.
     */
    private static boolean ours(AdeskLink fix, AdTx t, Long settle, Long other) {
        String now = state(t.categoryId(), t.commitment());
        return now.equals(fix.getHash()) || ERROR.equals(fix.getStatus())
                && (now.equals(state(fix.getAdCat(), false)) || settle != null && now.equals(state(settle, true)) || other != null && now.equals(state(other, false)));
    }

    /** Izoh va proyekt yuborilmaydi (yuborilmagan maydon Adesk'da saqlanadi — updNode'dagi kabi); qolgani o'qilgan qiymatida. */
    private static ObjectNode node(AdTx t, Long category, boolean flag, LocalDate accrual) {
        ObjectNode n = JsonNodeFactory.instance.objectNode();
        n.put("id", t.id());
        n.put("type", "outcome");
        n.put("bankAccountId", t.accountId());
        n.put("amount", t.amount().toPlainString());
        n.put("date", t.date().toString());
        n.put("categoryId", category);
        n.put("contractorId", t.contractorId());
        n.put("isCommitment", flag);
        if (accrual != null) n.put("relatedDate", accrual.toString());
        return n;
    }

    /** MONEY bog'lanishidagi «bot qo'ygan statya» — kunlik «Adesk'da qo'lda o'zgartirilgan» soniga tushmasin. */
    private void moneyCat(AdeskRun r, AdeskLink money, Long category) {
        if (money == null || Objects.equals(money.getAdCat(), category)) return;
        AdeskLink l = sync.links(r, MONEY).getOrDefault(money.getMsKey(), money);
        l.setAdCat(category);
        sync.links(r, MONEY).put(l.getMsKey(), repo.save(l));
    }

    private void close(AdeskLink l) {
        l.setStatus(DELETED); l.setError(null); l.setUpdatedAt(Instant.now());
        repo.save(l);
    }

    private void save(AdeskRun r, Change x, String status, String error) {
        AdeskLink l = repo.findByKindAndMsKey(PAYFIX, x.money().getMsKey()).orElseGet(() -> AdeskLink.builder().kind(PAYFIX).msKey(x.money().getMsKey()).build());
        l.setAdeskId(x.tx().id());
        l.setAdCat(x.original());
        l.setMsCat(x.accrual() == null ? null : x.accrual().toString());
        l.setHash(state(x.category(), x.flag()));
        l.setMsType(x.money().getMsType());
        l.setName(x.money().getName()); l.setDocDate(x.tx().date()); l.setSumTiyin(-x.tx().signedTiyin());
        l.setStatus(status); l.setError(error); l.setUpdatedAt(Instant.now());
        repo.save(l);
    }
}
