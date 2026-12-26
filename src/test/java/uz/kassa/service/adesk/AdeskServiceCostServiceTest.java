package uz.kassa.service.adesk;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import uz.kassa.domain.AdeskLink;
import uz.kassa.repo.AdeskLinkRepo;
import uz.kassa.service.adesk.AdeskClient.AdProduct;
import uz.kassa.service.adesk.AdeskHttp.AdeskException;
import uz.kassa.service.adesk.AdeskMsReader.*;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** 🧰 Xizmat priyomkasi → «Списать в себестоимость»: faqat xizmat qatorlari, nusxasiz, id bo'yicha qaytariladi. */
class AdeskServiceCostServiceTest {

    static final long SUM = 1_000_000_00L;

    AdeskConfig cfg = mock(AdeskConfig.class);
    AdeskClient ad = mock(AdeskClient.class);
    AdeskMsReader msr = mock(AdeskMsReader.class);
    AdeskLinkRepo repo = mock(AdeskLinkRepo.class);
    AdeskSyncService sync = mock(AdeskSyncService.class);
    AdeskPayFixService pays = mock(AdeskPayFixService.class);
    AdeskServiceCostService svc = new AdeskServiceCostService(cfg, ad, msr, repo, sync, pays);
    Map<String, AdeskLink> costs = new HashMap<>();
    List<AdeskLink> commits = new ArrayList<>();
    List<MsGoodsDoc> docs = new ArrayList<>();

    @BeforeEach
    void setUp() {
        when(pays.scan(any(), any(), any())).thenReturn(new AdeskPayFixService.Scan(List.of(), List.of(), List.of()));
        when(pays.fix(any(), any(), any(), any())).thenReturn(new int[2]);
        when(pays.removeAll(any())).thenReturn(new int[3]);
        when(cfg.start()).thenReturn(LocalDate.of(2026, 9, 1));
        when(cfg.effectiveEnd()).thenReturn(LocalDate.of(2026, 12, 26));
        when(cfg.today()).thenReturn(LocalDate.of(2026, 12, 26));
        when(cfg.serviceCosts()).thenReturn(true);
        when(ad.products()).thenReturn(List.of(new AdProduct(50, "Ish haqi", "", 2), new AdProduct(51, "Ustanovka", "", 1)));
        when(msr.goodsDocs(eq("supply"), any(), any(), any())).thenReturn(docs);
        when(repo.findByKind(anyString())).thenReturn(List.of());
        when(repo.findByKind(AdeskLink.PRODUCT)).thenReturn(List.of(link("svc", 50), link("good", 51)));
        when(repo.findByKind(AdeskLink.COMMIT)).thenReturn(commits);
        when(repo.save(any())).thenAnswer(i -> i.getArgument(0));
        when(sync.links(any(), eq(AdeskLink.SVCCOST))).thenReturn(costs);
        when(sync.links(any(), eq(AdeskLink.ORG))).thenReturn(new HashMap<>(Map.of("o", link("o", 5))));
        when(sync.resolveProject(any())).thenReturn(77L);
        when(ad.createExpense(any())).thenReturn(901L, 902L, 903L, 904L);
    }

    static AdeskLink link(String key, long id) { return AdeskLink.builder().msKey(key).adeskId(id).name(key).status(AdeskLink.OK).build(); }

    static AdeskRun run(boolean full) {
        AdeskRun r = new AdeskRun(full, LocalDateTime.now(), new AtomicBoolean());
        r.orgLe.put("o", 5L);
        return r;
    }

    void supply(String id, LocalDate date, boolean linked, MsPos... pos) {
        docs.add(new MsGoodsDoc(id, "supply", id, date, SUM, "o", "a", "counterparty", "", true, List.of(pos), "", "", 1, SUM));
        if (linked) commits.add(link(id, 800 + commits.size()));
    }

    static MsPos work(double q, long price) { return new MsPos("svc", "service", q, price); }

    @Test
    void writesOnlyServiceRowsOfDocumentsPresentInAdesk() {
        supply("s1", LocalDate.of(2026, 10, 5), true, new MsPos("good", "product", 3, SUM), work(1, 2 * SUM), work(1, SUM));
        supply("s2", LocalDate.of(2026, 10, 6), true, new MsPos("good", "service", 1, SUM));   // Adesk'da tovar turida
        supply("s3", LocalDate.of(2026, 10, 7), false, work(1, SUM));   // majburiyati yo'q
        var o = svc.apply(run(true), false);
        assertEquals(1, o.created());
        ArgumentCaptor<Map<String, String>> p = ArgumentCaptor.captor();
        verify(ad, times(1)).createExpense(p.capture());
        assertEquals(Map.of("date", "2026-10-05", "legal_entity", "5", "project", "77",
                "products", "[{\"product_id\":50,\"price\":\"1500000.00\",\"quantity\":\"2\"}]"), p.getValue());   // bir xizmat — bitta qator
        assertEquals(3 * SUM, costs.get("s1").getSumTiyin());
        assertEquals(0, svc.apply(run(true), false).created());   // qayta bosish — nusxa yo'q
        verify(ad, times(1)).createExpense(any());
    }

