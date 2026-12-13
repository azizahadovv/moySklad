package uz.kassa.service.control;

import org.junit.jupiter.api.Test;
import uz.kassa.domain.Shipment;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Q3: balans chegarasi — qarz yangi otgruzkalarda, eskilari balans bo'yicha yopiladi. */
class BalanceAllocatorTest {

    private static long seq = 0;

    private static Shipment row(String no, long remainDoc, LocalDate day, Shipment.Status st) {
        return Shipment.builder().id(++seq).msId(no).docNo(no).sum(remainDoc).payedSum(0)
                .moment(day == null ? null : day.atStartOfDay()).controlStatus(st).build();
    }

    private static Shipment qarz(String no, long remainDoc, LocalDate day) { return row(no, remainDoc, day, Shipment.Status.QARZ); }

    private static Shipment balansClosed(String no, long remainDoc, LocalDate day) {
        Shipment s = row(no, remainDoc, day, Shipment.Status.YOPILDI);
        s.setCloseKind(Shipment.CloseKind.BALANS);
        s.setCapAt(java.time.Instant.now());
        return s;
    }

    /** Шофиркон КХМ (spec §2.1): 7 qator 124,2 mln, balans −12,29 mln — qarz yangi 5 tasida. */
    @Test void shofirkonNewestFirst() {
        Shipment r18583 = qarz("18583", 2_130_000, LocalDate.of(2026, 12, 4));
        Shipment r01430 = qarz("01430", 6_900_000, LocalDate.of(2026, 1, 27));
        Shipment r17763 = qarz("17763", 2_240_000, LocalDate.of(2025, 12, 5));
        Shipment r17267 = qarz("17267", 200_000, LocalDate.of(2025, 11, 25));
        Shipment r07295 = qarz("07295", 111_764_000, LocalDate.of(2025, 6, 3));
        Shipment r04799 = qarz("04799", 123_000, LocalDate.of(2025, 4, 8));
        Shipment r05573 = qarz("05573", 834_000, LocalDate.of(2025, 3, 29));
        // tartib ataylab aralash — allocate o'zi saralaydi
        List<Shipment> rows = List.of(r07295, r05573, r18583, r17267, r04799, r01430, r17763);

        BalanceAllocator.Result r = BalanceAllocator.allocate(rows, -12_291_000);

        assertEquals(2_130_000, r.cap().get(r18583.getId()));
        assertEquals(6_900_000, r.cap().get(r01430.getId()));
        assertEquals(2_240_000, r.cap().get(r17763.getId()));
        assertEquals(200_000, r.cap().get(r17267.getId()));
        assertEquals(821_000, r.cap().get(r07295.getId()));
        assertEquals(0, r.cap().get(r04799.getId()));
        assertEquals(0, r.cap().get(r05573.getId()));
        assertEquals(0, r.leftover());
    }

    @Test void nonNegativeBalanceCapsEverythingToZero() {
        Shipment a = qarz("a", 1_000_000, LocalDate.of(2026, 1, 1));
        Shipment b = row("b", 500_000, LocalDate.of(2026, 2, 1), Shipment.Status.KUTILMOQDA);
        for (long bal : new long[]{0, 250_000}) {
            BalanceAllocator.Result r = BalanceAllocator.allocate(List.of(a, b), bal);
            assertEquals(0, r.cap().get(a.getId()));
            assertEquals(0, r.cap().get(b.getId()));
            assertEquals(0, r.leftover());
        }
    }

    @Test void leftoverWhenBalanceExceedsRows() {
        Shipment a = qarz("a", 1_000_000, LocalDate.of(2026, 1, 1));
        BalanceAllocator.Result r = BalanceAllocator.allocate(List.of(a), -3_000_000);
        assertEquals(1_000_000, r.cap().get(a.getId()));
        assertEquals(2_000_000, r.leftover());
    }

    /** Ochiq qatorlar birinchi; keyin faqat cap_at bor BALANS-yopiqlar (cap_at yo'qini chaqiruvchi filtrlaydi). */
    @Test void reopenOnlyCapClosedNewestFirst() {
        Shipment open = qarz("open", 100_000, LocalDate.of(2024, 12, 1));          // eski bo'lsa ham — ochiq birinchi
        Shipment capped = balansClosed("capped", 500_000, LocalDate.of(2025, 1, 10));
        // cap_at yo'q (V49 back-fill) 2025-06 700 000 — applyBalance ro'yxatga kiritmaydi, shuning uchun bu yerda yo'q
        BalanceAllocator.Result r = BalanceAllocator.allocate(List.of(capped, open), -400_000);
        assertEquals(100_000, r.cap().get(open.getId()));
        assertEquals(300_000, r.cap().get(capped.getId()));
        assertEquals(2, r.cap().size());
        assertEquals(0, r.leftover());
    }

