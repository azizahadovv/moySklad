package uz.kassa.service.adesk.dryrun;

import java.time.LocalDate;
import java.time.YearMonth;
import java.util.*;

/**
 * 🧪 DRY RUN (2026-12-24, user vazifasi «МойСклад → Adesk синхронини тузат»): hisob-kitob mantig'i — tashqi kutubxonasiz,
 * Spring/Jackson/HTTP'siz. Hech narsa yozmaydi va hech qayerga ulanmaydi: faqat berilgan ma'lumotdan «nima yaratiladi / o'zgaradi /
 * o'chiriladi» qatorlarini va oylik jamlarni hisoblaydi. {@link AdeskDryRunService} ma'lumotni o'qib shu yerga beradi.
 *
 * Ishora qoidasi (MoySklad «Взаиморасчеты», {@code MoySkladClient.fetchAgentBalanceSom}): manfiy — kontragent bizga qarzdor,
 * musbat — biz qarzdormiz. Adesk majburiyatida: «out» (biz berdik) — kontragent qarzdor, «in» (biz oldik) — biz qarzdormiz.
 * Bu moslik DRY RUN'da faqat taklif: 3 ta kontragentda sinovdan keyin tasdiqlanadi.
 */
public final class DryRunLogic {

    private DryRunLogic() { }

    /** Amal — Excel'dagi «Амал» ustuni. */
    public enum Action {
        CREATE("яратилади"), UPDATE("ўзгаради"), DELETE("ўчирилади"), FIND_CAUSE("сабаби топилсин"),
        CHECK("текширилсин"), CONFIRM("тасдиқлансин"), KEEP("ўзгармайди");
        public final String uz;
        Action(String uz) { this.uz = uz; }
    }

    /**
     * Bitta qator. err — vazifadagi xato raqami (1–7; 0 — umumiy, 8 — eski «Корректировка остатков»).
     * sumTiyin — ishorasi bilan (manfiy — chiqim yoki «kontragent qarzdor»), Excel'ga so'mda chiqadi.
     */
    public record Row(int err, Action action, String docType, String number, LocalDate date, String org, String counterparty,
                      long sumTiyin, String reason, String msId, String adeskId) {}

    /* ==================== 1, 2: majburiyat turi ==================== */

    /** MoySklad balansi (yoki korrektirovka summasi, ishorasi bilan) → Adesk majburiyat turi; 0 — null. */
    public static String commitType(long signedTiyin) {
        return signedTiyin < 0 ? "out" : signedTiyin > 0 ? "in" : null;
    }

    /* ==================== 5: qarz ikki marta ==================== */

    public enum TxKind { NONE, DOUBLE, PODOTCHET }

    /**
     * Adesk operatsiyasi qarzni ikki marta yozadimi. Faqat chiqim, «Учитывать в обязательствах» va kontragentli operatsiya.
     * debtCats — qarz hosil qiladigan (to'g'ri) moddalar: yetkazuvchiga to'lov, qaytarish, qarz berish va h.k. Ulardan tashqaridagi
     * har qanday modda (Зарплата, Дивиденды, Доставка …) — xarajat yoki dividend, qarz emas → DOUBLE.
     * Xodimga «Закупка товаров» — podotchet: o'zgarmaydi, alohida ro'yxat.
     */
    public static TxKind classifyTx(boolean outcome, boolean isCommitment, boolean hasContractor, String category,
                                    boolean employee, Set<String> debtCats, String podotchetCat) {
        if (!outcome || !isCommitment || !hasContractor) return TxKind.NONE;
        String c = norm(category);
        if (employee && c.equals(norm(podotchetCat))) return TxKind.PODOTCHET;
        for (String d : debtCats) if (c.equals(norm(d))) return TxKind.NONE;
        return TxKind.DOUBLE;
    }

    static String norm(String s) {
        return s == null ? "" : s.trim().toLowerCase(Locale.ROOT).replace('ё', 'е').replaceAll("\\s+", " ");
    }

    /* ==================== 6: qoldiqdan ko'p jo'natish ==================== */

    /** Tovar harakati: signedQty — kirim musbat, chiqim manfiy; seq — bir kundagi tartib. */
    public record Move(String productId, LocalDate date, long seq, double signedQty, String docType, String number) {}

    /** firstDate — qoldiq birinchi marta manfiy bo'lgan kun; maxDeficit — eng katta yetishmovchilik (musbat son). */
    public record Oversold(String productId, LocalDate firstDate, String firstDoc, double maxDeficit, double endQty) {}

