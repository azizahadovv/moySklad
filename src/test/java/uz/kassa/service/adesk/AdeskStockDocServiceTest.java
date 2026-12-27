package uz.kassa.service.adesk;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import uz.kassa.domain.AdeskLink;
import uz.kassa.repo.AdeskLinkRepo;
import uz.kassa.service.adesk.AdeskHttp.AdeskException;
import uz.kassa.service.adesk.AdeskMsReader.*;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** 2026-12-26 «📦 Ombor hujjatlari»: списание xarajatga, оприходование qarzsiz omborga; takrorlanmaydi va ortga qaytadi. */
class AdeskStockDocServiceTest {

    static final long SUM = 1_000_000_00L;
    AdeskConfig cfg = mock(AdeskConfig.class);
    AdeskClient ad = mock(AdeskClient.class);
    AdeskMsReader msr = mock(AdeskMsReader.class);
    AdeskLinkRepo repo = mock(AdeskLinkRepo.class);
    AdeskSyncService sync = mock(AdeskSyncService.class);
    AdeskStockDocService svc = new AdeskStockDocService(cfg, ad, msr, repo, sync);
    Map<String, AdeskLink> links = new LinkedHashMap<>();
    List<MsGoodsDoc> loss = new ArrayList<>(), enter = new ArrayList<>();
    List<Map<String, String>> commits = new ArrayList<>(), expenses = new ArrayList<>();
    long next = 500;

    @BeforeEach
    void setUp() {
        when(cfg.start()).thenReturn(LocalDate.of(2026, 9, 1));
        when(cfg.effectiveEnd()).thenReturn(LocalDate.of(2026, 12, 26));
        when(cfg.today()).thenReturn(LocalDate.of(2026, 12, 26));
        when(cfg.currency()).thenReturn("UZS");
        when(cfg.stockDocs()).thenReturn(true);
        when(msr.goodsDocs(eq("loss"), any(), any(), any())).thenReturn(loss);
        when(msr.goodsDocs(eq("enter"), any(), any(), any())).thenReturn(enter);
        when(repo.save(any())).thenAnswer(i -> i.getArgument(0));
        when(repo.findByKind(AdeskLink.STOCK)).thenAnswer(i -> new ArrayList<>(links.values()));
        when(sync.links(any(), eq(AdeskLink.STOCK))).thenReturn(links);
        when(sync.links(any(), eq(AdeskLink.ORG))).thenReturn(new HashMap<>(Map.of("o", AdeskLink.builder().msKey("o").adeskId(5L).status(AdeskLink.OK).build())));
        when(sync.resolveProject(any())).thenReturn(77L);
        when(sync.contractorFor(any(), eq("organization"), eq("o"), eq("o"), eq(true))).thenReturn(31L);
        when(sync.productId(any(), any(), any())).thenAnswer(i -> "a".equals(i.getArgument(2)) ? 50L : 51L);
        when(ad.createCommitment(any())).thenAnswer(i -> { commits.add(i.getArgument(0)); return next++; });
        when(ad.createExpense(any())).thenAnswer(i -> { expenses.add(i.getArgument(0)); return next++; });
    }

    static AdeskRun run() {
        AdeskRun r = new AdeskRun(true, LocalDateTime.now(), new AtomicBoolean());
        r.orgLe.put("o", 5L);
        return r;
    }

    static MsGoodsDoc doc(String entity, String id, LocalDate date, long sum, MsPos... pos) {
        return new MsGoodsDoc(id, entity, id, date, sum, "o", "", "", "", true, List.of(pos), "", "", 1, sum);
    }

    static MsPos pos(String id, double q, long price) { return new MsPos(id, "product", q, price); }

