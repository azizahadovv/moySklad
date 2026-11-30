package uz.kassa.service.adesk;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import uz.kassa.domain.AdeskLink;
import uz.kassa.repo.AdeskLinkRepo;
import uz.kassa.service.adesk.AdeskClient.AdCommit;
import uz.kassa.service.adesk.AdeskClient.AdTx;
import uz.kassa.service.adesk.AdeskDiffService.Diff;
import uz.kassa.service.adesk.AdeskDiffService.DiffKind;
import uz.kassa.service.adesk.AdeskDiffService.DiffReport;
import uz.kassa.service.adesk.AdeskMsReader.MsGoodsDoc;
import uz.kassa.service.adesk.AdeskMsReader.MsMoneyDoc;
import uz.kassa.service.adesk.MsAuditReader.MsAuditEvent;
import uz.kassa.service.moysklad.MoySkladClient;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Hujjatma-hujjat solishtirish va sabab (2026-11-09 dagi haqiqiy holatlar). */
class AdeskDiffServiceTest {

    static final LocalDate FROM = LocalDate.of(2026, 10, 1), TO = LocalDate.of(2026, 11, 9);
    static final LocalDateTime NOW = LocalDateTime.of(2026, 11, 9, 12, 0);
    static final String ORG = "org-1";

    AdeskConfig cfg;
    AdeskClient ad;
    AdeskMsReader msr;
    AdeskLinkRepo repo;
    MsAuditReader audit;
    AdeskDiffService svc;
    List<MsMoneyDoc> money = new ArrayList<>();
    Map<String, List<MsGoodsDoc>> goods = new HashMap<>();
    List<AdTx> txs = new ArrayList<>();
    List<AdCommit> commits = new ArrayList<>();
    Map<String, List<AdeskLink>> links = new HashMap<>();

    @BeforeEach
    void setUp() {
        cfg = mock(AdeskConfig.class);
        ad = mock(AdeskClient.class);
        msr = mock(AdeskMsReader.class);
        repo = mock(AdeskLinkRepo.class);
        audit = mock(MsAuditReader.class);
        when(cfg.zone()).thenReturn(ZoneId.of("Asia/Tashkent"));
        when(cfg.offAccounts()).thenReturn(Set.of());
        when(msr.currencies()).thenReturn(Map.of());
        when(msr.moneyDocs(any(), any(), isNull(), any())).thenAnswer(inv -> money);
        when(msr.goodsDocsLite(anyString(), any(), any())).thenAnswer(inv -> goods.getOrDefault(inv.<String>getArgument(0), List.of()));
        when(ad.transactions(any(), any())).thenAnswer(inv -> txs);
        when(ad.commitments(any(), any())).thenAnswer(inv -> commits);
        when(repo.findByKind(anyString())).thenAnswer(inv -> links.getOrDefault(inv.<String>getArgument(0), List.of()));
        when(audit.history(anyString(), anyString())).thenReturn(List.of());
        svc = new AdeskDiffService(cfg, ad, msr, repo, audit, mock(MoySkladClient.class));
        svc.now = () -> NOW;
    }

    static MsMoneyDoc md(String id, String entity, String number, LocalDate date, long tiyin, String agentType, String desc) {
        return new MsMoneyDoc(id, entity, number, date, NOW.minusDays(3), tiyin, tiyin, "", 1, ORG, ORG + ":acc-1", "ag-1", agentType,
                "", desc, "", true);
    }

    static AdTx tx(long id, int type, String amount, LocalDate date, long acc, String desc, boolean transfer) {
        return new AdTx(id, type, new BigDecimal(amount), date, acc, null, null, desc, transfer, false, "", "", "", null, "acc " + acc, null);
    }

    AdeskLink link(String kind, String msKey, Long adeskId, String status, String origin, String msType) {
        AdeskLink l = AdeskLink.builder().kind(kind).msKey(msKey).adeskId(adeskId).status(status).origin(origin).msType(msType)
                .name(msKey).build();
        links.computeIfAbsent(kind, k -> new ArrayList<>()).add(l);
        return l;
    }

