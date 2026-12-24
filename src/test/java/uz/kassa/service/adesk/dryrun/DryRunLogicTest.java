package uz.kassa.service.adesk.dryrun;

import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.YearMonth;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/** 🧪 DRY RUN mantig'i: ma'lumot — vazifadagi misollar (Пешку ХТБ, Set kabel ASTEL 5E, xodimga «Закупка товаров»). */
class DryRunLogicTest {

    static final Set<String> DEBT = Set.of("Закупка товаров", "Возврат", "Выдача / возврат займа", "Birja zalogi", "Перемещение", "Выручка");

    @Test
    void commitTypeFollowsMoySkladSign() {
        assertEquals("out", DryRunLogic.commitType(-5_183_800_000L));   // kontragent bizga qarz → Adesk «out»
        assertEquals("in", DryRunLogic.commitType(28_202_480_000L));    // Вилоят кадастр: biz qarzmiz → «in»
        assertNull(DryRunLogic.commitType(0));
    }

    @Test
    void peshkuAdjustmentsSumToTaskFigure() {
        long total = -5_183_800_000L - 30_400_000_000L + 2_670_880_000L;   // №00300, №00301, №00302
        assertEquals(-32_912_920_000L, total);                              // −329 129 200 so'm
        assertEquals("−329 129 200", DryRunLogic.som(total));
    }

    @Test
    void expenseWithCommitmentIsDouble() {
        assertEquals(DryRunLogic.TxKind.DOUBLE, DryRunLogic.classifyTx(true, true, true, "Зарплата", true, DEBT, "Закупка товаров"));
        assertEquals(DryRunLogic.TxKind.DOUBLE, DryRunLogic.classifyTx(true, true, true, "Дивиденды / вывод прибыли", false, DEBT, "Закупка товаров"));
        assertEquals(DryRunLogic.TxKind.DOUBLE, DryRunLogic.classifyTx(true, true, true, "  доставка ", false, DEBT, "Закупка товаров"));
    }

    @Test
    void debtCategoriesAndPodotchetAreNotDouble() {
        assertEquals(DryRunLogic.TxKind.NONE, DryRunLogic.classifyTx(true, true, true, "Закупка товаров", false, DEBT, "Закупка товаров"));
        assertEquals(DryRunLogic.TxKind.PODOTCHET, DryRunLogic.classifyTx(true, true, true, "Закупка товаров", true, DEBT, "Закупка товаров"));
        assertEquals(DryRunLogic.TxKind.NONE, DryRunLogic.classifyTx(false, true, true, "Зарплата", true, DEBT, "Закупка товаров"));   // kirim
        assertEquals(DryRunLogic.TxKind.NONE, DryRunLogic.classifyTx(true, false, true, "Зарплата", true, DEBT, "Закупка товаров"));   // qarzsiz
        assertEquals(DryRunLogic.TxKind.NONE, DryRunLogic.classifyTx(true, true, false, "Зарплата", false, DEBT, "Закупка товаров"));  // kontragentsiz
    }

    @Test
    void oversoldFindsFirstNegativeAndMaxDeficit() {
        LocalDate d1 = LocalDate.of(2026, 10, 1), d2 = LocalDate.of(2026, 10, 2), d3 = LocalDate.of(2026, 10, 3);
        List<DryRunLogic.Move> moves = List.of(
                new DryRunLogic.Move("kabel", d1, 1, -9968, "Отгрузка", "1"),
                new DryRunLogic.Move("kabel", d2, 0, 3000, "Приёмка", "2"),
                new DryRunLogic.Move("kabel", d3, 1, -500, "Отгрузка", "3"),
                new DryRunLogic.Move("ok", d1, 0, 10, "Приёмка", "4"),
                new DryRunLogic.Move("ok", d1, 1, -10, "Отгрузка", "5"));
        List<DryRunLogic.Oversold> r = DryRunLogic.oversold(Map.of("kabel", 1000.0), moves);
        assertEquals(1, r.size());
        DryRunLogic.Oversold o = r.get(0);
        assertEquals("kabel", o.productId());
        assertEquals(d1, o.firstDate());
        assertEquals("Отгрузка №1", o.firstDoc());
        assertEquals(8968.0, o.maxDeficit(), 1e-9);
        assertEquals(-6468.0, o.endQty(), 1e-9);
    }

    @Test
    void sameDayIncomeBeforeOutgoNotFlagged() {
        LocalDate d = LocalDate.of(2026, 11, 5);
        List<DryRunLogic.Move> moves = List.of(new DryRunLogic.Move("x", d, 1, -5, "Отгрузка", "1"), new DryRunLogic.Move("x", d, 0, 5, "Приёмка", "2"));
        assertTrue(DryRunLogic.oversold(Map.of(), moves).isEmpty());
    }

    @Test
    void supplyCheckListsServicesZeroRowsAndSumGap() {
        DryRunLogic.SupplyCheck s = DryRunLogic.supplyCheck(1_300_000L, List.of(
                new DryRunLogic.Pos("product", 2, 400_000L),
                new DryRunLogic.Pos("product", 5, 0L),
                new DryRunLogic.Pos("service", 1, 300_000L)));
        assertEquals(800_000L, s.goodsTiyin());
        assertEquals(300_000L, s.servicesTiyin());
        assertEquals(1, s.zeroRows());
        assertEquals(500_000L, s.gapTiyin());
        assertEquals(3, s.reasons().size());   // xizmat, 0 narx, summa farqi 2 000
        assertTrue(s.reasons().get(2).contains("2 000"));
    }

    @Test
    void cleanSupplyHasNoReasons() {
        DryRunLogic.SupplyCheck s = DryRunLogic.supplyCheck(800_000L, List.of(new DryRunLogic.Pos("product", 2, 400_000L)));
        assertTrue(s.reasons().isEmpty());
        assertEquals(0, s.gapTiyin());
        assertEquals(List.of("позициясиз ҳужжат"), DryRunLogic.supplyCheck(0, List.of()).reasons());
    }

    @Test
    void monthlyAndSomFormatting() {
        var m = DryRunLogic.monthly(List.of(LocalDate.of(2026, 10, 3), LocalDate.of(2026, 10, 30), LocalDate.of(2026, 11, 1)),
                List.of(new long[]{100, 40}, new long[]{50, 10}, new long[]{7, 7}));
        assertArrayEquals(new long[]{150, 50}, m.get(YearMonth.of(2026, 10)));
        assertArrayEquals(new long[]{7, 7}, m.get(YearMonth.of(2026, 11)));
        assertEquals("20 105 000,81", DryRunLogic.som(2_010_500_081L));
        assertEquals("0", DryRunLogic.som(0));
    }
}