    @Test
    void lossGoesToCostAndEnterAddsStockWithoutDebt() {
        loss.add(doc("loss", "L1", LocalDate.of(2026, 10, 5), 4 * SUM, pos("a", 1, 2 * SUM), pos("a", 1, SUM), pos("b", 1, SUM)));
        enter.add(doc("enter", "E1", LocalDate.of(2026, 10, 7), 2 * SUM, pos("a", 2, SUM)));
        assertEquals(new AdeskStockDocService.Outcome(3, 0, 0, 0, 0), svc.apply(run()));
        assertEquals(Map.of("date", "2026-10-05", "legal_entity", "5", "project", "77", "products",
                "[{\"product_id\":50,\"price\":\"0\",\"quantity\":\"2\"},{\"product_id\":51,\"price\":\"0\",\"quantity\":\"1\"}]"), expenses.get(0), "narx yuborilsa Adesk uni Выручка'ga ham yozadi");
        Map<String, String> back = commits.get(0), in = commits.get(1);
        assertEquals("out", back.get("type"));
        assertEquals("2026-08-31", back.get("date"));
        assertFalse(back.containsKey("product-0-product_id"));
        assertEquals("in", in.get("type"));
        assertEquals("2026-10-07", in.get("date"));
        assertEquals("2", in.get("product-0-quantity"));
        for (var p : commits) {   // bir kontragentda bir xil summa — qarz nol; proyektsiz — Выручка'ga tushmaydi
            assertEquals("31", p.get("contractor"));
            assertEquals("2000000.00", p.get("amount"));
            assertFalse(p.containsKey("project"));
            assertNull(AdeskSyncService.goodsHead(p.get("description")), "🧹 tozalash bularni otgruzka deb o'chirmasin");
        }
        svc.apply(run());   // qayta bosish — nusxa yo'q
        assertEquals(2, commits.size());
        assertEquals(1, expenses.size());
        assertArrayEquals(new int[]{1, 1, 0}, svc.counts());
    }

    /** 🟰 Tenglik yoqilgach yangisi o'z sanasida va boshlang'ich kapitalni siljitmaydi; 31.08 ga yozilgani joyida qoladi. */
    @Test
    void levelKeepsOldRecordsAndDatesNewOnesThemselves() {
        enter.add(doc("enter", "E1", LocalDate.of(2026, 10, 7), SUM, pos("a", 1, SUM)));
        svc.apply(run());
        when(cfg.level()).thenReturn(true);
        enter.add(doc("enter", "E2", LocalDate.of(2026, 12, 20), 2 * SUM, pos("a", 2, SUM)));
        assertNull(links.get("back:E1").getMsCat());
        AdeskRun r = run();
        assertEquals(2, svc.apply(r).created());
        assertEquals(AdeskLevelService.OWN, links.get("back:E2").getMsCat());
        assertEquals("2026-12-20", commits.get(2).get("date"));
        assertEquals("out", commits.get(2).get("type"));
        assertEquals(LocalDate.of(2026, 8, 31), links.get("back:E1").getDocDate());
        assertEquals(0, r.capital());
        when(cfg.level()).thenReturn(false);   // o'chirilsa ham ko'chirilmaydi
        assertEquals(0, svc.apply(run()).updated());
        enter.remove(1);
        r = run();
        svc.apply(r);
        assertEquals(0, r.capital(), "o'z sanasidagisi olib tashlansa ham sentabr siljimaydi");
    }

    @Test
    void changedIsReplacedAndMissingIsRemoved() {
        loss.add(doc("loss", "L1", LocalDate.of(2026, 10, 5), SUM, pos("a", 1, SUM)));
        enter.add(doc("enter", "E1", LocalDate.of(2026, 10, 7), SUM, pos("a", 1, SUM)));
        svc.apply(run());
        loss.set(0, doc("loss", "L1", LocalDate.of(2026, 10, 5), 2 * SUM, pos("a", 2, SUM)));
        enter.clear();
        svc.afterSync(run());
        verify(ad).updateExpense(eq(502L), any());
        verify(ad).removeCommitment(500L);
        verify(ad).removeCommitment(501L);
        enter.add(doc("enter", "E1", LocalDate.of(2026, 10, 7), SUM, pos("a", 1, SUM)));
        svc.afterSync(run());                                       // MoySklad'da tiklandi
        enter.set(0, doc("enter", "E1", LocalDate.of(2026, 10, 7), 3 * SUM, pos("a", 3, SUM)));
        svc.afterSync(run());
        verify(ad).removeCommitment(503L);
        verify(ad).removeCommitment(504L);
        assertArrayEquals(new int[]{3, 0}, svc.removeAll(run()));
        verify(ad).removeExpense(502L);
        verify(cfg).setStockDocs(false);
    }