    Diff only(DiffReport r) {
        assertEquals(1, r.diffs().size(), r.diffs().toString());
        return r.diffs().get(0);
    }

    @Test
    void matchesByLinkThenMarkerThenDescription() {
        LocalDate d = LocalDate.of(2026, 11, 2);
        money.add(md("a", "cashin", "00011", d, 100_00, "counterparty", "tushum"));
        money.add(md("b", "paymentout", "02891", d, 200_00, "organization", "[Adesk #7002] Перемещение"));
        money.add(md("c", "cashout", "00099", d, 300_00, "counterparty", "ijara"));
        link(AdeskLink.MONEY, "a", 7001L, AdeskLink.OK, AdeskLink.FROM_MS, "cashin");
        link(AdeskLink.ACCOUNT, ORG + ":acc-1", 502L, AdeskLink.OK, AdeskLink.FROM_MS, null);
        txs.add(tx(7001, 1, "100.00", d, 502, "boshqa matn", false));
        txs.add(tx(7002, 2, "200.00", d, 502, "", true));
        txs.add(tx(7003, 2, "300.00", d, 502, "ijara · MS Расходный ордер №00099", false));
        DiffReport r = svc.compute(FROM, TO);
        assertEquals(List.of(), r.diffs());
        assertEquals(3, r.matched());
        assertEquals(3, r.msDocs());
    }

    /** Приходный ордер №633: 09.11 10:20 da bobomurod MoySklad'da korzinaga o'tkazgan, Adesk'da 50 000 qolgan. */
    @Test
    void trashedMsDocIsAdeskOnlyWithWhoAndWhen() {
        txs.add(tx(147821715, 1, "50000.00", LocalDate.of(2026, 11, 8), 501, "MS Приходный ордер №633", false));
        link(AdeskLink.MONEY, "4f26", 147821715L, AdeskLink.OK, AdeskLink.FROM_MS, "cashin");
        link(AdeskLink.ACCOUNT, ORG + ":CASH", 501L, AdeskLink.OK, AdeskLink.FROM_MS, null);
        when(msr.moneyDoc("cashin", "4f26")).thenReturn(Optional.of(new MsMoneyDoc("4f26", "cashin", "633", LocalDate.of(2026, 11, 8),
                NOW, 50_000_00, 50_000_00, "", 1, ORG, ORG + ":CASH", "ag", "counterparty", "", "", "", false)));
        when(audit.history("cashin", "4f26")).thenReturn(List.of(
                new MsAuditEvent(LocalDateTime.of(2026, 11, 9, 10, 20, 40), "bobomurod@newstarbukhara", "app", "puttorecyclebin", "")));
        Diff x = only(svc.compute(FROM, TO));
        assertEquals(DiffKind.ADESK_ONLY, x.kind());
        assertEquals("remove_adesk_record", x.fixAction());
        assertEquals(List.of(147821715L), x.adeskIds());
        assertTrue(x.evidence().contains("bobomurod") && x.evidence().contains("09.11.2026 10:20"), x.evidence());
        assertEquals(147821715L, x.fixTarget().path("transactions").get(0).asLong());
    }

    /** 02974: Adesk'da o'chirilgan perevod MoySklad'da korzinadan tiklangan — Adesk'da qayta yaratiladi. */
    @Test
    void restoredAdOriginTransferIsMsOnlyWithResync() {
        money.add(md("mo", "paymentout", "02974", LocalDate.of(2026, 11, 6), 32_000_000_00L, "organization", "[Adesk #147759469] Перемещение"));
        link(AdeskLink.MONEY, "mo", 147759469L, AdeskLink.DELETED, AdeskLink.FROM_AD, "paymentout");
        link(AdeskLink.ACCOUNT, ORG + ":acc-1", 502L, AdeskLink.OK, AdeskLink.FROM_MS, null);
        Diff x = only(svc.compute(FROM, TO));
        assertEquals(DiffKind.MS_ONLY, x.kind());
        assertEquals("resync", x.fixAction());
        assertTrue(x.cause().contains("Adesk'da o'chirilgan"), x.cause());
        assertEquals("mo", x.fixTarget().path("docs").get(0).path("id").asText());
        assertEquals("paymentout", x.fixTarget().path("docs").get(0).path("entity").asText());
    }