    @Test void closedRowsNewestFirst() {
        Shipment older = balansClosed("older", 500_000, LocalDate.of(2025, 1, 10));
        Shipment newer = balansClosed("newer", 500_000, LocalDate.of(2025, 3, 10));
        BalanceAllocator.Result r = BalanceAllocator.allocate(List.of(older, newer), -600_000);
        assertEquals(500_000, r.cap().get(newer.getId()));
        assertEquals(100_000, r.cap().get(older.getId()));
        assertEquals(0, r.leftover());
    }

    /** moment null — eng oxirida; teng moment — katta id birinchi. */
    @Test void nullMomentLastAndTieByIdDesc() {
        LocalDate day = LocalDate.of(2026, 5, 5);
        Shipment noMoment = qarz("n", 400_000, null);
        Shipment first = qarz("f", 300_000, day);
        Shipment second = qarz("s", 300_000, day);   // id kattaroq
        BalanceAllocator.Result r = BalanceAllocator.allocate(List.of(noMoment, first, second), -500_000);
        assertEquals(300_000, r.cap().get(second.getId()));
        assertEquals(200_000, r.cap().get(first.getId()));
        assertEquals(0, r.cap().get(noMoment.getId()));
    }

    /** Review: A ochiq 2025-01 1 000 000, B BALANS-yopiq 2025-06 5 000 000, balans −1 500 000 — bitta chaqiruvda yakun. */
    @Test void allocateStableReachesFixedPointInOneCall() {
        Shipment a = qarz("A", 1_000_000, LocalDate.of(2025, 1, 10));
        Shipment b = balansClosed("B", 5_000_000, LocalDate.of(2025, 6, 10));
        BalanceAllocator.Stable r = BalanceAllocator.allocateStable(List.of(a, b), -1_500_000);
        assertEquals(1_500_000, r.cap().get(b.getId()));
        assertEquals(0, r.cap().get(a.getId()));
        assertEquals(java.util.Set.of(b.getId()), r.reopen());
        assertEquals(0, r.leftover());

        // yakuniy holat qayta taqsimlansa — o'zgarmaydi
        a.setControlStatus(Shipment.Status.YOPILDI); a.setCloseKind(Shipment.CloseKind.BALANS); a.setCapAt(java.time.Instant.now());
        b.setControlStatus(Shipment.Status.QARZ); b.setCloseKind(null);
        BalanceAllocator.Stable again = BalanceAllocator.allocateStable(List.of(a, b), -1_500_000);
        assertEquals(r.cap(), again.cap());
        assertEquals(java.util.Set.of(), again.reopen());
    }

    /** Qisman ko'tarilgan yangi yopiq qator eski ochiq qatordan oldin turadi; eski yopiq qator ochilmaydi. */
    @Test void allocateStablePartialPromotion() {
        Shipment a = qarz("A", 100, LocalDate.of(2024, 1, 1));
        Shipment b = balansClosed("B", 50, LocalDate.of(2025, 1, 1));
        Shipment d = balansClosed("D", 1_000, LocalDate.of(2025, 6, 1));
        BalanceAllocator.Stable r = BalanceAllocator.allocateStable(List.of(a, b, d), -120);
        assertEquals(120, r.cap().get(d.getId()));
        assertEquals(0, r.cap().get(a.getId()));
        assertEquals(0, r.cap().get(b.getId()));
        assertEquals(java.util.Set.of(d.getId()), r.reopen());
    }

    /** Hech kim qayta ochilmasa — allocate bilan bir xil. */
    @Test void allocateStableEqualsAllocateWithoutReopen() {
        Shipment x = qarz("x", 2_000_000, LocalDate.of(2026, 3, 1));
        Shipment y = qarz("y", 1_000_000, LocalDate.of(2026, 1, 1));
        Shipment c = balansClosed("c", 700_000, LocalDate.of(2025, 1, 1));
        List<Shipment> rows = List.of(x, y, c);
        BalanceAllocator.Stable st = BalanceAllocator.allocateStable(rows, -2_500_000);
        BalanceAllocator.Result plain = BalanceAllocator.allocate(rows, -2_500_000);
        assertEquals(plain.cap(), st.cap());
        assertEquals(plain.leftover(), st.leftover());
        assertEquals(java.util.Set.of(), st.reopen());
    }

    /** Qaytarish va to'lov remainDoc dan ayriladi — cap hech qachon remainDoc dan oshmaydi va manfiy emas. */
    @Test void capUsesRemainDoc() {
        Shipment a = Shipment.builder().id(++seq).msId("r").sum(3_000_000).payedSum(1_000_000).returnSum(500_000)
                .moment(LocalDateTime.of(2026, 3, 1, 10, 0)).controlStatus(Shipment.Status.QARZ).build();
        Shipment over = Shipment.builder().id(++seq).msId("o").sum(1_000_000).payedSum(1_200_000)
                .moment(LocalDateTime.of(2026, 4, 1, 10, 0)).controlStatus(Shipment.Status.QARZ).build();
        BalanceAllocator.Result r = BalanceAllocator.allocate(List.of(a, over), -5_000_000);
        assertEquals(1_500_000, r.cap().get(a.getId()));
        assertEquals(0, r.cap().get(over.getId()));
        assertEquals(3_500_000, r.leftover());
    }
}
