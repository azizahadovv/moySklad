package uz.kassa.service.adesk;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import uz.kassa.domain.AdeskLink;
import uz.kassa.repo.AdeskLinkRepo;
import uz.kassa.service.adesk.AdeskClient.*;
import uz.kassa.service.adesk.AdeskHttp.AdeskException;
import uz.kassa.service.adesk.AdeskMsReader.*;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** 🟰 Tenglik: qarshi tomoni yo'q yozuvga foyda tomoni shu sanada, bir marta yoziladi; qo'lda yozilgan davrga tegilmaydi. */
class AdeskLevelServiceTest {

    static final LocalDate START = LocalDate.of(2026, 9, 1), FROM = LocalDate.of(2026, 12, 27), DAY = LocalDate.of(2026, 12, 28);
    AdeskConfig cfg = mock(AdeskConfig.class);
    AdeskClient ad = mock(AdeskClient.class);
    AdeskMsReader msr = mock(AdeskMsReader.class);
    AdeskLinkRepo repo = mock(AdeskLinkRepo.class);
    AdeskSyncService sync = mock(AdeskSyncService.class);
    AdeskLevelService svc = new AdeskLevelService(cfg, ad, msr, repo, sync);
    Map<String, Map<String, AdeskLink>> db = new HashMap<>();
    Map<String, List<MsGoodsDoc>> docs = new HashMap<>();
    List<Map<String, String>> sent = new ArrayList<>();

    @BeforeEach
    void setUp() {
        when(cfg.start()).thenReturn(START);
        when(cfg.levelFrom()).thenReturn(FROM);
        when(cfg.effectiveEnd()).thenReturn(LocalDate.of(2026, 12, 31));
        when(cfg.today()).thenReturn(DAY);
        when(cfg.level()).thenReturn(true);
        when(cfg.levelRound()).thenReturn(true);
        when(cfg.levelProduct()).thenReturn("Kurs farqi");
        when(sync.links(any(), anyString())).thenAnswer(i -> links(i.getArgument(1)));
        when(repo.findByKind(anyString())).thenAnswer(i -> new ArrayList<>(links(i.getArgument(0)).values()));
        when(repo.findByKindAndMsKey(anyString(), anyString())).thenAnswer(i -> Optional.ofNullable(links(i.getArgument(0)).get(i.<String>getArgument(1))));
        when(repo.save(any())).thenAnswer(i -> i.getArgument(0));
        when(sync.resolveProject(any())).thenReturn(77L);
        when(msr.orgs()).thenReturn(List.of(new MsOrg("o", "001 Firma", "", "", "001 Firma")));
        when(msr.goodsDocs(anyString(), any(), any(), any())).thenAnswer(i -> docs.getOrDefault(i.<String>getArgument(0), List.of()).stream()
                .filter(d -> !d.date().isBefore(i.getArgument(1))).toList());
        when(ad.products()).thenReturn(List.of(new AdProduct(8L, "Kurs farqi", "", 1), new AdProduct(9L, "Kurs farqi", "", 2)));
        when(ad.createExpense(any())).thenAnswer(i -> { sent.add(i.getArgument(0)); return 700L + sent.size(); });
        put(AdeskLink.ORG, "o", 5L, null, null);
    }

    Map<String, AdeskLink> links(String kind) { return db.computeIfAbsent(kind, k -> new LinkedHashMap<>()); }

    AdeskLink put(String kind, String key, long id, LocalDate date, Long tiyin) {
        AdeskLink l = AdeskLink.builder().kind(kind).msKey(key).adeskId(id).name(key).docDate(date).sumTiyin(tiyin).status(AdeskLink.OK)
                .msCat(date != null && !date.isBefore(START) && !AdeskLink.COMMIT.equals(kind) ? AdeskLevelService.OWN : null).build();
        links(kind).put(key, l);
        return l;
    }

    static AdeskRun run(boolean full) {
        AdeskRun r = new AdeskRun(full, LocalDateTime.now(), new AtomicBoolean());
        r.orgs = List.of(new MsOrg("o", "001 Firma", "", "", "001 Firma"));
        r.orgLe.put("o", 5L);
        return r;
    }