    /** 02639: Adesk'da kiritilgan perevod sanasi MoySklad'da qo'lda 07.10 → 06.10 qilingan (15.10, jaxongir). */
    @Test
    void adOriginDateEditedInMsIsAlign() {
        money.add(md("m1", "paymentout", "02639", LocalDate.of(2026, 10, 6), 15_000_000_00L, "organization", "[Adesk #143916286] Перемещение"));
        link(AdeskLink.MONEY, "m1", 143916286L, AdeskLink.OK, AdeskLink.FROM_AD, "paymentout");
        txs.add(tx(143916286, 2, "15000000.00", LocalDate.of(2026, 10, 7), 502, "", true));
        when(audit.history("paymentout", "m1")).thenReturn(List.of(new MsAuditEvent(LocalDateTime.of(2026, 10, 15, 21, 18), "jaxongir@newstarbukhara",
                "app", "update", "{\"moment\":{\"oldValue\":\"2026-10-07T10:00\",\"newValue\":\"2026-10-06T10:00\"}}")));
        Diff x = only(svc.compute(FROM, TO));
        assertEquals(DiffKind.AMOUNT_OR_DATE, x.kind());
        assertEquals("align", x.fixAction());
        assertEquals(LocalDate.of(2026, 10, 7), x.adDate());
        assertTrue(x.evidence().contains("jaxongir") && x.evidence().contains("15.10.2026"), x.evidence());
        assertEquals("adesk_to_ms", x.fixTarget().path("direction").asText());
    }

    /** 27.10: Adesk'da «5344 NBU» hisobidan 10 000 perevod — hisob MoySklad'ga bog'lanmagan. */
    @Test
    void manualTransferOnUnlinkedAccountIsLinkAccount() {
        link(AdeskLink.ACCOUNT, ORG + ":CASH", 501L, AdeskLink.OK, AdeskLink.FROM_MS, null);
        AdTx out = new AdTx(146393960, 2, new BigDecimal("10000.00"), LocalDate.of(2026, 10, 27), 316082L, null, null, "", true, false, "",
                "", "", null, "5344 NBU", 146393961L);
        AdTx in = new AdTx(146393961, 1, new BigDecimal("10000.00"), LocalDate.of(2026, 10, 27), 501L, null, null, "", true, false, "",
                "", "", null, "Касса · 001 NSB", 146393960L);
        txs.add(out);
        txs.add(in);
        DiffReport r = svc.compute(FROM, TO);
        assertEquals(1, r.diffs().size(), "perevod — bitta farq (ikkala legi bilan)");
        Diff x = r.diffs().get(0);
        assertEquals(DiffKind.ADESK_ONLY, x.kind());
        assertEquals("link_account", x.fixAction());
        assertTrue(x.cause().contains("5344 NBU"), x.cause());
        assertEquals(Set.of(146393960L, 146393961L), new HashSet<>(x.adeskIds()));
        assertEquals(316082L, x.fixTarget().path("adeskAccountId").asLong());
    }

    @Test
    void zeroSumDocsAreCountedNotDiffs() {
        goods.put("demand", List.of(new MsGoodsDoc("g0", "demand", "16868", LocalDate.of(2026, 11, 7), 0, ORG, "cp", "counterparty", "", true, List.of())));
        DiffReport r = svc.compute(FROM, TO);
        assertEquals(List.of(), r.diffs());
        assertEquals(1, r.notTransferredByRule().get("0 so'm"));
    }

