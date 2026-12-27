package uz.kassa.service.adesk;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import uz.kassa.domain.AdeskLink;
import uz.kassa.repo.AdeskLinkRepo;
import uz.kassa.service.adesk.AdeskClient.AdCommit;
import uz.kassa.service.adesk.AdeskHttp.AdeskException;
import uz.kassa.service.adesk.AdeskMsReader.*;
import uz.kassa.service.moysklad.MsAuthException;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** 2026-12-25 «💳 Eski qarzlar»: boshlang'ich qarz hisobi, yo'nalishi, proyektsiz yozilishi, takrorlanmasligi va ortga qaytishi. */
class AdeskDebtServiceTest {

    static final LocalDate START = LocalDate.of(2026, 9, 1), TODAY = LocalDate.of(2026, 12, 25);
    static final long MLN = 100_000_000L;

    AdeskConfig cfg = mock(AdeskConfig.class);
    AdeskClient ad = mock(AdeskClient.class);
    AdeskMsReader msr = mock(AdeskMsReader.class);
    AdeskLinkRepo repo = mock(AdeskLinkRepo.class);
    AdeskDebtService svc;
    Map<String, AdeskLink> db = new LinkedHashMap<>();
    List<Map<String, String>> sent = new ArrayList<>();
    List<MsBalance> balances;

    @BeforeEach
    void setUp() {
        when(cfg.start()).thenReturn(START);
        when(cfg.today()).thenReturn(TODAY);
        when(cfg.effectiveEnd()).thenReturn(TODAY);
        when(cfg.currency()).thenReturn("UZS");
        when(cfg.fenceOff()).thenReturn(true);
        when(cfg.debtCorrections()).thenReturn(true);
        put(AdeskLink.ORG, "org-1", 1L);
        put(AdeskLink.CONTRACTOR, "a", 11L);
        put(AdeskLink.CONTRACTOR, "b", 12L);
        put(AdeskLink.CONTRACTOR, "c", 13L);
        when(repo.save(any())).thenAnswer(i -> { AdeskLink l = i.getArgument(0); db.put(l.getKind() + "/" + l.getMsKey(), l); return l; });
        when(repo.findByKind(anyString())).thenAnswer(i -> db.values().stream().filter(l -> l.getKind().equals(i.getArgument(0))).toList());
        when(ad.createCommitment(anyMap())).thenAnswer(i -> { sent.add(i.getArgument(0)); return 500L + sent.size(); });
        when(ad.commitments(any(), any())).thenReturn(List.of());
        when(msr.orgs()).thenReturn(List.of(new MsOrg("org-1", "001 NSB", "", "", "001 NSB")));
        when(msr.currencies()).thenReturn(Map.of());
        // a: hozir −5 mln, davrda otgruzka 4 mln va to'lov 2 mln → boshida −3 mln; b: boshida +2 mln (biz qarz); c: hammasi davr ichida → 0
        balances = List.of(new MsBalance("a", "Ali", -5 * MLN), new MsBalance("b", "Bek", 3 * MLN), new MsBalance("c", "Can", -MLN));
        when(msr.counterpartyBalances()).thenAnswer(i -> balances);
        when(msr.moneyDocs(any(), any(), any(), any())).thenReturn(List.of(money("m1", "cashin", "a", 2 * MLN, true), money("m2", "cashin", "a", 9 * MLN, false)));
        when(msr.goodsDocsLite(anyString(), any(), any())).thenReturn(List.of());
        when(msr.goodsDocsLite(eq("demand"), any(), any())).thenReturn(List.of(goods("d1", "demand", "a", 4 * MLN)));
        when(msr.goodsDocsLite(eq("supply"), any(), any())).thenReturn(List.of(goods("s1", "supply", "b", MLN)));
        when(msr.debtCorrections(any(), any(), any())).thenReturn(List.of(money("k1", "counterpartyadjustment", "c", -MLN, true)));
        svc = new AdeskDebtService(cfg, ad, msr, repo, new AdeskSyncService(cfg, ad, msr, repo, mock(AdeskReverseService.class)));
    }

