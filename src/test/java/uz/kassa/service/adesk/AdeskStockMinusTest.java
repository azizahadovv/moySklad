package uz.kassa.service.adesk;

import org.junit.jupiter.api.Test;
import uz.kassa.service.adesk.AdeskMsReader.*;

import java.time.LocalDate;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static uz.kassa.service.adesk.AdeskStockDocServiceTest.doc;
import static uz.kassa.service.adesk.AdeskStockDocServiceTest.pos;

/** 2026-12-26 «➖ Minuslar» hisobi: qaysi kirimning necha donasi MoySklad'dagi minusni yopgan. */
class AdeskStockMinusTest {

    static final LocalDate CHECK = LocalDate.of(2026, 12, 26);

    static LocalDate d(int m, int day) { return LocalDate.of(2026, m, day); }

    static AdeskStockMinus.Cover run(double opening, double actual, MsGoodsDoc... docs) {
        return AdeskStockMinus.compute(Map.of("a", opening), List.of(docs), CHECK, Map.of("a", actual), true);
    }

    /** Boshida 1 dona, 6 tasi chiqdi, keyin +5: Adesk 5 tasini yo'qotgan, kirim esa to'liq qolgan. */
    @Test
    void minusInsidePeriodIsCoveredByLaterEnter() {
        var c = run(1, 0, doc("loss", "L", d(9, 7), 6, pos("a", 6, 1)), doc("enter", "E", d(9, 9), 5, pos("a", 5, 1)));
        assertEquals(Map.of("E", Map.of("a", 5.0)), c.enter());
    }

    /** Boshida −1, bir kunda +5 va −4: faqat 1 dona minusni yopgan. */
    @Test
    void sameDayOutgoingDoesNotCountAsMinus() {
        var c = run(-1, 0, doc("loss", "L", d(9, 12), 4, pos("a", 4, 1)), doc("enter", "E", d(9, 12), 5, pos("a", 5, 1)));
        assertEquals(Map.of("E", Map.of("a", 1.0)), c.enter());
    }

    @Test
    void minusIsSpreadOverSeveralIncomings() {
        var c = run(-4, 1, doc("enter", "E", d(9, 12), 3, pos("a", 3, 1)), doc("supply", "S", d(10, 1), 2, pos("a", 2, 1)));
        assertEquals(Map.of("E", Map.of("a", 3.0)), c.enter());
        assertEquals(Map.of("S", Map.of("a", 1.0)), c.supply());
    }

    /** Qaytarilgan tovar Adesk omboriga tushmaydi — u yopgan minus uchun tuzatish kerak emas. */
    @Test
    void customerReturnClosesMinusFirst() {
        var c = run(-1, 2, doc("enter", "E", d(9, 12), 2, pos("a", 2, 1)), doc("salesreturn", "R", d(9, 12), 1, pos("a", 1, 1)));
        assertTrue(c.enter().isEmpty());
        assertTrue(c.skipped().isEmpty());
    }

    @Test
    void positiveStockAndDraftsAreIgnored() {
        assertTrue(run(3, 4, doc("enter", "E", d(9, 12), 1, pos("a", 1, 1))).enter().isEmpty());
        MsGoodsDoc draft = new MsGoodsDoc("L", "loss", "L", d(9, 2), 9, "o", "", "", "", false, List.of(pos("a", 9, 1)));
        assertTrue(run(3, 4, draft, doc("enter", "E", d(9, 12), 1, pos("a", 1, 1))).enter().isEmpty());
    }

    /** Xizmatda qoldiq yo'q: otgruzkadan keyin kelgan priyomkasi «minusni yopgan» hisoblanmaydi. */
    @Test
    void servicesAreIgnored() {
        MsPos s = new MsPos("a", "service", 3, 1);
        var c = run(0, 0, doc("demand", "D", d(9, 5), 3, s), doc("supply", "S", d(9, 9), 3, s));
        assertTrue(c.supply().isEmpty() && c.skipped().isEmpty());
    }

    static MsGoodsDoc sale(String id, LocalDate day, double q) { return doc("demand", id, day, 9, pos("a", q, 1)); }
    static MsGoodsDoc back(String id, LocalDate day, double q) { return doc("salesreturn", id, day, 9, pos("a", q, 1)); }

    /** Oy oxirigacha sotilmagani yoziladi; keyingi oydagi sotuv yopilgan oyni o'zgartirmaydi. */
    @Test
    void returnLeftAtMonthEndIsMissingInAdesk() {
        assertEquals(Map.of("R", Map.of("a", 2.0)), run(3, 2, sale("D", d(9, 5), 3), back("R", d(9, 20), 2)).returned());
        assertEquals(Map.of("R", Map.of("a", 2.0)), run(3, 0, sale("D", d(9, 5), 3), back("R", d(9, 20), 2), sale("D2", d(10, 3), 2)).returned());
    }

    /** Adesk'da qoldiq 0: shu oyda qayta sotilgani «ortiqcha» bo'lib o'zi yopiladi. */
    @Test
    void returnResoldInTheSameMonthNeedsNoRecord() {
        assertEquals(Map.of("R", Map.of("a", 1.0)), run(3, 1, sale("D", d(9, 5), 3), back("R", d(9, 20), 2), sale("D2", d(9, 25), 1)).returned());
        assertTrue(run(3, 0, sale("D", d(9, 5), 3), back("R", d(9, 20), 2), sale("D2", d(9, 25), 2)).returned().isEmpty());
    }

    /** Boshqa donalari bor tovar: sotuv Adesk qoldig'idan ketadi, qaytgani baribir yetishmaydi. */
    @Test
    void saleFromOrdinaryStockDoesNotCloseTheReturn() {
        assertEquals(Map.of("R", Map.of("a", 1.0)), run(10, 5, sale("D", d(9, 5), 3), back("R", d(9, 20), 1), sale("D2", d(9, 25), 3)).returned());
    }

    @Test
    void returnThatClosesMinusOrFailsTheCheckIsLeftOut() {
        assertTrue(run(-1, 0, back("R", d(9, 20), 1)).returned().isEmpty());
        var c = run(3, 7, sale("D", d(9, 5), 3), back("R", d(9, 20), 2));
        assertTrue(c.returned().isEmpty());
        assertEquals(Set.of("a"), c.skipped());
    }

    /** Hisob MoySklad qoldig'iga to'g'ri kelmasa (noma'lum hujjat turi) — tovarga tegilmaydi. Bugungi hujjat tekshiruvga kirmaydi. */
    @Test
    void productThatDoesNotReconcileIsSkipped() {
        var c = run(-1, 7, doc("enter", "E", d(9, 12), 1, pos("a", 1, 1)));
        assertTrue(c.enter().isEmpty());
        assertEquals(Set.of("a"), c.skipped());
        assertEquals(1, run(-1, -1, doc("enter", "E", CHECK, 1, pos("a", 1, 1))).enter().size());
    }

    @Test
    void splitKeepsDocumentTotal() {
        MsGoodsDoc e = doc("enter", "E", d(9, 12), 1001, pos("a", 0.3, 1000), pos("b", 7, 100));
        MsGoodsDoc left = AdeskStockMinus.without(e, Map.of("a", 0.1)), cut = AdeskStockMinus.only(e, Map.of("a", 0.1));
        assertEquals(e.sumTiyin(), left.sumTiyin() + cut.sumTiyin());
        assertEquals(0.2, left.positions().get(0).quantity());
        assertNull(AdeskStockMinus.without(doc("enter", "E", d(9, 12), 5, pos("a", 5, 1)), Map.of("a", 5.0)));
    }
}