    /** Javob kelmagan yaratish avtomatik takrorlanmaydi: nusxa bo'lishi mumkin. */
    @Test
    void lostAnswerIsNotRetriedAutomatically() {
        loss.add(doc("loss", "L1", LocalDate.of(2026, 10, 5), SUM, pos("a", 1, SUM)));
        doThrow(new AdeskException(0, 0, "tarmoq xatosi", false)).doReturn(900L).when(ad).createExpense(any());
        svc.afterSync(run());
        svc.afterSync(run());
        verify(ad, times(1)).createExpense(any());
        assertEquals(1, svc.counts()[2]);
        assertEquals(1, svc.apply(run()).created());
    }

    @Test
    void trialTakesSmallestOfEachKindFromClosedMonth() {
        for (int m : new int[]{9, 10, 12}) loss.add(doc("loss", "L" + m, LocalDate.of(2026, m, 5), SUM, pos("a", 1, SUM)));
        loss.add(doc("loss", "L11", LocalDate.of(2026, 11, 5), 2 * SUM, pos("a", 1, 2 * SUM)));
        enter.add(doc("enter", "E11", LocalDate.of(2026, 11, 7), SUM, pos("a", 1, SUM)));
        assertEquals(List.of("L10", "E11"), svc.trial(run()).stream().map(AdeskStockDocService.Trial::number).toList());
        assertEquals(Set.of("loss:L10", "back:E11", "enter:E11"), links.keySet());
    }

    /** Eski kod narx bilan yozgan sinov yozuvi keyingi sinovda joyida to'g'rilanadi, nusxa yaratilmaydi. */
    @Test
    void trialFixesEarlierTrialRecordFirst() {
        loss.add(doc("loss", "L1", LocalDate.of(2026, 11, 5), SUM, pos("a", 1, SUM)));
        loss.add(doc("loss", "L2", LocalDate.of(2026, 11, 6), 2 * SUM, pos("a", 1, 2 * SUM)));
        loss.add(doc("loss", "L3", LocalDate.of(2026, 11, 7), 3 * SUM, pos("a", 1, 3 * SUM)));
        links.put("loss:L1", AdeskLink.builder().kind(AdeskLink.STOCK).msKey("loss:L1").adeskId(400L).hash("eski").status(AdeskLink.OK).build());
        assertEquals(List.of("L2"), svc.trial(run()).stream().map(AdeskStockDocService.Trial::number).toList());
        verify(ad).updateExpense(eq(400L), argThat(p -> p.get("products").contains("\"price\":\"0\"")));
        assertEquals(1, expenses.size());
        assertFalse(links.containsKey("loss:L3"));
    }

    static final LocalDate SEP12 = LocalDate.of(2026, 9, 12);

    /** a: 01.09 da −12, 12.09 da +12 → qoldiq 0; b: +5, minussiz. */
    void minusOpening() {
        when(cfg.stockMinus()).thenReturn(true);
        when(msr.stockQty(LocalDate.of(2026, 9, 1))).thenReturn(Map.of("a", -12.0));
        when(msr.stockQty(LocalDate.of(2026, 12, 26))).thenReturn(Map.of("b", 5.0));
        enter.add(doc("enter", "E1", SEP12, 17 * SUM, pos("a", 12, SUM), pos("b", 5, SUM)));
    }