    void goods(String entity, String id, LocalDate date, long sum, MsPos... pos) {
        docs.computeIfAbsent(entity, k -> new ArrayList<>()).add(new MsGoodsDoc(id, entity, id, date, sum, "o", "ctr", "counterparty", "", true, List.of(pos), "", "", 1, sum));
        put(AdeskLink.COMMIT, id, 100L + links(AdeskLink.COMMIT).size(), date, sum);
    }

    static MsPos pos(String id, double q, long price) { return new MsPos(id, "product", q, price); }

    static String price(Map<String, String> p) { return p.get("products"); }

    @Test
    void stockIncomeRaisesProfitAndDebtFollowsItsSign() {
        put(AdeskLink.STOCK, "back:E1", 1L, DAY, 1_000_00L);
        put(AdeskLink.STOCK, "enter:E1", 2L, DAY, 1_000_00L);
        put(AdeskLink.DEBT, "adj:K1", 3L, DAY, -200_00L);   // «out»: bizga qarz oshdi → foyda oshadi
        put(AdeskLink.DEBT, "adj:K2", 4L, DAY, 300_50L);    // «in»: biz qarzdormiz → foyda kamayadi
        put(AdeskLink.DEBT, "open:a", 5L, START.minusDays(1), 9_00L);
        svc.afterSync(run(false));
        assertEquals(List.of("-1000.00", "-200.00", "300.50"), sent.stream().map(p -> price(p).replaceAll(".*\"price\":\"([^\"]+)\".*", "$1")).toList());
        for (var p : sent) {
            assertEquals(DAY.toString(), p.get("date"));
            assertEquals("77", p.get("project"));
            assertEquals("5", p.get("legal_entity"));
            assertTrue(price(p).contains("\"product_id\":9"), "shu nomli tovar emas, xizmat");
        }
        svc.afterSync(run(false));
        assertEquals(3, sent.size(), "ikkinchi yurishda nusxa yo'q");
    }

    @Test
    void oldRecordsBeforeStartAreNotPaired() {
        put(AdeskLink.STOCK, "back:E1", 1L, START.minusDays(1), 1_000_00L);
        put(AdeskLink.DEBT, "adj:K1", 3L, START.minusDays(1), -200_00L);
        put(AdeskLink.STOCK, "back:E2", 2L, DAY, 1_000_00L).setMsCat(null);   // eski build sanasi — belgisiz, tegilmaydi
        svc.afterSync(run(false));
        verify(ad, never()).createExpense(any());
    }

    @Test
    void changedAndRemovedSourcesAreFollowedEvenWhenSwitchedOff() {
        AdeskLink src = put(AdeskLink.STOCK, "back:E1", 1L, DAY, 1_000_00L);
        svc.afterSync(run(false));
        when(cfg.level()).thenReturn(false);
        src.setSumTiyin(2_000_00L);
        svc.afterSync(run(true));
        verify(ad).updateExpense(eq(701L), argThat(p -> price(p).contains("-2000.00")));
        src.setStatus(AdeskLink.ERROR);                       // Adesk'dagi summa noma'lum
        svc.afterSync(run(false));
        verify(ad, never()).removeExpense(anyLong());
        src.setStatus(AdeskLink.DELETED);
        svc.afterSync(run(false));
        verify(ad).removeExpense(701L);
        svc.afterSync(run(false));
        verify(ad, times(1)).removeExpense(anyLong());
    }

    @Test
    void offByDefaultWritesNothing() {
        when(cfg.level()).thenReturn(false);
        put(AdeskLink.STOCK, "back:E1", 1L, DAY, 1_000_00L);
        goods("supply", "S1", DAY, 100_03L, pos("a", 1, 100_00L));
        svc.afterSync(run(true));
        verifyNoInteractions(ad);
    }

