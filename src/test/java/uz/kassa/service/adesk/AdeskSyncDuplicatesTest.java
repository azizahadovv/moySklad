package uz.kassa.service.adesk;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import uz.kassa.domain.AdeskLink;
import uz.kassa.repo.AdeskLinkRepo;
import uz.kassa.service.adesk.AdeskClient.AdCommit;
import uz.kassa.service.adesk.AdeskClient.AdTx;
import uz.kassa.service.adesk.AdeskMsReader.*;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** B2 (E10, AUDIT 3.9-1/5/6/8): dublikat va yetim yozuvlarga qarshi himoyalar. */
class AdeskSyncDuplicatesTest {

    static final String ORG = "org-1";
    static final LocalDate START = LocalDate.of(2026, 9, 1), DAY = LocalDate.of(2026, 11, 28);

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
        saved = new ArrayList<>();
        when(repo.save(any())).thenAnswer(inv -> { AdeskLink l = inv.getArgument(0); saved.add(l); return l; });
        when(repo.findByKind(anyString())).thenReturn(List.of());
        // avvalgi yurishlardan bitta bog'lanish — bo'sh bo'lsa money() inkremental emas, to'liq rejimga o'tadi
        when(repo.findByKind(AdeskLink.MONEY)).thenReturn(List.of(link(AdeskLink.MONEY, "old-0", "cashin", 150000000L)));
        when(ad.transactions(any(), any())).thenReturn(List.of());
        when(ad.commitments(any(), any())).thenReturn(List.of());
        svc = new AdeskSyncService(cfg, ad, msr, repo, mock(AdeskReverseService.class));
    }

    AdeskRun run(boolean full) {
        AdeskRun r = new AdeskRun(full, LocalDateTime.of(2026, 11, 29, 21, 0), new AtomicBoolean(false));
        r.orgs = List.of(new MsOrg(ORG, "001 NSB New Star Bukhara МЧЖ 302037932", "", "302037932", "001 NSB"));
        r.expenseItems = Map.of();
        r.account.put(ORG + ":CASH", 501L);
        r.catIn.put("Выручка", 11L);
        r.orgLe.put(ORG, 77L);
        return r;
    }

    static MsMoneyDoc cashin(String id, boolean applicable) {
        return new MsMoneyDoc(id, "cashin", "01307", DAY, LocalDateTime.of(2026, 11, 28, 10, 25),
                1_900_000_00L, 1_900_000_00L, "", 1, ORG, ORG + ":CASH", ORG, "organization", "", "", "", applicable);
    }

    static AdeskLink link(String kind, String msKey, String msType, long adeskId) {
        return AdeskLink.builder().kind(kind).msKey(msKey).msType(msType).adeskId(adeskId).status(AdeskLink.OK)
                .updatedAt(Instant.now().minusSeconds(3600)).build();
    }

    static AdTx adTx(long id, String importedId, String desc) {
        return new AdTx(id, 1, new BigDecimal("1900000.00"), DAY, 501L, 11L, null, desc, false, false, importedId, "", "", null, "Касса", null);
    }

    static AdCommit commit(long id, String head, boolean shipment) {
        return new AdCommit(id, 2, new BigDecimal("1000.00"), DAY, 900L, head, shipment, 3L);
    }

    /* ---------------- B2.2: nusxa himoyasi majburiyatlarni ham sanaydi ---------------- */

    @Test
    void manyUnlinkedCommitmentsStopTheRun() {
        List<AdCommit> cs = new ArrayList<>();
        List<AdeskLink> ls = new ArrayList<>();
        for (int i = 1; i <= 100; i++) {
            cs.add(commit(9000 + i, "MS Отгрузка №" + (15000 + i), true));
            if (i <= 90) ls.add(link(AdeskLink.COMMIT, "d" + i, "demand", 9000 + i));
        }
        when(ad.commitments(any(), any())).thenReturn(cs);
        when(repo.findByKind(AdeskLink.COMMIT)).thenReturn(ls);
        String why = svc.staleCommitments();
        assertNotNull(why, "10 ta bog'lanmagan (10%) — 3% dan ko'p");
        assertTrue(why.contains("10"), why);

        AdeskRun r = run(false);
        svc.run(r);
        assertTrue(r.staleDb);
        verify(ad, never()).createCommitment(anyMap());
        verifyNoInteractions(msr);
    }

    @Test
    void fewUnlinkedOrForeignFormatCommitmentsDoNotStop() {
        List<AdCommit> cs = new ArrayList<>();
        List<AdeskLink> ls = new ArrayList<>();
        for (int i = 1; i <= 100; i++) {
            cs.add(commit(9000 + i, "MS Отгрузка №" + (15000 + i), true));
            if (i <= 98) ls.add(link(AdeskLink.COMMIT, "d" + i, "demand", 9000 + i));
        }
        for (int i = 1; i <= 40; i++) cs.add(commit(8000 + i, "пул операцияси асосида", false));   // Adesk o'zi yaratgan (isShipment=false)
        when(ad.commitments(any(), any())).thenReturn(cs);
        when(repo.findByKind(AdeskLink.COMMIT)).thenReturn(ls);
        assertNull(svc.staleCommitments(), "2 ta (2%) — chegaradan past; pul asosidagilar sanalmaydi");
    }

    /* ---------------- B2.3: yaratishdan oldin Adesk'da importedId bo'yicha qidiruv ---------------- */

    @Test
    void existingAdeskOperationIsLinkedNotCreated() {
        when(msr.moneyDocs(eq(START), any(), notNull(), any())).thenReturn(List.of(cashin("d1", true)));
        when(ad.transactions(any(), any())).thenReturn(List.of(adTx(7777L, "ms:d1", "boshqa nusxa yozgan")));
        AdeskRun r = run(false);
        svc.money(r);
        verify(ad, never()).createTransactions(anyList());
        AdeskLink l = saved.stream().filter(x -> "d1".equals(x.getMsKey())).reduce((a, b) -> b).orElseThrow();
        assertEquals(7777L, l.getAdeskId());
        assertEquals(AdeskLink.OK, l.getStatus());
    }

    @Test
    void existingOperationWithoutImportedIdIsMatchedByDocumentReference() {
        when(msr.moneyDocs(eq(START), any(), notNull(), any())).thenReturn(List.of(cashin("d1", true)));
        when(ad.transactions(any(), any())).thenReturn(List.of(adTx(7778L, "", "MS Приходный ордер №01307")));
        svc.money(run(false));
        verify(ad, never()).createTransactions(anyList());
        assertTrue(saved.stream().anyMatch(x -> "d1".equals(x.getMsKey()) && Long.valueOf(7778L).equals(x.getAdeskId())));
    }

    /**
     * Topshiriq B2 testi: javob ikki marta yo'qolsa ham (yaratilgan, lekin bot bilmaydi) Adesk'da bitta operatsiya bo'ladi va keyingi
     * yurish takror yaratmaydi: 1-yurish — POST bir marta (qayta yuborilmaydi), 2-yurish — Adesk'da topib bog'laydi, POST yo'q.
     */
    @Test
    void lostCreateResponsesNeverDuplicate() {
        when(msr.moneyDocs(eq(START), any(), notNull(), any())).thenReturn(List.of(cashin("d1", true)));
        List<AdTx> inAdesk = new ArrayList<>();
        when(ad.transactions(any(), any())).thenAnswer(inv -> new ArrayList<>(inAdesk));
        when(ad.createTransactions(anyList())).thenAnswer(inv -> {
            inAdesk.add(adTx(7001L, "ms:d1", "MS Приходный ордер №01307"));   // server yaratdi…
            throw new AdeskHttp.AdeskException(0, 0, "tarmoq xatosi: request timed out", false);   // …javob yo'qoldi
        });
        AdeskRun r1 = run(false);
        svc.money(r1);
        verify(ad, times(1)).createTransactions(anyList());
        svc.money(run(false));   // keyingi yurish
        verify(ad, times(1)).createTransactions(anyList());   // qayta yaratilmadi
        assertEquals(1, inAdesk.size());
        assertTrue(saved.stream().anyMatch(x -> "d1".equals(x.getMsKey()) && Long.valueOf(7001L).equals(x.getAdeskId())
                && AdeskLink.OK.equals(x.getStatus())));
    }

    /** 2026-11-29 user qo'shimchasi: izoh+hisob+summa+sana bo'yicha topilgan, lekin boshqa MS hujjatiga bog'langan operatsiya olinmaydi. */
    @Test
    void referenceMatchLinkedToAnotherDocumentIsNotAdopted() {
        when(repo.findByKind(AdeskLink.MONEY)).thenReturn(List.of(link(AdeskLink.MONEY, "other", "cashin", 7778L)));
        when(msr.moneyDocs(eq(START), any(), notNull(), any())).thenReturn(List.of(cashin("d1", true)));
        when(ad.transactions(any(), any())).thenReturn(List.of(adTx(7778L, "", "MS Приходный ордер №01307")));
        when(ad.createTransactions(anyList())).thenReturn(Map.of("ms:d1", 8888L));
        svc.money(run(false));
        verify(ad).createTransactions(anyList());
        assertTrue(saved.stream().noneMatch(x -> "d1".equals(x.getMsKey()) && Long.valueOf(7778L).equals(x.getAdeskId())));
    }

    /**
     * Yaratish javobida id bo'lmasa (Adesk importedId takrorini tashlab yuboradi) — eski «izoh bo'yicha qayta bog'lash» ham
     * boshqa hujjatga bog'langan operatsiyani olmaydi.
     */
    @Test
    void fallbackAfterCreateDoesNotTakeOperationOfAnotherDocument() {
        when(repo.findByKind(AdeskLink.MONEY)).thenReturn(List.of(link(AdeskLink.MONEY, "other", "cashin", 7778L)));
        when(msr.moneyDocs(eq(START), any(), notNull(), any())).thenReturn(List.of(cashin("d1", true)));
        when(ad.transactions(any(), any())).thenReturn(List.of(adTx(7778L, "", "MS Приходный ордер №01307")));
        when(ad.createTransactions(anyList())).thenReturn(Map.of());   // javobda id yo'q
        svc.money(run(false));
        assertTrue(saved.stream().noneMatch(x -> "d1".equals(x.getMsKey()) && Long.valueOf(7778L).equals(x.getAdeskId())));
        assertTrue(saved.stream().anyMatch(x -> "d1".equals(x.getMsKey()) && AdeskLink.ERROR.equals(x.getStatus())));
    }

    @Test
    void operationAlreadyLinkedToAnotherDocumentIsNotAdopted() {
        when(repo.findByKind(AdeskLink.MONEY)).thenReturn(List.of(link(AdeskLink.MONEY, "other", "cashin", 7777L)));
        when(msr.moneyDocs(eq(START), any(), notNull(), any())).thenReturn(List.of(cashin("d1", true)));
        when(ad.transactions(any(), any())).thenReturn(List.of(adTx(7777L, "ms:d1", "")));
        when(ad.createTransactions(anyList())).thenReturn(Map.of("ms:d1", 8888L));
        svc.money(run(false));
        verify(ad).createTransactions(anyList());
    }

    /* ---------------- B2.6: removeTx — faqat «topilmadi» da DELETED ---------------- */

    @Test
    void removalErrorKeepsLinkForRetry() {
        AdeskLink l = link(AdeskLink.MONEY, "d1", "cashin", 7777L);
        when(repo.findByKind(AdeskLink.MONEY)).thenReturn(List.of(l));
        when(msr.moneyDocs(eq(START), any(), notNull(), any())).thenReturn(List.of(cashin("d1", false)));   // MoySklad'da проведение olindi
        doThrow(new AdeskHttp.AdeskException(500, 0, "Внутренняя ошибка сервера", false)).when(ad).removeTransactions(anyCollection());
        svc.money(run(false));
        assertEquals(AdeskLink.ERROR, l.getStatus(), "Adesk'da hali bor — keyingi yurishda qayta uriniladi");
        assertEquals(7777L, l.getAdeskId());
        assertTrue(AdeskSyncService.linked(l));
    }

    @Test
    void removalOfAlreadyMissingOperationClosesLink() {
        AdeskLink l = link(AdeskLink.MONEY, "d1", "cashin", 7777L);
        when(repo.findByKind(AdeskLink.MONEY)).thenReturn(List.of(l));
        when(msr.moneyDocs(eq(START), any(), notNull(), any())).thenReturn(List.of(cashin("d1", false)));
        doThrow(new AdeskHttp.AdeskException(200, 0, "Не удается найти запрашиваемый объект", false)).when(ad).removeTransactions(anyCollection());
        svc.money(run(false));
        assertEquals(AdeskLink.DELETED, l.getStatus());
    }

    /* ---------------- B2.7: ommaviy o'chirishga to'siq ---------------- */

    @Test
    void massMoneyRemovalWaitsForConfirmation() {
        List<AdeskLink> ls = new ArrayList<>();
        for (int i = 1; i <= 30; i++) ls.add(link(AdeskLink.MONEY, "m" + i, "cashin", 7000L + i));
        when(repo.findByKind(AdeskLink.MONEY)).thenReturn(ls);
        when(msr.moneyDocs(eq(START), any(), isNull(), any())).thenReturn(List.of());   // to'liq yurish — hammasi «yo'q»
        AdeskRun r = run(true);
        svc.money(r);
        verify(ad, never()).removeTransactions(anyCollection());
        assertArrayEquals(new int[]{30, 20}, r.massDelete.get(AdeskLink.MONEY), "30 ta, chegara max(20, 1%)");
        assertTrue(ls.stream().allMatch(AdeskSyncService::linked), "bog'lanishlar joyida");
    }

    @Test
    void confirmedMassRemovalProceedsOnce() {
        List<AdeskLink> ls = new ArrayList<>();
        for (int i = 1; i <= 30; i++) ls.add(link(AdeskLink.MONEY, "m" + i, "cashin", 7000L + i));
        when(repo.findByKind(AdeskLink.MONEY)).thenReturn(ls);
        when(msr.moneyDocs(eq(START), any(), isNull(), any())).thenReturn(List.of());
        when(cfg.get(AdeskSyncService.MASS_OK + AdeskLink.MONEY)).thenReturn(Optional.of("30|" + System.currentTimeMillis()));
        AdeskRun r = run(true);
        svc.money(r);
        verify(ad, atLeastOnce()).removeTransactions(anyCollection());
        verify(cfg).set(AdeskSyncService.MASS_OK + AdeskLink.MONEY, "");   // tasdiq bir marta ishlatiladi
        assertTrue(r.massDelete.isEmpty());
    }

    /** Eski tasdiq (bir necha soat oldin) keyingi xato o'qishni ruxsatsiz o'chirishga aylantirmasin. */
    @Test
    void staleApprovalDoesNotAuthorise() {
        List<AdeskLink> ls = new ArrayList<>();
        for (int i = 1; i <= 30; i++) ls.add(link(AdeskLink.MONEY, "m" + i, "cashin", 7000L + i));
        when(repo.findByKind(AdeskLink.MONEY)).thenReturn(ls);
        when(msr.moneyDocs(eq(START), any(), isNull(), any())).thenReturn(List.of());
        when(cfg.get(AdeskSyncService.MASS_OK + AdeskLink.MONEY))
                .thenReturn(Optional.of("30|" + (System.currentTimeMillis() - 3 * 3_600_000L)));
        AdeskRun r = run(true);
        svc.money(r);
        verify(ad, never()).removeTransactions(anyCollection());
        assertNotNull(r.massDelete.get(AdeskLink.MONEY));
    }

    /** To'liq yurish tasdiqni ishlatmasa ham (o'chirish chegaradan oshmadi) — tasdiq tozalanadi, keyinga qolmaydi. */
    @Test
    void unusedApprovalIsClearedByFullRun() {
        List<AdeskLink> ls = new ArrayList<>();
        for (int i = 1; i <= 5; i++) ls.add(link(AdeskLink.MONEY, "m" + i, "cashin", 7000L + i));
        when(repo.findByKind(AdeskLink.MONEY)).thenReturn(ls);
        when(msr.moneyDocs(eq(START), any(), isNull(), any())).thenReturn(List.of());
        when(cfg.get(AdeskSyncService.MASS_OK + AdeskLink.MONEY)).thenReturn(Optional.of("30|" + System.currentTimeMillis()));
        svc.money(run(true));
        verify(cfg).set(AdeskSyncService.MASS_OK + AdeskLink.MONEY, "");
    }

    /** importedId bo'yicha topilgan operatsiya summasi/sanasi/hisobi farq qilsa — bog'lanadi va MoySklad holatiga to'g'rilanadi. */
    @Test
    void adoptedOperationWithDifferentAmountIsCorrected() {
        when(msr.moneyDocs(eq(START), any(), notNull(), any())).thenReturn(List.of(cashin("d1", true)));
        AdTx other = new AdTx(7777L, 1, new BigDecimal("1800000.00"), DAY, 501L, 11L, null, "", false, false, "ms:d1", "", "", null, "Касса", null);
        when(ad.transactions(any(), any())).thenReturn(List.of(other));
        svc.money(run(false));
        verify(ad, never()).createTransactions(anyList());
        verify(ad).updateTransactions(argThat(l -> l.size() == 1 && l.get(0).path("id").asLong() == 7777L
                && "1900000.00".equals(l.get(0).path("amount").asText())));
    }

    @Test
    void massCommitmentRemovalWaitsForConfirmation() {
        List<AdeskLink> ls = new ArrayList<>();
        for (int i = 1; i <= 25; i++) ls.add(link(AdeskLink.COMMIT, "c" + i, "demand", 9000L + i));
        when(repo.findByKind(AdeskLink.COMMIT)).thenReturn(ls);
        when(msr.goodsDocs(anyString(), any(), any(), isNull())).thenReturn(List.of());
        AdeskRun r = run(true);
        svc.commitments(r);
        verify(ad, never()).removeCommitment(anyLong());
        assertNotNull(r.massDelete.get(AdeskLink.COMMIT));
    }

    @Test
    void smallRemovalNeedsNoConfirmation() {
        List<AdeskLink> ls = new ArrayList<>();
        for (int i = 1; i <= 5; i++) ls.add(link(AdeskLink.MONEY, "m" + i, "cashin", 7000L + i));
        when(repo.findByKind(AdeskLink.MONEY)).thenReturn(ls);
        when(msr.moneyDocs(eq(START), any(), isNull(), any())).thenReturn(List.of());
        AdeskRun r = run(true);
        svc.money(r);
        verify(ad).removeTransactions(anyCollection());
        assertTrue(r.massDelete.isEmpty());
    }

    @Test
    void confirmationMessageNamesCountsAndLimit() {
        String t = AdeskRunner.massDeleteText(Map.of(AdeskLink.MONEY, new int[]{30, 20}));
        assertTrue(t.contains("30") && t.contains("20"), t);
    }
}
