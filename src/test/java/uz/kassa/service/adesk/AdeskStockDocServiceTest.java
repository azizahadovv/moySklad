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

    @Test
    void offMeansNothingIsReadOrWritten() {
        when(cfg.stockDocs()).thenReturn(false);
        svc.afterSync(run());
        verifyNoInteractions(ad, msr);
    }
}