    @Test
    void changedIsUpdatedInPlaceAndMissingIsRemoved() {
        supply("s1", LocalDate.of(2026, 10, 5), true, work(1, SUM));
        supply("s2", LocalDate.of(2026, 10, 6), true, work(1, SUM));
        svc.apply(run(true), false);
        docs.clear();
        supply("s1", LocalDate.of(2026, 10, 5), false, work(1, 2 * SUM));
        var o = svc.apply(run(true), false);
        assertEquals(1, o.updated());
        assertEquals(1, o.removed());
        verify(ad).updateExpense(eq(901L), any());
        verify(ad).removeExpense(902L);
        verify(ad, times(2)).createExpense(any());
    }

    /** Javob kelmagan yaratish avtomatik qaytarilmaydi — izoh yo'qligi sababli nusxani topib bo'lmaydi. */
    @Test
    void lostAnswerIsNotRetriedAutomatically() {
        supply("s1", LocalDate.of(2026, 10, 5), true, work(1, SUM));
        doThrow(new AdeskException(0, 0, "tarmoq xatosi", false)).doReturn(905L).when(ad).createExpense(any());
        svc.afterSync(run(true));
        svc.afterSync(run(true));
        verify(ad, times(1)).createExpense(any());
        assertEquals(AdeskLink.ERROR, costs.get("s1").getStatus());
        assertThrows(IllegalStateException.class, () -> svc.apply(run(true), true));   // sinov ham takrorlanmaydi
        verify(ad, times(1)).createExpense(any());
        assertEquals(1, svc.apply(run(true), false).created());   // tugma bosilganda
    }

    @Test
    void trialPicksSmallestFromClosedMonthAfterTheFirst() {
        supply("sep", LocalDate.of(2026, 9, 5), true, work(1, 200_000_00L));
        supply("dec", LocalDate.of(2026, 12, 5), true, work(1, 200_000_00L));
        supply("tiny", LocalDate.of(2026, 10, 5), true, work(1, 1_000_00L));
        supply("oct", LocalDate.of(2026, 10, 8), true, work(1, 600_000_00L));
        supply("nov", LocalDate.of(2026, 11, 8), true, work(1, 900_000_00L));
        var o = svc.apply(run(true), true);
        assertEquals(600_000_00L, o.tiyin());
        assertEquals(Set.of("oct"), costs.keySet());
    }

    @Test
    void syncIsSilentWhenOffOrNothingChanged() {
        supply("s1", LocalDate.of(2026, 10, 5), true, work(1, SUM));
        svc.afterSync(run(false));   // hech narsa o'zgarmagan
        when(cfg.serviceCosts()).thenReturn(false);
        svc.afterSync(run(true));
        verifyNoInteractions(ad, msr);
        when(cfg.serviceCosts()).thenReturn(true);
        AdeskRun r = run(false);
        r.inc("cm.created");
        svc.afterSync(r);
        verify(ad).createExpense(any());
    }

    /** Hisob-kitob statyasi topilmasa hech narsa yozilmaydi: xarajat bor, to'lov eskicha — ikki marta xarajat bo'lardi. */
    @Test
    void nothingIsWrittenWithoutSettlementCategory() {
        supply("s1", LocalDate.of(2026, 10, 5), true, work(1, SUM));
        when(pays.settleCategory()).thenThrow(new IllegalStateException("yo'q"));
        assertThrows(IllegalStateException.class, () -> svc.apply(run(true), false));
        verify(ad, never()).createExpense(any());
    }

    /** Xodim va o'z firmamiz debitorda turmaydi (user 2026-12-26); kontragent to'lovi priyomkasidan qat'i nazar qarz harakati. */
    @Test
    void onlyCounterpartiesKeepDebt() {
        when(repo.findByKind(AdeskLink.CONTRACTOR)).thenReturn(List.of(link("a", 11), link("b", 12), link("dup", 13)));
        when(repo.findByKind(AdeskLink.EMPLOYEE)).thenReturn(List.of(link("e", 21), link("e2", 13)));   // 13 — Adesk'da bitta kontragentga birlashgan
        when(repo.findByKind(AdeskLink.ORGC)).thenReturn(List.of(link("o", 31)));
        supply("s1", LocalDate.of(2026, 10, 5), true, work(1, SUM));
        svc.apply(run(true), false);
        verify(pays).fix(any(), any(), any(), eq(Map.of(11L, AdeskPayFixService.Group.SERVICE, 12L, AdeskPayFixService.Group.SERVICE,
                21L, AdeskPayFixService.Group.NONE, 31L, AdeskPayFixService.Group.NONE)));
    }