    void put(String kind, String key, long id) {
        db.put(kind + "/" + key, AdeskLink.builder().kind(kind).msKey(key).adeskId(id).status(AdeskLink.OK).build());
    }

    static MsMoneyDoc money(String id, String entity, String agent, long sum, boolean applicable) {
        return new MsMoneyDoc(id, entity, "00497", LocalDate.of(2026, 10, 5), LocalDateTime.of(2026, 10, 5, 9, 0), sum, sum, "", 1, "org-1", "org-1:CASH",
                agent, "counterparty", "", "", "", applicable);
    }

    static MsGoodsDoc goods(String id, String entity, String agent, long sum) {
        return new MsGoodsDoc(id, entity, "1", LocalDate.of(2026, 10, 5), sum, "org-1", agent, "counterparty", "", true, List.of());
    }

    AdeskRun run() {
        AdeskRun r = new AdeskRun(false, LocalDateTime.of(2026, 12, 25, 21, 0), new AtomicBoolean(false));
        r.orgs = List.of(new MsOrg("org-1", "001 NSB", "", "", "001 NSB"));
        r.orgLe.put("org-1", 1L);
        return r;
    }

    AdeskLink link(String key) { return db.get(AdeskLink.DEBT + "/" + key); }

    @Test
    void openingIsBalanceMinusMovementSinceStart() {
        var o = svc.compute();
        assertEquals(Map.of("a", -3 * MLN, "b", 2 * MLN), Map.of(o.rows().get(0).cpId(), o.rows().get(0).tiyin(), o.rows().get(1).cpId(), o.rows().get(1).tiyin()));
        assertEquals(2, o.rows().size());
        assertEquals(-MLN, o.total());
        verify(msr, never()).goodsDocsLite(startsWith("retail"), any(), any());
    }

    @Test
    void writesPlainCommitmentsWithoutProjectBeforeStart() {
        var o = svc.applyOpenings(run(), -MLN, false);
        assertEquals(2, o.created());
        assertEquals(0, o.left());
        Map<String, String> a = sent.get(0), b = sent.get(1);
        assertEquals("out", a.get("type"));      // bizga qarzdor
        assertEquals("3000000.00", a.get("amount"));
        assertEquals("11", a.get("contractor"));
        assertEquals("2026-08-31", a.get("date"));
        assertEquals("in", b.get("type"));       // biz qarzdormiz
        for (Map<String, String> p : sent) {
            assertFalse(p.containsKey("project"), "proyektli yozuv Выручка'ga kirardi");
            assertTrue(p.keySet().stream().noneMatch(k -> k.startsWith("product-")));
            assertNull(AdeskSyncService.goodsHead(p.get("description")), "otgruzka nazoratlari bu yozuvga tegmasin");
        }
    }

    @Test
    void secondApplyWritesNothing() {
        svc.applyOpenings(run(), -MLN, false);
        sent.clear();
        var o = svc.applyOpenings(run(), -MLN, false);
        assertTrue(sent.isEmpty());
        assertEquals(0, o.left());
        verify(ad, never()).removeCommitment(anyLong());
    }

    @Test
    void differentTotalWritesNothing() {
        assertThrows(IllegalArgumentException.class, () -> svc.applyOpenings(run(), -2 * MLN, false));
        verify(ad, never()).createCommitment(anyMap());
    }

    @Test
    void trialWritesExactlyOne() {
        var o = svc.applyOpenings(run(), -MLN, true);
        assertEquals(1, sent.size());
        assertEquals("out", sent.get(0).get("type"), "Выручка xavfi faqat out yozuvda — sinov shuni ko'rsatishi kerak");
        assertEquals(1, o.left());
        assertTrue(o.sample().contains("Ali"));
    }