    @Test
    void freshDocIsWait() {
        money.add(new MsMoneyDoc("f1", "cashout", "02711", LocalDate.of(2026, 11, 9), NOW.minusMinutes(5), 1_000_000_00L, 1_000_000_00L, "", 1,
                ORG, ORG + ":CASH", "ag", "counterparty", "", "yetkazish", "", true));
        link(AdeskLink.ACCOUNT, ORG + ":CASH", 501L, AdeskLink.OK, AdeskLink.FROM_MS, null);
        Diff x = only(svc.compute(FROM, TO));
        assertEquals(DiffKind.MS_ONLY, x.kind());
        assertEquals("wait", x.fixAction());
    }

    @Test
    void duplicateKeepsLinkedRemovesExtra() {
        LocalDate d = LocalDate.of(2026, 10, 15);
        goods.put("demand", List.of(new MsGoodsDoc("g1", "demand", "15444", d, 422_794_915_00L, ORG, "cp", "counterparty", "", true, List.of())));
        link(AdeskLink.COMMIT, "g1", 9001L, AdeskLink.OK, AdeskLink.FROM_MS, "demand");
        commits.add(new AdCommit(9001, 2, new BigDecimal("422794915.00"), d, 1L, "MS Отгрузка №15444 · Карз", true, 5L));
        commits.add(new AdCommit(9002, 2, new BigDecimal("422794915.00"), d, 1L, "MS Отгрузка №15444 · Карз", true, 5L));
        commits.add(new AdCommit(9003, 1, new BigDecimal("10.00"), d, 1L, "На основании операции", false, null));
        Diff x = only(svc.compute(FROM, TO));
        assertEquals(DiffKind.DUPLICATE, x.kind());
        assertEquals("remove_adesk_record", x.fixAction());
        assertEquals(9002L, x.fixTarget().path("commitments").get(0).asLong());
        assertEquals(1, x.fixTarget().path("commitments").size());
    }

    @Test
    void largeRefreshReturnsCachedWithAge() throws Exception {
        LocalDate from = LocalDate.of(2026, 9, 1);
        java.util.concurrent.CountDownLatch gate = new java.util.concurrent.CountDownLatch(1);
        when(ad.transactions(from, TO)).thenAnswer(inv -> { gate.await(); return txs; });
        svc.waitMs = 50;
        DiffReport first = svc.cachedOrRefresh(from, TO, false);
        assertTrue(first.preparing(), "hisob uzoq — HTTP so'rov kutib qolmaydi");
        DiffReport again = svc.cachedOrRefresh(from, TO, true);
        assertTrue(again.preparing());
        gate.countDown();
        svc.awaitBackground();
        DiffReport second = svc.cachedOrRefresh(from, TO, false);
        assertFalse(second.preparing());
        assertNotNull(second.builtAt());
        verify(ad, times(1)).transactions(from, TO);   // qayta so'rov ikkinchi parallel hisobni boshlamaydi
    }

    /** I7: 🚫 uzilgan hisobdagi hujjat farq emas (sinxron uni ataylab yubormaydi). */
    @Test
    void offAccountDocsAreNotDiffs() {
        when(cfg.offAccounts()).thenReturn(Set.of(ORG + ":acc-1"));
        money.add(md("a", "cashin", "00011", LocalDate.of(2026, 11, 2), 100_00, "counterparty", "tushum"));
        DiffReport r = svc.compute(FROM, TO);
        assertEquals(List.of(), r.diffs());
        assertEquals(1, r.notTransferredByRule().get("hisob uzilgan"));
    }

    /** I1: MoySklad o'qilmasa «o'chirilgan» deyilmaydi va o'chirish taklif qilinmaydi. */
    @Test
    void unreadableMsIsNotReportedAsDeleted() {
        txs.add(tx(147821715, 1, "50000.00", LocalDate.of(2026, 11, 8), 501, "MS Приходный ордер №633", false));
        link(AdeskLink.MONEY, "4f26", 147821715L, AdeskLink.OK, AdeskLink.FROM_MS, "cashin");
        when(msr.moneyDoc("cashin", "4f26")).thenThrow(new IllegalStateException("MoySklad ruxsat bermadi"));
        Diff x = only(svc.compute(FROM, TO));
        assertEquals("manual", x.fixAction());
        assertTrue(x.cause().contains("o'qilmadi"), x.cause());
    }