    /**
     * Davr boshidagi qoldiq (opening, faqat musbatlari — Adesk'ka shular boshlang'ich partiya bo'lib o'tgan) + harakatlar sana
     * tartibida. Qoldiq biror payt manfiy bo'lgan har tovar — Adesk bu ortiqcha qismning tannarxini 0 yoki chala oladi.
     */
    public static List<Oversold> oversold(Map<String, Double> opening, List<Move> moves) {
        List<Move> sorted = new ArrayList<>(moves);
        sorted.sort(Comparator.comparing(Move::date).thenComparingLong(Move::seq));
        Map<String, Double> bal = new HashMap<>();
        Map<String, Oversold> out = new LinkedHashMap<>();
        for (Move m : sorted) {
            double b = bal.computeIfAbsent(m.productId(), k -> opening.getOrDefault(k, 0.0)) + m.signedQty();
            bal.put(m.productId(), b);
            if (b < -1e-9) {
                Oversold o = out.get(m.productId());
                if (o == null) out.put(m.productId(), new Oversold(m.productId(), m.date(), m.docType() + " №" + m.number(), -b, b));
                else out.put(m.productId(), new Oversold(o.productId(), o.firstDate(), o.firstDoc(), Math.max(o.maxDeficit(), -b), b));
            }
        }
        List<Oversold> res = new ArrayList<>();
        for (Oversold o : out.values()) res.add(new Oversold(o.productId(), o.firstDate(), o.firstDoc(), o.maxDeficit(), bal.get(o.productId())));
        return res;
    }

    /* ==================== 7: yetkazuvchi qarzi > omborga kirgan tovar ==================== */

    /** Pozitsiya: type — product / service / variant / bundle; priceTiyin — bir birlik, chegirmadan keyin. */
    public record Pos(String type, double qty, long priceTiyin) {}

    /** Priyomka tahlili: goods — tovar qatorlari jami, services — xizmat qatorlari, zeroRows — 0 narxli tovar qatorlari. */
    public record SupplyCheck(long docTiyin, long goodsTiyin, long servicesTiyin, long otherTiyin, int rows, int zeroRows,
                              List<String> reasons) {
        /** Adesk majburiyati (hujjat summasi) − omborga kirgan tovar. */
        public long gapTiyin() { return docTiyin - goodsTiyin; }
    }

    /**
     * Bot priyomkani Adesk'ka «amount = hujjat summasi» va tovar qatorlari bilan yuboradi (AdeskSyncService.commitParams). Qarz
     * hujjat summasidan, ombor qiymati tovar qatorlaridan. Farqni beradigan holatlar ro'yxat qilinadi — sabab sifatida faqat
     * ma'lumotda ko'rinadigani yoziladi (taxmin emas).
     */
    public static SupplyCheck supplyCheck(long docTiyin, List<Pos> positions) {
        long goods = 0, services = 0, other = 0;
        int zero = 0;
        for (Pos p : positions) {
            long v = Math.round(p.qty() * p.priceTiyin());
            switch (p.type() == null ? "" : p.type()) {
                case "product", "variant" -> { goods += v; if (p.priceTiyin() == 0) zero++; }
                case "service" -> services += v;
                default -> other += v;
            }
        }
        List<String> reasons = new ArrayList<>();
        if (positions.isEmpty()) reasons.add("позициясиз ҳужжат");
        if (services != 0) reasons.add("хизмат қаторлари " + som(services));
        if (other != 0) reasons.add("бошқа турдаги қаторлар (комплект ва ҳ.к.) " + som(other));
        if (zero > 0) reasons.add(zero + " та 0 нархли товар қатори");
        long rest = docTiyin - goods - services - other;
        if (Math.abs(rest) >= 100) reasons.add("ҳужжат суммаси қаторлар жамидан " + som(rest) + " га фарқ қилади");
        return new SupplyCheck(docTiyin, goods, services, other, positions.size(), zero, reasons);
    }

    /** Oylik jam: ключ — oy, qiymat — {qarz, ombor} tiyinda. */
    public static Map<YearMonth, long[]> monthly(List<LocalDate> dates, List<long[]> pairs) {
        Map<YearMonth, long[]> out = new TreeMap<>();
        for (int i = 0; i < dates.size(); i++) {
            long[] a = out.computeIfAbsent(YearMonth.from(dates.get(i)), k -> new long[2]);
            a[0] += pairs.get(i)[0];
            a[1] += pairs.get(i)[1];
        }
        return out;
    }

    /* ==================== yordamchilar ==================== */

    /** Tiyin → «1 234 567,89» (so'm). */
    public static String som(long tiyin) {
        boolean neg = tiyin < 0;
        long a = Math.abs(tiyin);
        String whole = String.format(Locale.ROOT, "%,d", a / 100).replace(',', ' ');
        long frac = a % 100;
        return (neg ? "−" : "") + whole + (frac == 0 ? "" : String.format(Locale.ROOT, ",%02d", frac));
    }
}