    @Test
    void verifyOnlyAndStaleCopyCannotWrite() {
        when(cfg.verifyOnly()).thenReturn(true);
        assertThrows(IllegalArgumentException.class, () -> svc.applyOpenings(run(), -MLN, false));
        when(cfg.verifyOnly()).thenReturn(false);
        when(cfg.fenceOff()).thenReturn(false);
        when(ad.countTransactions(any(), any())).thenReturn(5000L);
        assertThrows(IllegalArgumentException.class, () -> svc.applyOpenings(run(), -MLN, false));
        assertThrows(IllegalArgumentException.class, () -> svc.removeAll(run()));
        verify(ad, never()).createCommitment(anyMap());
    }

    /** Hisoblash paytida hujjat kiritilsa balans bilan harakat mos kelmaydi — qayta o'qiladi. */
    @Test
    void movingBalancesAreReadAgain() {
        List<MsBalance> old = List.of(new MsBalance("a", "Ali", -4 * MLN));
        when(msr.counterpartyBalances()).thenReturn(old, balances, balances, balances);
        assertEquals(-MLN, svc.compute().total());
        when(msr.counterpartyBalances()).thenReturn(old, balances, old, balances, old, balances);
        assertThrows(IllegalStateException.class, () -> svc.compute());
    }

    /** Yurish Adesk'ka yozgach uzilib, bog'lanish saqlanmagan: ikkinchi nusxa yaratilmaydi. */
    @Test
    void adoptsRecordLeftByInterruptedRun() {
        svc.applyOpenings(run(), -MLN, false);
        Map<String, String> a = sent.get(0);
        db.remove(AdeskLink.DEBT + "/open:a");
        when(ad.commitments(any(), any())).thenReturn(List.of(new AdCommit(501L, 2, new BigDecimal("3000000"), START.minusDays(1), 11L, a.get("description"), false, null)));
        sent.clear();
        svc.applyOpenings(run(), -MLN, false);
        assertTrue(sent.isEmpty());
        assertEquals(501L, link("open:a").getAdeskId());
    }

    @Test
    void correctionIsWrittenChangedAndRemoved() {
        svc.corrections(run());
        assertEquals("out", sent.get(0).get("type"));
        assertEquals("1000000.00", sent.get(0).get("amount"));
        // hujjat 05.10 dagi: o'z sanasida yozilsa oktabr balansi buziladi (qarshi tomoni yo'q), shuning uchun boshlang'ich qarzga
        assertEquals("2026-08-31", sent.get(0).get("date"));
        assertTrue(sent.get(0).get("description").startsWith("MS Корректировка взаиморасчетов №00497 · 05.10.2026"));
        // ishorasi va summasi o'zgardi: yangisi yaratiladi, keyin eskisi o'chadi
        when(msr.debtCorrections(any(), any(), any())).thenReturn(List.of(money("k1", "counterpartyadjustment", "c", 2 * MLN, true)));
        svc.corrections(run());
        assertEquals("in", sent.get(1).get("type"));
        verify(ad).removeCommitment(501L);
        // o'tkazilmagan / o'chirilgan
        when(msr.debtCorrections(any(), any(), any())).thenReturn(List.of(money("k1", "counterpartyadjustment", "c", 2 * MLN, false)));
        svc.corrections(run());
        verify(ad).removeCommitment(502L);
        assertEquals(AdeskLink.DELETED, link("adj:k1").getStatus());
    }

    @Test
    void levelDatesNewCorrectionsThemselvesAndKeepsOldOnes() {
        svc.corrections(run());
        when(cfg.level()).thenReturn(true);
        when(msr.debtCorrections(any(), any(), any())).thenReturn(List.of(money("k1", "counterpartyadjustment", "c", -MLN, true), money("k2", "counterpartyadjustment", "a", MLN, true)));
        AdeskRun r = run();
        svc.corrections(r);
        assertEquals(2, sent.size(), "eskisi qayta yozilmaydi");
        assertEquals("2026-10-05", sent.get(1).get("date"));
        assertEquals(0, r.capital());
    }

    /** Xodim va o'z firmamiz Adesk debitorida turmaydi (user qarori, 2026-12-26). */
    @Test
    void correctionsOfEmployeesAndOwnFirmsAreSkipped() {
        MsMoneyDoc k = money("k1", "counterpartyadjustment", "c", -MLN, true);
        when(msr.debtCorrections(any(), any(), any())).thenReturn(List.of(k, agent(k, "k2", "employee"), agent(k, "k3", "organization")));
        svc.corrections(run());
        assertEquals(1, sent.size());
        assertNotNull(link("adj:k1"));
        assertNull(link("adj:k2"));
        assertNull(link("adj:k3"));
    }