    /** I6: ko'p ortiqcha yozuv bo'lsa ham MoySklad'ga so'rovlar soni cheklangan. */
    @Test
    void adeskOnlyLookupsAreCapped() {
        for (int i = 0; i < 45; i++) {
            txs.add(tx(9000 + i, 1, "10.00", LocalDate.of(2026, 11, 8), 501, "MS Приходный ордер №" + (800 + i), false));
            link(AdeskLink.MONEY, "k" + i, 9000L + i, AdeskLink.OK, AdeskLink.FROM_MS, "cashin");
        }
        when(msr.moneyDoc(eq("cashin"), anyString())).thenReturn(Optional.empty());
        DiffReport r = svc.compute(FROM, TO);
        assertEquals(45, r.diffs().size());
        verify(msr, atMost(30)).moneyDoc(eq("cashin"), anyString());
        assertTrue(r.diffs().get(44).cause().contains("tekshirilmadi"), r.diffs().get(44).cause());
        assertEquals("manual", r.diffs().get(44).fixAction());
    }

    /** B7: adesk.retail yoqiq — chakana savdo ham solishtiriladi (Adesk'da yo'q bo'lsa «MoySklad'da bor»). O'chiq — o'qilmaydi. */
    @Test
    void retailDocumentsAreComparedOnlyWhenRetailIsOn() {
        goods.put("retaildemand", List.of(new MsGoodsDoc("rd-1", "retaildemand", "00001", LocalDate.of(2026, 11, 2), 50_000_00L, ORG, "cp-x",
                "counterparty", "", true, List.of())));
        assertEquals(List.of(), svc.compute(FROM, TO).diffs(), "o'chiq — chakana o'qilmaydi");
        verify(msr, never()).goodsDocsLite(eq("retaildemand"), any(), any());
        when(cfg.retail()).thenReturn(true);
        Diff x = only(svc.compute(FROM, TO));
        assertEquals(DiffKind.MS_ONLY, x.kind());
        assertEquals("retaildemand", x.entity());
    }

    /** «Розница» huquqi yo'q (403) — farqlar hisoboti yiqilmaydi, qolgan hujjatlar solishtiriladi. */
    @Test
    void forbiddenRetailIsSkippedInDiff() {
        when(cfg.retail()).thenReturn(true);
        when(msr.goodsDocsLite(eq("retaildemand"), any(), any())).thenThrow(new uz.kassa.service.moysklad.MsAuthException(403, "https://ms/entity/retaildemand"));
        DiffReport r = svc.compute(FROM, TO);
        assertEquals(List.of(), r.diffs());
        assertTrue(r.notTransferredByRule().keySet().stream().anyMatch(k -> k.contains("403")), r.notTransferredByRule().toString());
    }

    /** Qaytarish manfiy otgruzka bo'lib yozilgan — summa moduli bo'yicha teng, farq emas. */
    @Test
    void negativeReturnShipmentMatchesTheReturn() {
        goods.put("salesreturn", List.of(new MsGoodsDoc("sr-1", "salesreturn", "00007", LocalDate.of(2026, 11, 2), 500_00L, ORG, "cp-1",
                "counterparty", "", true, List.of())));
        link(AdeskLink.COMMIT, "sr-1", 4200L, AdeskLink.OK, AdeskLink.FROM_MS, "salesreturn");
        commits.add(new AdCommit(4200, 2, new BigDecimal("-500.00"), LocalDate.of(2026, 11, 2), 900L, "MS Возврат покупателя №00007", true, 967986L));
        assertEquals(List.of(), svc.compute(FROM, TO).diffs());
    }
}
