package uz.kassa.service.control;

import uz.kassa.domain.Shipment;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

/**
 * Q3 (docs/superpowers/specs/2026-12-12-qarz-hisobi-tuzatish-design.md §5): kontragent balansi bo'yicha chegara.
 * Bog'lanmagan bank to'lovlari tufayli balans otgruzkalar qoldig'idan kam qarz ko'rsatsa — qarz YANGI otgruzkalarda,
 * eskilari 0 gacha qisqaradi. Sof hisob: repo'ga tegmaydi, qatorlarni o'zgartirmaydi.
 */
public final class BalanceAllocator {

    private BalanceAllocator() {}

    /** cap — shipment id → balance_cap (≥ 0); leftover — taqsimlangandan keyin balansda qolgan qo'shimcha qarz. */
    public record Result(Map<Long, Long> cap, long leftover) {}

    /** Barqaror taqsimot: cap va leftover — yakuniy; reopen — qayta ochiladigan yopiq qatorlar id'lari (cap > 0). */
    public record Stable(Map<Long, Long> cap, long leftover, Set<Long> reopen) {}

    /** moment bo'yicha yangisidan eskisiga, moment yo'q — eng oxirida; teng bo'lsa katta id birinchi. */
    static final Comparator<Shipment> NEWEST_FIRST = Comparator
            .comparing(Shipment::getMoment, Comparator.nullsLast(Comparator.<LocalDateTime>reverseOrder()))
            .thenComparing(Shipment::getId, Comparator.nullsLast(Comparator.<Long>reverseOrder()));

    /**
     * rows — klientning {@code KUTILMOQDA}/{@code QARZ} qatorlari va (chaqiruvchi filtrlagan) {@code close_kind = BALANS},
     * {@code cap_at} to'ldirilgan yopiq qatorlari, har qanday tartibda. Avval ochiq qatorlar, keyin yopiqlar —
     * har guruh ichida yangisidan: {@code cap = min(remainDoc, left)}, {@code left −= cap}. balanceSom ≥ 0 → hammasi 0.
     */
    public static Result allocate(List<Shipment> rows, long balanceSom) {
        return allocate(rows, balanceSom, BalanceAllocator::isOpen);
    }

    /**
     * Qo'zg'almas nuqta: {@link #allocate} natijasida cap > 0 olgan yopiq qator keyingi o'tishda OCHIQ deb olinadi
     * (yangi bo'lsa eski ochiq qatordan oldin turadi); o'tish hech kimni qayta ochmaguncha takrorlanadi (ochiqlar
     * to'plami faqat o'sadi — ko'pi bilan rows.size() o'tish). Natija qayta qo'llansa o'zgarmaydi.
     */
    public static Stable allocateStable(List<Shipment> rows, long balanceSom) {
        Set<Long> promoted = new HashSet<>();
        while (true) {
            Result r = allocate(rows, balanceSom, s -> isOpen(s) || promoted.contains(s.getId()));
            boolean grew = false;
            for (Shipment s : rows)
                if (!isOpen(s) && !promoted.contains(s.getId()) && r.cap().getOrDefault(s.getId(), 0L) > 0) {
                    promoted.add(s.getId());
                    grew = true;
                }
            if (!grew) {
                Set<Long> reopen = new LinkedHashSet<>();
                for (Shipment s : rows)   // ko'tarilgan, lekin yakunda 0 olgan qator yopiq qoladi
                    if (promoted.contains(s.getId()) && r.cap().getOrDefault(s.getId(), 0L) > 0) reopen.add(s.getId());
                return new Stable(r.cap(), r.leftover(), Collections.unmodifiableSet(reopen));
            }
        }
    }

    static boolean isOpen(Shipment s) {
        return s.getControlStatus() == Shipment.Status.KUTILMOQDA || s.getControlStatus() == Shipment.Status.QARZ;
    }

    private static Result allocate(List<Shipment> rows, long balanceSom, Predicate<Shipment> isOpen) {
        long left = Math.max(0, -balanceSom);
        List<Shipment> open = new ArrayList<>(), closed = new ArrayList<>();
        for (Shipment s : rows) (isOpen.test(s) ? open : closed).add(s);
        open.sort(NEWEST_FIRST);
        closed.sort(NEWEST_FIRST);
        Map<Long, Long> cap = new LinkedHashMap<>();
        for (List<Shipment> group : List.of(open, closed)) {
            for (Shipment s : group) {
                long c = Math.min(s.remainDoc(), left);
                cap.put(s.getId(), c);
                left -= c;
            }
        }
        return new Result(Collections.unmodifiableMap(cap), left);
    }
}