    static MsMoneyDoc agent(MsMoneyDoc d, String id, String type) {
        return new MsMoneyDoc(id, d.entity(), d.number(), d.date(), LocalDateTime.of(2026, 10, 5, 9, 0), d.sumTiyin(), d.sumTiyin(), "", 1, "org-1", "org-1:CASH",
                "x", type, "", "", "", true);
    }

    @Test
    void correctionsStayOffByDefaultAndOn403() {
        when(cfg.debtCorrections()).thenReturn(false);
        svc.corrections(run());
        verify(msr, never()).debtCorrections(any(), any(), any());
        when(cfg.debtCorrections()).thenReturn(true);
        when(msr.debtCorrections(any(), any(), any())).thenThrow(new MsAuthException(403, "https://x/entity/counterpartyadjustment"));
        AdeskRun r = run();
        svc.corrections(r);
        assertNull(r.fatal);
        assertEquals(1, r.notes.size());
        verify(ad, never()).createCommitment(anyMap());
    }

    /** Bo'sh o'qilgan ro'yxat hamma yozuvni o'chirib yubormaydi. */
    @Test
    void emptyListDoesNotWipeCorrections() {
        for (int i = 0; i < 30; i++) put(AdeskLink.DEBT, "adj:x" + i, 900 + i);
        when(msr.debtCorrections(any(), any(), any())).thenReturn(List.of());
        AdeskRun r = run();
        svc.corrections(r);
        verify(ad, never()).removeCommitment(anyLong());
        assertEquals(1, r.notes.size());
    }

    /** Ro'yxat vaqtincha o'qilmasa: sinxron yiqilmaydi, takror so'ralmaydi, tekshirilmagan holda hech narsa yozilmaydi. */
    @Test
    void unreadableListsDoNotFailTheRunOrWriteBlindly() {
        when(ad.commitments(any(), any())).thenThrow(new IllegalStateException("chala"));
        AdeskRun r = run();
        var o = svc.applyOpenings(r, -MLN, false);
        assertEquals(2, o.left());
        verify(ad, times(1)).commitments(any(), any());
        when(msr.debtCorrections(any(), any(), any())).thenThrow(new IllegalStateException("timeout"));
        AdeskRun r2 = run();
        assertDoesNotThrow(() -> svc.corrections(r2));
        assertNull(r2.fatal);
        assertEquals(1, r2.notes.size());
        verify(ad, never()).createCommitment(anyMap());
    }

    @Test
    void rejectedRecordIsReportedAndRetried() {
        doThrow(new AdeskException(400, 1, "rad", false)).doAnswer(i -> { sent.add(i.getArgument(0)); return 777L; }).when(ad).createCommitment(anyMap());
        svc.corrections(run());
        assertEquals(AdeskLink.ERROR, link("adj:k1").getStatus());
        svc.corrections(run());
        assertEquals(AdeskLink.OK, link("adj:k1").getStatus());
        assertEquals(777L, link("adj:k1").getAdeskId());
        LocalDate day = START.minusDays(1);
        verify(ad, times(2)).commitments(day, day);   // butun davr emas
    }

    @Test
    void removeAllTouchesOnlyDebtRecords() {
        svc.applyOpenings(run(), -MLN, false);
        svc.corrections(run());
        put(AdeskLink.COMMIT, "d1", 42L);
        var o = svc.removeAll(run());
        assertEquals(3, o.removed());
        verify(cfg).setDebtCorrections(false);
        ArgumentCaptor<Long> ids = ArgumentCaptor.forClass(Long.class);
        verify(ad, times(3)).removeCommitment(ids.capture());
        assertFalse(ids.getAllValues().contains(42L));
        assertArrayEquals(new int[]{0, 0, 0}, svc.counts());
    }
}
