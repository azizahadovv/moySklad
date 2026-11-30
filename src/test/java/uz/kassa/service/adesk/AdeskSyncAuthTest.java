package uz.kassa.service.adesk;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import uz.kassa.domain.AdeskLink;
import uz.kassa.repo.AdeskLinkRepo;
import uz.kassa.service.adesk.AdeskMsReader.*;
import uz.kassa.service.moysklad.MsAuthException;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * B1 (E1): 28.11 09:51 dan MoySklad 401 — ro'yxatlar bo'sh ko'rinib, setCursor("money") kursorni oldinga surgan,
 * 28–29.11 hujjatlari Adesk'ka o'tmay qolgan. Endi 401 da yurish to'xtaydi: kursor joyida, hech narsa o'chirilmaydi,
 * hujjat ERROR deb belgilanmaydi (keyingi yurish uni odatdagidek o'qiydi).
 */
class AdeskSyncAuthTest {

    static final String ORG = "org-1";
    static final LocalDate START = LocalDate.of(2026, 9, 1);

    AdeskConfig cfg;
    AdeskClient ad;
    AdeskMsReader msr;
    AdeskLinkRepo repo;
    AdeskSyncService svc;
    List<AdeskLink> saved;

    @BeforeEach
    void setUp() {
        cfg = mock(AdeskConfig.class);
        ad = mock(AdeskClient.class);
        msr = mock(AdeskMsReader.class);
        repo = mock(AdeskLinkRepo.class);
        when(cfg.start()).thenReturn(START);
        when(cfg.effectiveEnd()).thenReturn(LocalDate.of(2026, 11, 29));
        when(cfg.today()).thenReturn(LocalDate.of(2026, 11, 29));
        when(cfg.catIncome()).thenReturn("Выручка");
        when(cfg.catTransfer()).thenReturn("Перемещение");
        when(cfg.currency()).thenReturn("UZS");
        when(cfg.get(anyString())).thenReturn(Optional.empty());
        when(cfg.get(AdeskConfig.CURSOR + "money")).thenReturn(Optional.of("2026-11-28T09:20:00"));
        when(cfg.get(AdeskConfig.CURSOR + "commit")).thenReturn(Optional.of("2026-11-28T09:20:00"));
        saved = new ArrayList<>();
        when(repo.save(any())).thenAnswer(inv -> { AdeskLink l = inv.getArgument(0); saved.add(l); return l; });
        when(repo.findByKind(anyString())).thenReturn(List.of());
        AdeskLink old = AdeskLink.builder().kind(AdeskLink.MONEY).msKey("old").adeskId(150253542L).status(AdeskLink.OK)
                .updatedAt(java.time.Instant.now().minusSeconds(3600)).build();
        when(repo.findByKind(AdeskLink.MONEY)).thenReturn(List.of(old));
        AdeskLink oldC = AdeskLink.builder().kind(AdeskLink.COMMIT).msKey("oldc").adeskId(9001L).status(AdeskLink.OK)
                .updatedAt(java.time.Instant.now().minusSeconds(3600)).build();
        when(repo.findByKind(AdeskLink.COMMIT)).thenReturn(List.of(oldC));
        svc = new AdeskSyncService(cfg, ad, msr, repo, mock(AdeskReverseService.class));
    }

    AdeskRun run(boolean full) {
        AdeskRun r = new AdeskRun(full, LocalDateTime.of(2026, 11, 29, 12, 0), new AtomicBoolean(false));
        r.orgs = List.of(new MsOrg(ORG, "001 NSB New Star Bukhara МЧЖ 302037932", "", "302037932", "001 NSB"));
        r.expenseItems = Map.of();
        r.account.put(ORG + ":CASH", 501L);
        r.catIn.put("Выручка", 11L);
        r.orgLe.put(ORG, 77L);
        return r;
    }

    static MsMoneyDoc cashin(String id, String agentId) {
        return new MsMoneyDoc(id, "cashin", "01307", LocalDate.of(2026, 11, 28), LocalDateTime.of(2026, 11, 28, 10, 25),
                1_900_000_00L, 1_900_000_00L, "", 1, ORG, ORG + ":CASH", agentId, "counterparty", "", "", "", true);
    }

    private void assertNothingAdvancedOrMarked() {
        verify(cfg, never()).set(startsWith(AdeskConfig.CURSOR), anyString());
        assertTrue(saved.stream().noneMatch(l -> AdeskLink.ERROR.equals(l.getStatus())), "hujjat ERROR deb belgilanmaydi");
        assertTrue(saved.stream().noneMatch(l -> AdeskLink.DELETED.equals(l.getStatus())), "hech narsa o'chirilmaydi");
        verify(ad, never()).removeTransactions(any());
        verify(ad, never()).removeCommitment(anyLong());
    }

    @Test
    void listReadFailureStopsIncrementalRunAndKeepsCursor() {
        when(msr.moneyDocs(eq(START), any(), notNull(), any())).thenThrow(new MsAuthException(401, "https://ms.test/entity/cashin"));
        assertThrows(MsAuthException.class, () -> svc.money(run(false)));
        assertNothingAdvancedOrMarked();
    }

    @Test
    void failureInsideOneDocumentIsNotSwallowed() {
        when(msr.moneyDocs(eq(START), any(), notNull(), any())).thenReturn(List.of(cashin("d1", "cp-new")));
        when(msr.counterparty("cp-new")).thenThrow(new MsAuthException(401, "https://ms.test/entity/counterparty/cp-new"));
        assertThrows(MsAuthException.class, () -> svc.money(run(false)));
        assertNothingAdvancedOrMarked();
        verify(ad, never()).createTransactions(anyList());
    }

    @Test
    void fullRunWithUnreadableListDeletesNothing() {
        when(msr.moneyDocs(eq(START), any(), isNull(), any())).thenThrow(new MsAuthException(401, "https://ms.test/entity/cashin"));
        assertThrows(MsAuthException.class, () -> svc.money(run(true)));
        assertNothingAdvancedOrMarked();
    }

    /* ==================== 403 — faqat o'sha bo'lim (2026-11-29 user qarori) ==================== */

    @Test
    void forbiddenGoodsEntityStopsAloneOthersSync() {
        MsGoodsDoc s = new MsGoodsDoc("s1", "supply", "00777", LocalDate.of(2026, 11, 28), 300_000_00L, ORG,
                "cp-1", "counterparty", "", true, List.of(new MsPos("p1", "product", 1, 300_000_00L)));
        when(repo.findByKind(AdeskLink.CONTRACTOR)).thenReturn(List.of(AdeskLink.builder().kind(AdeskLink.CONTRACTOR)
                .msKey("cp-1").adeskId(900L).status(AdeskLink.OK).build()));
        when(repo.findByKind(AdeskLink.PRODUCT)).thenReturn(List.of(AdeskLink.builder().kind(AdeskLink.PRODUCT)
                .msKey("p1").adeskId(800L).status(AdeskLink.OK).build()));
        when(msr.goodsDocs(anyString(), any(), any(), notNull())).thenReturn(List.of());
        when(msr.goodsDocs(eq("supply"), any(), any(), notNull())).thenReturn(List.of(s));
        when(msr.goodsDocs(eq("demand"), any(), any(), notNull())).thenThrow(new MsAuthException(403, "https://ms.test/entity/demand"));
        when(ad.commitments(any(), any())).thenReturn(List.of());
        when(ad.createCommitment(anyMap())).thenReturn(5001L);
        AdeskRun r = run(false);
        assertDoesNotThrow(() -> svc.commitments(r));
        verify(ad).createCommitment(anyMap());                                                   // priyomka o'tdi
        verify(cfg).set(eq(AdeskConfig.CURSOR + "commit"), anyString());                         // umumiy kursor
        verify(cfg).set(AdeskConfig.CURSOR + "commit.demand", "2026-11-28T09:20");               // otgruzka o'z joyida qoladi
        assertTrue(r.forbidden.contains("demand"));
    }

    @Test
    void forbiddenGoodsEntityLinksAreNotRemovedInFullRun() {
        when(repo.findByKind(AdeskLink.COMMIT)).thenReturn(List.of(
                AdeskLink.builder().kind(AdeskLink.COMMIT).msKey("d-old").msType("demand").adeskId(9001L).status(AdeskLink.OK)
                        .updatedAt(java.time.Instant.now().minusSeconds(3600)).build(),
                AdeskLink.builder().kind(AdeskLink.COMMIT).msKey("s-gone").msType("supply").adeskId(9002L).status(AdeskLink.OK)
                        .updatedAt(java.time.Instant.now().minusSeconds(3600)).build()));
        when(msr.goodsDocs(anyString(), any(), any(), isNull())).thenReturn(List.of());
        when(msr.goodsDocs(eq("demand"), any(), any(), isNull())).thenThrow(new MsAuthException(403, "https://ms.test/entity/demand"));
        when(ad.commitments(any(), any())).thenReturn(List.of());
        svc.commitments(run(true));
        verify(ad, never()).removeCommitment(9001L);   // o'qilmagan bo'lim — tegilmaydi
        verify(ad).removeCommitment(9002L);            // o'qilgan bo'limda MoySklad'da yo'q — odatdagidek olinadi
    }

    @Test
    void forbiddenMoneyEntityStopsAloneOthersSync() {
        when(msr.moneyDocs(eq(START), any(), notNull(), any()))
                .thenThrow(new MsPartialRead(List.of(cashin("d1", "cp-1")), Set.of("paymentout")));
        when(repo.findByKind(AdeskLink.CONTRACTOR)).thenReturn(List.of(AdeskLink.builder().kind(AdeskLink.CONTRACTOR)
                .msKey("cp-1").adeskId(900L).status(AdeskLink.OK).build()));
        when(ad.createTransactions(anyList())).thenReturn(Map.of("ms:d1", 7001L));
        AdeskRun r = run(false);
        assertDoesNotThrow(() -> svc.money(r));
        verify(ad).createTransactions(anyList());
        verify(cfg).set(eq(AdeskConfig.CURSOR + "money"), anyString());
        verify(cfg).set(AdeskConfig.CURSOR + "money.paymentout", "2026-11-28T09:20");
    }

    @Test
    void forbiddenMoneyEntityLinksAreNotRemovedInFullRun() {
        when(repo.findByKind(AdeskLink.MONEY)).thenReturn(List.of(
                AdeskLink.builder().kind(AdeskLink.MONEY).msKey("po-old").msType("paymentout").adeskId(150252001L).status(AdeskLink.OK)
                        .updatedAt(java.time.Instant.now().minusSeconds(3600)).build(),
                AdeskLink.builder().kind(AdeskLink.MONEY).msKey("ci-gone").msType("cashin").adeskId(150252002L).status(AdeskLink.OK)
                        .updatedAt(java.time.Instant.now().minusSeconds(3600)).build()));
        when(msr.moneyDocs(eq(START), any(), isNull(), any())).thenThrow(new MsPartialRead(List.of(), Set.of("paymentout")));
        when(ad.transactions(any(), any())).thenReturn(List.of());
        svc.money(run(true));
        verify(ad, never()).removeTransactions(argThat(ids -> ids.contains(150252001L)));
        verify(ad).removeTransactions(argThat(ids -> ids.contains(150252002L)));
    }

    @Test
    void commitmentFailureInsideDocumentIsNotSwallowed() {
        MsGoodsDoc d = new MsGoodsDoc("g1", "demand", "15001", LocalDate.of(2026, 11, 28), 500_000_00L, ORG,
                "cp-new", "counterparty", "", true, List.of(new MsPos("p1", "product", 1, 500_000_00L)));
        when(msr.goodsDocs(anyString(), any(), any(), notNull())).thenReturn(List.of());
        when(msr.goodsDocs(eq("demand"), any(), any(), notNull())).thenReturn(List.of(d));
        when(msr.counterparty("cp-new")).thenThrow(new MsAuthException(401, "x"));
        assertThrows(MsAuthException.class, () -> svc.commitments(run(false)));
        assertNothingAdvancedOrMarked();
        verify(ad, never()).createCommitment(anyMap());
    }
}