    /** Priyomkasi yo'q kontragentga to'lov ro'yxatda ko'rsatiladi: xarajati foydaga tushmaydi. */
    @Test
    void planListsPaymentsWithoutReceipt() {
        when(repo.findByKind(AdeskLink.CONTRACTOR)).thenReturn(List.of(link("a", 11), link("b", 12)));
        supply("s1", LocalDate.of(2026, 10, 5), true, work(1, SUM));   // a
        List<AdeskPayFixService.Change> l = new ArrayList<>();
        for (long c : new long[]{11, 12, 21}) l.add(new AdeskPayFixService.Change(new AdeskClient.AdTx(c, 2, java.math.BigDecimal.TEN, LocalDate.of(2026, 10, 9), 7L, 20L, c, "", false, false, "",
                "Зарплата", "K", 77L, "Kassa", null, true, null), link("m", c), c == 21 ? AdeskPayFixService.Group.NONE : AdeskPayFixService.Group.SERVICE, 20L, 90L, true, null));
        when(pays.scan(any(), any(), any())).thenReturn(new AdeskPayFixService.Scan(l, List.of(), List.of()));
        assertEquals(List.of(12L), svc.plan().noReceipt().stream().map(x -> x.tx().contractorId()).toList());
    }

    /** To'lov o'zi MoySklad'ni qayta o'qitmaydi; guruh o'zgarsa (birinchi priyomka) hamma to'lov qayta ko'riladi; kirim — sabab emas. */
    @Test
    void ordinaryRunReadsReceiptsOnlyWhenGoodsChanged() {
        when(repo.findByKind(AdeskLink.CONTRACTOR)).thenReturn(List.of(link("a", 11)));
        LocalDate start = LocalDate.of(2026, 9, 1), day = LocalDate.of(2026, 12, 25);
        AdeskLink p = link("p1", 1), old = link("p2", 2), in = link("p3", 3);
        java.time.Instant later = java.time.Instant.now().plusSeconds(3600);
        p.setDocDate(day); p.setSumTiyin(-SUM); p.setUpdatedAt(later);
        old.setDocDate(LocalDate.of(2026, 10, 1)); old.setSumTiyin(-SUM); old.setUpdatedAt(java.time.Instant.now().minusSeconds(3600));
        in.setDocDate(LocalDate.of(2026, 11, 1)); in.setSumTiyin(SUM); in.setUpdatedAt(later);
        Map<String, AdeskLink> money = new HashMap<>(Map.of("p2", old, "p3", in));
        when(sync.links(any(), eq(AdeskLink.MONEY))).thenReturn(money);
        svc.afterSync(run(false));
        verifyNoInteractions(msr, pays);
        svc.afterSync(run(true));                       // guruhlar eslab qolinadi
        verify(pays).fix(any(), eq(start), any(), eq(Map.of(11L, AdeskPayFixService.Group.SERVICE)));
        money.put("p1", p);
        svc.afterSync(run(false));
        verify(pays).fix(any(), eq(day), any(), eq(Map.of(11L, AdeskPayFixService.Group.SERVICE)));
        verify(msr, times(1)).goodsDocs(any(), any(), any(), any());
        supply("s1", LocalDate.of(2026, 12, 25), true, work(1, SUM));
        when(repo.findByKind(AdeskLink.CONTRACTOR)).thenReturn(List.of(link("a", 11), link("b", 12)));   // yangi kontragent
        AdeskRun g = run(false);
        g.inc("cm.created");
        svc.afterSync(g);
        verify(pays).fix(any(), eq(start), any(), eq(Map.of(11L, AdeskPayFixService.Group.SERVICE, 12L, AdeskPayFixService.Group.SERVICE)));
    }

    @Test
    void rollbackRemovesOnlyOwnRecordsAndTurnsOff() {
        costs.put("s1", link("s1", 901));
        costs.put("s2", link("s2", 902));
        doThrow(new AdeskException(200, 0, "Не удается найти запрашиваемый объект", false)).when(ad).removeExpense(902L);
        var o = svc.removeAll(run(true));
        assertEquals(2, o.removed());
        verify(cfg).setServiceCosts(false);
        verify(ad, times(2)).removeExpense(anyLong());
        assertEquals(AdeskLink.DELETED, costs.get("s2").getStatus());
    }
}