    @Test
    void enterThatOnlyClosesMinusDoesNotReachAdeskStock() {
        minusOpening();
        svc.apply(run());
        assertEquals(2, commits.size());
        for (var p : commits) assertEquals("5000000.00", p.get("amount"), "ikkala yozuv bir xil kamayadi — qarz nol qoladi");
        Map<String, String> in = commits.get(1);
        assertEquals("51", in.get("product-0-product_id"));
        assertEquals("5", in.get("product-0-quantity"));
        assertFalse(in.containsKey("product-1-product_id"));
        assertTrue(expenses.isEmpty());
        svc.afterSync(run());
        assertEquals(2, commits.size(), "qayta yozilmaydi");
    }

    /** Avval to'liq yozilgan hujjat: yoqilganda almashadi, butunlay minusga ketgani o'chadi, o'chirilganda qaytadi. */
    @Test
    void switchingOnReplacesAndSwitchingOffRestores() {
        minusOpening();
        when(cfg.stockMinus()).thenReturn(false);
        enter.set(0, doc("enter", "E1", SEP12, 12 * SUM, pos("a", 12, SUM)));
        svc.apply(run());                                            // 500 — back, 501 — enter
        when(cfg.stockMinus()).thenReturn(true);
        when(msr.stockQty(LocalDate.of(2026, 12, 26))).thenReturn(Map.of());
        assertEquals(2, svc.apply(run()).removed());
        verify(ad).removeCommitment(500L);
        verify(ad).removeCommitment(501L);
        when(cfg.stockMinus()).thenReturn(false);
        assertEquals(2, svc.apply(run()).created());
        assertEquals("12", commits.get(3).get("product-0-quantity"));
    }

    @Test
    void supplyThatClosesMinusGoesToCost() {
        when(cfg.stockMinus()).thenReturn(true);
        when(msr.stockQty(any())).thenReturn(Map.of("a", 1.0));
        when(msr.goodsDocs(eq("demand"), any(), any(), any())).thenReturn(List.of(doc("demand", "D1", LocalDate.of(2026, 10, 1), 3 * SUM, pos("a", 3, SUM))));
        when(msr.goodsDocs(eq("supply"), any(), any(), any())).thenReturn(List.of(doc("supply", "S1", LocalDate.of(2026, 10, 5), 3 * SUM, pos("a", 3, SUM))));
        svc.apply(run());
        assertEquals(1, expenses.size());
        assertEquals("2026-10-05", expenses.get(0).get("date"));
        assertEquals("[{\"product_id\":50,\"price\":\"0\",\"quantity\":\"2\"}]", expenses.get(0).get("products"));
        assertTrue(links.containsKey("minus:S1"));
        assertArrayEquals(new int[]{0, 0, 0}, svc.counts(), "списание/оприходование sonini buzmaydi");
        when(cfg.stockMinus()).thenReturn(false);
        svc.apply(run());
        verify(ad).removeExpense(500L);
    }

    /** Og'ir o'qish faqat to'liq yurishda yoki оприходование o'zgarganda. */
    @Test
    void incrementalRunReusesMinusCalculation() {
        minusOpening();
        svc.apply(run());
        clearInvocations(msr);
        AdeskRun inc = new AdeskRun(false, LocalDateTime.now(), new AtomicBoolean());
        inc.orgLe.put("o", 5L);
        svc.afterSync(inc);
        verify(msr, never()).stockQty(any());
        enter.add(doc("enter", "E2", LocalDate.of(2026, 12, 1), SUM, pos("b", 1, SUM)));
        svc.afterSync(inc);
        verify(msr, times(2)).stockQty(any());
    }

