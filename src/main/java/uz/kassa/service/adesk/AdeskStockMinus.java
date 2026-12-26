package uz.kassa.service.adesk;

import uz.kassa.service.adesk.AdeskMsReader.MsGoodsDoc;
import uz.kassa.service.adesk.AdeskMsReader.MsPos;

import java.time.LocalDate;
import java.util.*;

/**
 * 2026-12-26 «➖ Minuslar»: MoySklad'da qoldiq minusga tushsa, keyingi kirim avval o'sha minusni yopadi. Adesk'da minus yo'q: ortiqcha sotilgani
 * (yoki 01.09 dagi manfiy qoldiq) yo'qoladi, keyingi sanadagi kirim esa to'liq qo'shiladi — omborda ortiqcha tovar paydo bo'ladi.
 * Bu yerda qaysi kirimning necha donasi minusni yopgani hisoblanadi (faqat hisob, hech narsa o'qimaydi va yozmaydi).
 */
final class AdeskStockMinus {

    private static final double EPS = 1e-6;

    private AdeskStockMinus() {}

    /** enter / supply: hujjat id → (tovar → minusni yopgan soni). skipped — hisobi MoySklad qoldig'iga to'g'ri kelmagan, tegilmaydigan tovarlar. */
    record Cover(Map<String, Map<String, Double>> enter, Map<String, Map<String, Double>> supply, Set<String> skipped) {}

    /**
     * opening — davr boshidagi qoldiq (manfiylari bilan); actual — check kuni boshidagi MoySklad qoldig'i (hisobni tekshirish uchun).
     * Kun ichidagi tartib: avval kirim, keyin chiqim (Adesk ham faqat sanani biladi).
     */
    static Cover compute(Map<String, Double> opening, List<MsGoodsDoc> docs, LocalDate check, Map<String, Double> actual) {
        SortedMap<LocalDate, List<MsGoodsDoc>> days = new TreeMap<>();
        for (MsGoodsDoc d : docs) if (d.applicable()) days.computeIfAbsent(d.date(), k -> new ArrayList<>()).add(d);
        Map<String, Double> bal = new HashMap<>(opening), atCheck = null;
        Map<String, Map<String, Double>> enter = new LinkedHashMap<>(), supply = new LinkedHashMap<>();
        for (var day : days.entrySet()) {
            if (atCheck == null && !day.getKey().isBefore(check)) atCheck = new HashMap<>(bal);
            List<MsGoodsDoc> in = day.getValue().stream().filter(d -> !out(d)).sorted(Comparator.comparingInt(AdeskStockMinus::rank).thenComparing(MsGoodsDoc::id)).toList();
            Map<String, Double> need = new HashMap<>();
            bal.forEach((p, q) -> { if (q < -EPS) need.put(p, -q); });
            for (MsGoodsDoc d : in) for (MsPos p : d.positions()) {
                double take = Math.min(need.getOrDefault(p.assortmentId(), 0.0), p.quantity());
                if (take <= EPS) continue;
                need.merge(p.assortmentId(), -take, Double::sum);
                Map<String, Map<String, Double>> to = rank(d) == 1 ? enter : rank(d) == 2 ? supply : null;
                if (to != null) to.computeIfAbsent(d.id(), k -> new LinkedHashMap<>()).merge(p.assortmentId(), take, Double::sum);
            }
            for (MsGoodsDoc d : day.getValue()) for (MsPos p : d.positions()) bal.merge(p.assortmentId(), out(d) ? -p.quantity() : p.quantity(), Double::sum);
        }
        Map<String, Double> calc = atCheck == null ? bal : atCheck;
        Set<String> skipped = new TreeSet<>();
        for (var m : List.of(enter, supply)) {
            for (Map<String, Double> c : m.values())
                c.keySet().removeIf(p -> Math.abs(calc.getOrDefault(p, 0.0) - actual.getOrDefault(p, 0.0)) > 0.001 && (skipped.add(p) || true));
            m.values().removeIf(Map::isEmpty);
        }
        return new Cover(enter, supply, skipped);
    }

    private static boolean out(MsGoodsDoc d) { return "loss".equals(d.entity()) || "out".equals(AdeskMsReader.ALL_GOODS.get(d.entity())); }

    /** 0 — Adesk omboriga tushmagan kirim (qaytarish, summasiz hujjat): minusni birinchi yopadi, tuzatish kerak emas; 1 — оприходование; 2 — приёмка. */
    private static int rank(MsGoodsDoc d) {
        if (d.sumTiyin() <= 0) return 0;
        return "enter".equals(d.entity()) ? 1 : "supply".equals(d.entity()) ? 2 : 0;
    }

    /** Hujjatning shu tovarlardan cut sonlari olib tashlangan nusxasi; hech narsa qolmasa null. */
    static MsGoodsDoc without(MsGoodsDoc d, Map<String, Double> cut) { return split(d, cut, false); }

    /** Hujjatning faqat minusni yopgan qismi. */
    static MsGoodsDoc only(MsGoodsDoc d, Map<String, Double> cut) { return split(d, cut, true); }

    private static MsGoodsDoc split(MsGoodsDoc d, Map<String, Double> cut, boolean taken) {
        Map<String, Double> left = new HashMap<>(cut);
        List<MsPos> ps = new ArrayList<>();
        double removed = 0, sum = 0;
        for (MsPos p : d.positions()) {
            double t = Math.min(left.getOrDefault(p.assortmentId(), 0.0), p.quantity());
            if (t > EPS) left.merge(p.assortmentId(), -t, Double::sum); else t = 0;
            removed += t * p.priceTiyin();
            double q = Math.round((taken ? t : p.quantity() - t) * 1e6) / 1e6;   // 0.30000000000000004 bo'lib ketmasin
            if (q <= EPS) continue;
            ps.add(new MsPos(p.assortmentId(), p.assortmentType(), q, p.priceTiyin()));
            sum += q * p.priceTiyin();
        }
        if (ps.isEmpty()) return null;
        // qoldirilgan qismda hujjat summasidan ayiriladi: tiyin yaxlitlashi hujjatdagidek qoladi
        long total = Math.round(taken ? sum : d.sumTiyin() - removed);
        if (total <= 0 && !taken) return null;
        return new MsGoodsDoc(d.id(), d.entity(), d.number(), d.date(), total, d.orgId(), d.agentId(), d.agentType(), d.description(),
                d.applicable(), ps, d.state(), d.currencyIso(), d.rate(), total, d.updated());
    }
}
