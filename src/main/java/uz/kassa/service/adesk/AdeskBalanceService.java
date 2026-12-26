package uz.kassa.service.adesk;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import uz.kassa.domain.AdeskLink;
import uz.kassa.repo.AdeskLinkRepo;
import uz.kassa.service.adesk.AdeskClient.AdProduct;
import uz.kassa.service.adesk.AdeskClient.AdTx;
import uz.kassa.service.adesk.AdeskMsReader.MsGoodsDoc;
import uz.kassa.service.adesk.AdeskMsReader.MsPos;

import java.time.LocalDate;
import java.time.YearMonth;
import java.util.*;

import static uz.kassa.domain.AdeskLink.*;

/**
 * 2026-12-25 «⚖️ Balans farqi»: Adesk «Сейчас баланс расходится» sabablari oyma-oy. FAQAT O'QIYDI.
 * 1) Xarajat statyali to'lov «Учитывать в обязательствах» bilan — foydadan ayriladi VA «bizga qarz» bo'lib qoladi: aktiv ortiqcha (+).
 * 2) Adesk'da XIZMAT turidagi pozitsiyali priyomka («Нам оказали услугу») — qarz yoziladi, omborga ham, foydaga ham tushmaydi: passiv ortiqcha (−).
 * 3) Belgisiz to'lov xarajat bo'lmagan statyada («Кредит +%», «Покупка НМА»): pul kamayadi, qarshi tomoni yo'q (−).
 * Dividend ham 1-guruhda: «Вывод прибыли» taqsimlanmagan foydani kamaytiradi. Начисление sanasi boshqa bo'lgan to'lovga Adesk teskari
 * majburiyat yaratadi — balansni buzmaydi. 2026-12-26: shu qoida oktabr farqini 99,8 % tushuntirdi.
 * Tovar turidagi «xizmat» (Ustanovka …) ombor orqali o'tadi va balansni buzmaydi — shuning uchun tur Adesk tovaridan olinadi, nomdan emas.
 */
@Service
@RequiredArgsConstructor
public class AdeskBalanceService {

    private static final int SERVICE = 2;
    /** Foydaga xarajat bo'lib tushmaydigan statyalar (nom bo'yicha): qarz bilan qolishi to'g'ri. */
    private static final java.util.regex.Pattern NOT_EXPENSE =
            java.util.regex.Pattern.compile("закуп|за[йи]м|кредит|залог|zalog|возврат|перемещени|покупка нма|основн\\S* средств|hisob-kitob", java.util.regex.Pattern.CASE_INSENSITIVE | java.util.regex.Pattern.UNICODE_CASE);

    private final AdeskConfig cfg;
    private final AdeskClient ad;
    private final AdeskMsReader msr;
    private final AdeskLinkRepo repo;

    /** Bitta yozuv; tiyin — balansga ta'siri (aktiv − passiv). accrual — operatsiyada boshqa начисление sanasi bo'lsa. */
    public record Item(boolean payment, LocalDate date, Long contractorId, String contractor, String category, String text, long adeskId, long tiyin, LocalDate accrual) {}

    /** Oy bo'yicha: to'lovlar (+), xizmatlar (−), belgisiz kredit/aktiv to'lovlari (−). */
    public record Month(YearMonth month, long payments, long services, long other) {
        public Month(YearMonth month, long payments, long services) { this(month, payments, services, 0); }
        public long net() { return payments + services + other; }
    }

    /** purchases — shu kontragentga «Закупка» kabi xarajat bo'lmagan statyada to'langani (balansni buzmaydi). */
    public record Payee(Long id, String name, long payments, long services, long purchases, boolean goods) {
        public long net() { return payments + services; }
    }