    @Test
    void minusPlanWritesNothing() {
        minusOpening();
        when(cfg.stockMinus()).thenReturn(false);
        when(sync.links(any(), eq(AdeskLink.PRODUCT))).thenReturn(Map.of("a", AdeskLink.builder().msKey("a").name("Monoblok").build()));
        var p = svc.minusPlan(run());
        assertEquals(1, p.enters());
        assertEquals(12 * SUM, p.enterTiyin());
        assertEquals(List.of(new AdeskStockDocService.MinusItem("Monoblok", "12", 12 * SUM)), p.items());
        verifyNoInteractions(ad);
    }

    /** Narxi 0 otgruzka (tovar + xizmat): summasi nol bo'lgani uchun Adesk'ka o'tmagan — tovari o'sha kuni tannarxga yoziladi. */
    @Test
    void freeShipmentLeavesStockAtCost() {
        when(cfg.stockMinus()).thenReturn(true);
        when(msr.stockQty(LocalDate.of(2026, 9, 1))).thenReturn(Map.of("a", 5.0));
        when(msr.goodsDocs(eq("demand"), any(), any(), any())).thenReturn(List.of(doc("demand", "D1", LocalDate.of(2026, 9, 15), 0, pos("a", 5, 0), new MsPos("x", "service", 1, 0))));
        var p = svc.minusPlan(run());
        assertEquals(List.of(new AdeskStockDocService.FreeDoc("D1", LocalDate.of(2026, 9, 15), "nomsiz tovar 5")), p.free());
        assertTrue(expenses.isEmpty());
        svc.apply(run());
        svc.afterSync(run());
        assertEquals(1, expenses.size());
        assertEquals("2026-09-15", expenses.get(0).get("date"));
        assertEquals("[{\"product_id\":50,\"price\":\"0\",\"quantity\":\"5\"}]", expenses.get(0).get("products"));
        when(cfg.stockMinus()).thenReturn(false);
        svc.apply(run());
        verify(ad).removeExpense(500L);
    }

    /** a: 3 dona bor edi, 3 tasi oktabrda sotildi, 2 tasi qaytdi; tannarxi 600 ming. */
    void returned() {
        when(cfg.returnsMode()).thenReturn(AdeskConfig.RET_SUM);
        when(msr.stockQty(LocalDate.of(2026, 9, 1))).thenReturn(Map.of("a", 3.0));
        when(msr.stockQty(LocalDate.of(2026, 12, 26))).thenReturn(Map.of("a", 2.0));
        when(msr.goodsDocs(eq("demand"), any(), any(), any())).thenReturn(List.of(doc("demand", "D1", LocalDate.of(2026, 10, 1), 3 * SUM, pos("a", 3, SUM))));
        when(msr.goodsDocs(eq("salesreturn"), any(), any(), any())).thenReturn(List.of(doc("salesreturn", "R1", LocalDate.of(2026, 10, 5), 2 * SUM, pos("a", 2, SUM))));
        when(msr.returnCosts(LocalDate.of(2026, 10, 1), LocalDate.of(2026, 10, 31))).thenReturn(Map.of("a", 600_000_00L));
    }

    @Test
    void returnedGoodsEnterStockAtCostWithoutDebt() {
        returned();
        assertEquals("R1", svc.trialReturn(run()).number());
        Map<String, String> out = commits.get(0), in = commits.get(1);
        for (var p : commits) {
            assertEquals("1200000.00", p.get("amount"), "sotuv narxi emas, tannarx");
            assertEquals("2026-10-05", p.get("date"));
            assertEquals("31", p.get("contractor"));
            assertNull(AdeskSyncService.goodsHead(p.get("description")));
        }
        assertEquals("out", out.get("type"));
        assertEquals("77", out.get("project"));
        assertFalse(out.containsKey("product-0-product_id"));
        assertEquals("in", in.get("type"));
        assertFalse(in.containsKey("project"));
        assertEquals("2", in.get("product-0-quantity"));
        assertArrayEquals(new int[]{0, 0, 0}, svc.counts(), "оприходование soniga qo'shilmaydi");
        svc.afterSync(run());                                        // hali yoqilmagan: sinov yozuvi joyida qoladi
        verify(ad, never()).removeCommitment(anyLong());
        assertNull(svc.trialReturn(run()));
        when(cfg.stockReturns()).thenReturn(true);
        svc.afterSync(run());
        assertEquals(2, commits.size(), "nusxa yozilmaydi");
        assertArrayEquals(new int[]{2, 0}, svc.removeReturns(run()));
        verify(cfg).setStockReturns(false);
        assertEquals(0, svc.returnsCount());
    }