    @Test
    void roundingIsOneRecordPerMonthOnlyAfterTheBoundary() {
        goods("supply", "S0", FROM.minusDays(1), 500_00L, pos("a", 1, 400_00L));   // qo'lda yozilgan davr
        goods("supply", "S1", DAY, 100_03L, pos("a", 1, 50_00L), pos("a", 1, 50_00L));
        goods("demand", "D1", DAY, 99_99L, pos("a", 2, 50_00L));
        goods("demand", "D2", DAY, 0, pos("a", 1, 0));
        svc.afterSync(run(false));
        assertTrue(sent.isEmpty(), "qisqa yurishda hisoblanmaydi");
        svc.afterSync(run(true));
        assertEquals(1, sent.size());
        assertEquals(FROM.toString(), sent.get(0).get("date"));
        assertTrue(price(sent.get(0)).contains("\"price\":\"0.04\""), price(sent.get(0)));
        goods("demand", "D3", DAY, 100_04L, pos("a", 1, 100_00L));   // farq nolga tushdi
        svc.afterSync(run(true));
        verify(ad).removeExpense(701L);
        assertEquals(10_000L, svc.plan().rounding().get(YearMonth.of(2026, 12)), "reja davr boshidan: 100 so'm + 0");
    }

    @Test
    void unsentDocumentsAreNotCounted() {
        goods("supply", "S1", DAY, 100_03L, pos("a", 1, 100_00L));
        links(AdeskLink.COMMIT).get("S1").setStatus(AdeskLink.ERROR);
        svc.afterSync(run(true));
        assertTrue(sent.isEmpty());
    }

    @Test
    void supplierReturnAtAnotherPriceIsReportedOnceAndNeverWritten() {
        goods("supply", "S0", DAY.minusDays(40), 90_00L, pos("a", 1, 90_00L));
        goods("supply", "S1", DAY.minusDays(5), 200_00L, pos("a", 2, 100_00L));
        goods("purchasereturn", "R1", DAY, 70_00L, pos("a", 1, 70_00L));
        goods("purchasereturn", "R2", DAY, 100_00L, pos("a", 1, 100_00L));
        goods("purchasereturn", "R3", DAY, 10_00L, pos("eski", 1, 10_00L));
        AdeskRun r = run(true);
        svc.afterSync(r);
        assertEquals(2, r.levelWarnings.size(), r.levelWarnings.toString());
        assertTrue(r.levelWarnings.get(0).contains("№R1") && r.levelWarnings.get(0).contains("30"), r.levelWarnings.get(0));
        assertTrue(r.levelWarnings.get(1).contains("№R3"));
        assertTrue(sent.isEmpty());
        r = run(true);
        svc.afterSync(r);
        assertTrue(r.levelWarnings.isEmpty());
        assertArrayEquals(new int[]{0, 0}, svc.counts());
    }

    static AdTx pay(long id, long cat, String name, Long ctr, Boolean commitment) {
        return new AdTx(id, 2, new BigDecimal("50"), DAY, 1L, cat, ctr, "", false, false, "", name, "", null, "", null, commitment, null);
    }

    @Test
    void paymentOutsideProfitIsReported() {
        when(ad.categoryKinds()).thenReturn(Map.of(1L, 1, 2L, 2));
        when(ad.transactions(any(), any())).thenReturn(List.of(pay(1, 1, "Аренда", null, null), pay(2, 2, "Ремонт", null, null),
                pay(3, 2, "Ремонт", 7L, true), pay(4, 1, "Перемещение", null, null), pay(5, 3, "Кредит", 7L, false)));
        AdeskRun r = run(true);
        svc.afterSync(r);
        assertEquals(2, r.levelWarnings.size(), r.levelWarnings.toString());
        assertTrue(r.levelWarnings.get(0).startsWith("«Ремонт»"));
        assertTrue(r.levelWarnings.get(1).startsWith("«Кредит»"));
        assertTrue(AdeskRunner.levelText(List.of("«A <b>»")).contains("&lt;b&gt;"));
    }

    static com.fasterxml.jackson.databind.JsonNode json(String t) {
        try { return new com.fasterxml.jackson.databind.ObjectMapper().readTree(t); } catch (Exception e) { throw new IllegalStateException(e); }
    }

    @Test
    void rejectedNegativeTrialKeepsItOff() {
        doThrow(new AdeskException(400, 0, "price", false)).when(ad).createExpenseNode(any());
        assertThrows(IllegalStateException.class, () -> svc.trial(run(true)));
        assertEquals(0, svc.trialState());
    }