    /**
     * forcedCats — Adesk'ning o'zida «kontragentsiz bo'lmaydi» deb belgilangan xarajat statyalari (belgini olib bo'lmasligi mumkin);
     * unknownFlag — Adesk javobida «в обязательствах» belgisi kelmagan to'lovlar (kontragenti borligi uchun sanalgan); unread — kontragenti topilmagan hujjatlar.
     */
    public record Result(List<Month> months, List<Payee> payees, List<Item> items, Set<String> expenseCats, Set<String> otherCats,
                         Set<String> forcedCats, int unknownFlag, int unread) {
        public long payments() { return months.stream().mapToLong(Month::payments).sum(); }
        public long services() { return months.stream().mapToLong(Month::services).sum(); }
        public long other() { return months.stream().mapToLong(Month::other).sum(); }
        /** Xizmat priyomkasi umuman yo'q oluvchilarga xarajat to'lovlari (dividend, ish haqi …). */
        public long paidWithoutService() { return payees.stream().filter(p -> p.services() == 0).mapToLong(Payee::payments).sum(); }
        /** Xizmat priyomkasi bor, lekin to'lovi «Закупка» statyasida — xarajat foydada umuman ko'rinmaydi. */
        public List<Payee> hiddenExpense() { return payees.stream().filter(p -> p.services() < 0 && p.purchases() > 0).toList(); }
        /** Xizmatsiz, tovar priyomkasi bor, to'lovi xarajat statyasida — sotilganda tannarx bilan ikki marta xarajat bo'lishi mumkin. */
        public List<Payee> maybeDouble() { return payees.stream().filter(p -> p.services() == 0 && p.payments() > 0 && p.goods()).toList(); }
        public List<Item> shiftedAccrual() { return items.stream().filter(i -> i.accrual() != null && !YearMonth.from(i.accrual()).equals(YearMonth.from(i.date()))).toList(); }
    }