    /** Keyin sotilgan tovar sinovga olinmaydi: ta'siri keyingi oyda yo'qoladi. Rejim almashsa boshqa hujjatlar to'xtamaydi. */
    @Test
    void trialSkipsResoldGoodsAndModeChangeDoesNotStopOtherDocuments() {
        returned();
        when(msr.stockQty(LocalDate.of(2026, 12, 26))).thenReturn(Map.of("a", 1.0));
        when(msr.goodsDocs(eq("demand"), any(), any(), any())).thenReturn(List.of(doc("demand", "D1", LocalDate.of(2026, 10, 1), 3 * SUM, pos("a", 3, SUM)), doc("demand", "D2", LocalDate.of(2026, 11, 1), SUM, pos("a", 1, SUM))));
        assertEquals(1, svc.returnPlan(run()).docs());
        assertThrows(IllegalStateException.class, () -> svc.trialReturn(run()));
        when(cfg.stockReturns()).thenReturn(true);
        when(cfg.returnsMode()).thenReturn(AdeskConfig.RET_OFF);
        loss.add(doc("loss", "L1", LocalDate.of(2026, 10, 5), SUM, pos("a", 1, SUM)));
        AdeskRun r = run();
        svc.afterSync(r);
        assertEquals(1, expenses.size());
        assertTrue(commits.isEmpty());
        assertTrue(r.notes.stream().anyMatch(n -> n.contains("Qaytgan tovar yozilmadi")));
    }

    @Test
    void returnPlanCountsUnknownCostAndNeedsSumMode() {
        returned();
        when(msr.returnCosts(any(), any())).thenReturn(Map.of());
        var p = svc.returnPlan(run());
        assertEquals(0, p.docs());
        assertEquals(1, p.noCost());
        when(cfg.returnsMode()).thenReturn(AdeskConfig.RET_OFF);
        assertThrows(IllegalStateException.class, () -> svc.returnPlan(run()));
        verifyNoInteractions(ad);
    }

    /** 31.08 yozuvi qo'shilsa, o'zgarsa yoki olinsa — balans qancha siljishi yig'iladi. */
    @Test
    void openingDatedRecordsAreCountedForTheBalanceNotice() {
        enter.add(doc("enter", "E1", LocalDate.of(2026, 10, 7), 2 * SUM, pos("a", 2, SUM)));
        AdeskRun a = run(), b = run(), c = run(), d = run();
        svc.apply(a);
        svc.apply(b);
        enter.set(0, doc("enter", "E1", LocalDate.of(2026, 10, 7), 3 * SUM, pos("a", 3, SUM)));
        svc.apply(c);
        enter.clear();
        svc.apply(d);
        assertEquals(List.of(2 * SUM, 0L, SUM, -3 * SUM), List.of(a.capital(), b.capital(), c.capital(), d.capital()));
        String t = AdeskRunner.capitalText(d, LocalDate.of(2026, 9, 1));
        assertTrue(t.contains("31.08.2026") && t.contains("−") && t.contains("Собрать заново"), t);
        assertEquals("", AdeskRunner.capitalText(b, LocalDate.of(2026, 9, 1)));
    }

    @Test
    void offMeansNothingIsReadOrWritten() {
        when(cfg.stockDocs()).thenReturn(false);
        svc.afterSync(run());
        verifyNoInteractions(ad, msr);
    }
}