    /** Adesk formasi minusni tashlab saqlaydi — API ham shunday qilsa, yozuv olinadi va yoqib bo'lmaydi. */
    @Test
    void trialStoredWithoutTheMinusIsTakenBackAndDoesNotCount() {
        when(ad.createExpenseNode(any())).thenReturn(json("{\"id\":801,\"products\":[{\"price\":\"1.00\",\"quantity\":1}]}"));
        assertThrows(IllegalStateException.class, () -> svc.trial(run(true)));
        verify(ad).removeExpense(801L);
        assertEquals(0, svc.trialState());
    }

    @Test
    void trialIsWrittenOnceAndTakenBack() {
        when(ad.createExpenseNode(any())).thenReturn(json("{\"id\":801,\"products\":[{\"price\":\"-1.00\",\"quantity\":1}]}"));
        assertEquals(true, svc.trial(run(true)));
        verify(ad).createExpenseNode(argThat(p -> price(p).contains("\"price\":\"-1.00\"")));
        assertEquals(1, svc.trialState());
        assertNull(svc.trial(run(true)));
        svc.afterSync(run(true));
        verify(ad, never()).removeExpense(anyLong());
        assertTrue(svc.removeTrial(run(true)));
        assertEquals(2, svc.trialState());
        assertNull(AdeskLevelService.minusKept(json("{\"id\":1}")));
    }

    /** Hujjat o'tib, jufti yiqilsa — SuperAdmin'ga aytiladi, lekin har yurishda emas. */
    @Test
    void failedPairIsReportedOnce() {
        put(AdeskLink.STOCK, "back:E1", 1L, DAY, 1_000_00L);
        when(ad.products()).thenReturn(List.of());                 // xizmat nomi o'zgartirilgan
        AdeskRun r = run(false);
        svc.afterSync(r);
        assertEquals(1, r.levelWarnings.size());
        assertTrue(r.levelWarnings.get(0).contains("Kurs farqi"));
        r = run(false);
        svc.afterSync(r);
        assertTrue(r.levelWarnings.isEmpty());
        when(ad.products()).thenReturn(List.of(new AdProduct(9L, "Kurs farqi", "", 2)));
        svc.afterSync(run(false));
        assertEquals(1, sent.size(), "sababi yo'qolgach o'zi yoziladi");
    }

    @Test
    void roundingHasItsOwnSwitch() {
        when(cfg.levelRound()).thenReturn(false);
        goods("supply", "S1", DAY, 100_03L, pos("a", 1, 100_00L));
        goods("purchasereturn", "R1", DAY, 100_02L, pos("a", 1, 100_00L));
        svc.afterSync(run(true));
        assertTrue(sent.isEmpty());
        assertEquals(1L, svc.plan().rounding().get(YearMonth.of(2026, 12)), "3 − 2 tiyin");
    }

    @Test
    void buttonJobsArePairedAtOnce() {
        AdeskLink s = put(AdeskLink.STOCK, "back:E1", 1L, DAY, 1_000_00L);
        svc.follow(run(false));
        assertTrue(sent.isEmpty(), "bu ishda ombor yozuvlariga tegilmagan");
        AdeskRun r = run(false);
        r.putLinks(AdeskLink.STOCK, links(AdeskLink.STOCK));
        svc.follow(r);
        assertEquals(1, sent.size());
        s.setStatus(AdeskLink.DELETED);
        svc.follow(r);
        verify(ad).removeExpense(701L);
    }

    /** Javob kelmagan yozuv o'zi takrorlanmaydi: nusxa bo'lishi mumkin. */
    @Test
    void lostAnswerIsNotRepeated() {
        put(AdeskLink.STOCK, "back:E1", 1L, DAY, 1_000_00L);
        doThrow(new AdeskException(0, 0, "tarmoq", false)).when(ad).createExpense(any());
        svc.afterSync(run(false));
        svc.afterSync(run(false));
        verify(ad, times(1)).createExpense(any());
        assertEquals(1, svc.counts()[1]);
    }
}