    public Result compute() {
        LocalDate from = cfg.start(), to = cfg.effectiveEnd();
        Map<Long, long[]> sums = new HashMap<>();   // kontragent → {to'lov, xizmat, zakup, tovar priyomkasi bor}
        Map<Long, String> names = new HashMap<>();
        List<Item> items = new ArrayList<>();
        Set<String> expense = new TreeSet<>(), other = new TreeSet<>(), forced = new TreeSet<>();
        int unknown = 0;
        Map<YearMonth, Long> plain = new HashMap<>();   // belgisiz, xarajat ham bo'lmagan to'lovlar

        for (AdTx t : ad.transactions(from, to)) {
            if (t.income() || t.transfer() || t.planned()) continue;
            if (t.contractorId() == null || Boolean.FALSE.equals(t.commitment())) {
                if (t.categoryId() != null && !isExpense(t) && !isOwnTransfer(t)) {
                    plain.merge(YearMonth.from(t.date()), t.signedTiyin(), Long::sum);
                    items.add(new Item(true, t.date(), t.contractorId(), t.contractorName(), t.categoryName(), t.description(), t.id(), t.signedTiyin(), t.accrual()));
                }
                continue;
            }
            names.put(t.contractorId(), t.contractorName());
            long[] s = sums.computeIfAbsent(t.contractorId(), k -> new long[4]);
            if (!isExpense(t)) { s[2] += -t.signedTiyin(); other.add(t.categoryName()); continue; }
            expense.add(t.categoryName());
            if (cfg.needCtrCategories().contains(t.categoryId())) forced.add(t.categoryName());
            if (t.commitment() == null) unknown++;
            if (t.accrual() != null && !t.accrual().equals(t.date())) {   // qarz teskari majburiyat bilan yopilgan
                items.add(new Item(true, t.date(), t.contractorId(), t.contractorName(), t.categoryName(), t.description(), t.id(), 0, t.accrual()));
                continue;
            }
            s[0] += -t.signedTiyin();
            items.add(new Item(true, t.date(), t.contractorId(), t.contractorName(), t.categoryName(), t.description(), t.id(), -t.signedTiyin(), t.accrual()));
        }

        Map<Long, Integer> types = new HashMap<>();
        for (AdProduct p : ad.products()) types.put(p.id(), p.type());
        Map<String, Integer> byMs = new HashMap<>();
        for (AdeskLink l : repo.findByKind(PRODUCT)) if (AdeskSyncService.linked(l) && types.containsKey(l.getAdeskId())) byMs.put(l.getMsKey(), types.get(l.getAdeskId()));
        Map<String, AdeskLink> commits = new HashMap<>(), ctrs = new HashMap<>();
        for (AdeskLink l : repo.findByKind(COMMIT)) if (AdeskSyncService.linked(l)) commits.put(l.getMsKey(), l);
        for (String kind : List.of(CONTRACTOR, EMPLOYEE, ORGC))
            for (AdeskLink l : repo.findByKind(kind)) if (AdeskSyncService.linked(l)) ctrs.put(l.getMsKey(), l);

        Set<String> written = new HashSet<>();   // 🧰 xarajati allaqachon yozilgan priyomkalar — balansni buzmaydi
        for (AdeskLink l : repo.findByKind(SVCCOST)) if (AdeskSyncService.linked(l)) written.add(l.getMsKey());

        int unread = 0;
        for (String entity : List.of("supply", "purchasereturn"))
            for (MsGoodsDoc d : msr.goodsDocs(entity, from, to, null)) {
                AdeskLink cl = commits.get(d.id());
                if (!d.applicable() || cl == null) continue;   // Adesk'da yo'q hujjat balansga ta'sir qilmaydi
                AdeskLink c = ctrs.get(d.agentId());
                if (c == null) { unread++; continue; }
                long svc = serviceTiyin(d, byMs);
                long[] s = sums.computeIfAbsent(c.getAdeskId(), k -> new long[4]);
                names.putIfAbsent(c.getAdeskId(), c.getName());
                if (svc != d.sumTiyin() || written.contains(d.id())) s[3] = 1;   // xarajati alohida yoziladi — xarajat to'lovi ikkinchi marta bo'ladi
                if (svc == 0 || written.contains(d.id())) continue;
                long effect = "supply".equals(entity) ? -svc : svc;
                s[1] += effect;
                items.add(new Item(false, d.date(), c.getAdeskId(), c.getName(), "", AdeskSyncService.ruName(entity) + " №" + d.number()
                        + (d.description().isBlank() ? "" : " · " + d.description().replaceAll("\\s+", " ")), cl.getAdeskId(), effect, null));
            }

        TreeMap<YearMonth, long[]> m = new TreeMap<>();
        for (YearMonth ym = YearMonth.from(from); !ym.isAfter(YearMonth.from(to)); ym = ym.plusMonths(1)) m.put(ym, new long[2]);
        for (Item i : items) m.computeIfAbsent(YearMonth.from(i.date()), k -> new long[2])[i.payment() ? 0 : 1] += i.tiyin();
        plain.forEach((ym, v) -> m.get(ym)[0] -= v);   // yozuvlar ro'yxatida bor, lekin alohida ustunda
        List<Payee> payees = new ArrayList<>();
        sums.forEach((id, s) -> { if (s[0] != 0 || s[1] != 0) payees.add(new Payee(id, names.getOrDefault(id, ""), s[0], s[1], s[2], s[3] != 0)); });
        payees.sort(Comparator.comparingLong((Payee p) -> -Math.abs(p.net())).thenComparing(Payee::id));
        items.sort(Comparator.comparing(Item::date).thenComparing(Item::adeskId));
        return new Result(m.entrySet().stream().map(e -> new Month(e.getKey(), e.getValue()[0], e.getValue()[1], plain.getOrDefault(e.getKey(), 0L))).toList(), payees, items, expense, other, forced, unknown, unread);
    }

    private static boolean isOwnTransfer(AdTx t) { return t.categoryName() != null && t.categoryName().toLowerCase().contains("перемещени"); }

    static boolean isExpense(AdTx t) {
        if (t.categoryId() == null) return false;
        String n = t.categoryName() == null ? "" : t.categoryName();
        return n.toLowerCase().startsWith("процент") || !NOT_EXPENSE.matcher(n).find();
    }

    /** Hujjatdagi xizmat qatorlari summasi. Hammasi xizmat bo'lsa — hujjat summasi (narx yaxlitlashi farq bermasin). */
    private static long serviceTiyin(MsGoodsDoc d, Map<String, Integer> types) {
        double svc = 0;
        boolean all = !d.positions().isEmpty();
        for (MsPos p : d.positions()) {
            Integer t = types.get(p.assortmentId());
            if (t == null ? "service".equals(p.assortmentType()) : t == SERVICE) svc += p.quantity() * p.priceTiyin();
            else all = false;
        }
        return all ? d.sumTiyin() : Math.round(svc);
    }
}
