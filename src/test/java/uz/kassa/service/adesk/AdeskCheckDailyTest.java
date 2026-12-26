package uz.kassa.service.adesk;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import uz.kassa.domain.AdeskLink;
import uz.kassa.repo.AdeskLinkRepo;
import uz.kassa.service.adesk.AdeskClient.AdAccount;
import uz.kassa.service.adesk.AdeskClient.AdTx;
import uz.kassa.service.adesk.AdeskMsReader.MsMoneyDoc;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * B8 (E11, E13): kunlik solishtiruv — kunma-kun kirim/chiqim (faqat farqli kunlar, № bilan, «сана силжиган»), statyalar bo'yicha
 * oy jamlari; xodim xatolari ro'yxati (Result.issues). Hammasi teng bo'lsa — «✅ Интеграция тўғри».
 */
class AdeskCheckDailyTest {

    static final String ORG = "org-1", CASH = ORG + ":CASH";
    static final LocalDate FROM = LocalDate.of(2026, 9, 1);

    AdeskConfig cfg;
    AdeskClient ad;
    AdeskMsReader msr;
    AdeskLinkRepo repo;
    AdeskCheckService svc;
    List<MsMoneyDoc> docs;
    List<AdTx> txs, before;
    List<AdAccount> accounts;
    Map<String, List<AdeskLink>> links;

    @BeforeEach
    void setUp() {
        cfg = mock(AdeskConfig.class);
        ad = mock(AdeskClient.class);
        msr = mock(AdeskMsReader.class);
        repo = mock(AdeskLinkRepo.class);
        when(cfg.start()).thenReturn(FROM);
        when(cfg.effectiveEnd()).thenReturn(LocalDate.of(2026, 11, 29));
        when(cfg.today()).thenReturn(LocalDate.of(2026, 11, 29));
        when(cfg.zone()).thenReturn(ZoneId.of("Asia/Tashkent"));
        when(cfg.catIncome()).thenReturn("Выручка");
        when(cfg.catTransfer()).thenReturn("Перемещение");
        when(cfg.catAdjust()).thenReturn("Корректировка остатков");
        docs = new ArrayList<>();
        txs = new ArrayList<>();
        before = new ArrayList<>();
        accounts = new ArrayList<>(List.of(new AdAccount(501, "Касса · 001 NSB", "cash", 1L, BigDecimal.ZERO, BigDecimal.ZERO, FROM, "open", "UZS")));
        links = new HashMap<>();
        link(AdeskLink.ACCOUNT, CASH, 501L, AdeskLink.FROM_MS, null);
        when(msr.moneySnapshot(any(), any(), any())).thenAnswer(inv -> new AdeskMsReader.MoneySnap(Map.of(), docs, true));
        when(msr.expenseItems()).thenReturn(Map.of("ei-zp", "Зарплата", "ei-tr", "Перемещение"));
        when(msr.orgs()).thenReturn(List.of(new AdeskMsReader.MsOrg(ORG, "001 NSB", "", "", "001 NSB")));
        when(msr.accounts(any())).thenReturn(List.of(new AdeskMsReader.MsAccount(CASH, ORG, null, "Касса", "", "", true, false)));
        when(ad.bankAccounts()).thenAnswer(inv -> accounts);
        when(ad.transactions(any(), any())).thenAnswer(inv -> ((LocalDate) inv.getArgument(1)).isBefore(FROM) ? before : txs);
        when(repo.findByKind(anyString())).thenAnswer(inv -> links.getOrDefault(inv.<String>getArgument(0), List.of()));
        svc = new AdeskCheckService(cfg, ad, msr, repo);
    }

    void link(String kind, String msKey, Long adeskId, String origin, String msType) {
        links.computeIfAbsent(kind, k -> new ArrayList<>()).add(AdeskLink.builder().kind(kind).msKey(msKey).adeskId(adeskId)
                .status(AdeskLink.OK).origin(origin).msType(msType).name(msKey).build());
    }

    MsMoneyDoc doc(String id, String entity, String number, LocalDate date, long tiyin, String agentType, String agentId, String expense) {
        MsMoneyDoc d = new MsMoneyDoc(id, entity, number, date, date.atTime(10, 0), tiyin, tiyin, "", 1, ORG, CASH, agentId, agentType,
                expense, "", "", true);
        docs.add(d);
        return d;
    }

    AdTx tx(long id, int type, long tiyin, LocalDate date, long acc, Long contractor) {
        AdTx t = new AdTx(id, type, BigDecimal.valueOf(tiyin, 2), date, acc, null, contractor, "", false, false, "", "", "", null, "acc");
        txs.add(t);
        return t;
    }

    @Test
    void allEqualSaysIntegrationIsCorrect() {
        doc("d1", "cashin", "0001", LocalDate.of(2026, 10, 1), 100_000_00, "counterparty", "cp-1", "");
        link(AdeskLink.MONEY, "d1", 9001L, AdeskLink.FROM_MS, "cashin");
        tx(9001, 1, 100_000_00, LocalDate.of(2026, 10, 1), 501, null);
        AdeskCheckService.Result res = svc.check();
        assertTrue(res.equal(), res.html());
        assertTrue(res.html().contains("✅ <b>Интеграция тўғри"), res.html());
        assertFalse(res.html().contains("Кунма-кун фарқ"), res.html());
    }

    /** E5: MoySklad'da 02.10, Adesk'da 03.10 — davr jami teng, lekin ikki kun farqli va «сана силжиган». */
    @Test
    void shiftedDayIsShownWithDocumentNumber() {
        // qoldiq minusga tushmasin — bu test kunma-kun farq haqida (manfiy kunlar qatori ham sana ko'rsatadi)
        accounts.set(0, new AdAccount(501, "Касса · 001 NSB", "cash", 1L, BigDecimal.ZERO, BigDecimal.valueOf(1_000_000_00, 2), FROM, "open", "UZS"));
        doc("d2", "cashout", "0002", LocalDate.of(2026, 10, 2), 50_000_00, "counterparty", "cp-1", "ei-zp");
        link(AdeskLink.MONEY, "d2", 9002L, AdeskLink.FROM_MS, "cashout");
        tx(9002, 2, 50_000_00, LocalDate.of(2026, 10, 3), 501, null);
        doc("d3", "cashout", "0003", LocalDate.of(2026, 10, 5), 30_000_00, "counterparty", "cp-1", "ei-zp");
        link(AdeskLink.MONEY, "d3", 9003L, AdeskLink.FROM_MS, "cashout");
        tx(9003, 2, 30_000_00, LocalDate.of(2026, 10, 5), 501, null);
        String h = svc.check().html();
        assertTrue(h.contains("Кунма-кун фарқ: 2 кун"), h);
        assertTrue(h.contains("02.10") && h.contains("03.10") && h.contains("№0002"), h);
        assertTrue(h.contains("сана силжиган"), h);
        assertFalse(h.contains("05.10"), "тенг кун кўрсатилмайди: " + h);
    }

    /** Oy jamlari: oktabr va noyabr alohida — davr jami teng bo'lsa ham farq ko'rinadi. */
    @Test
    void monthlyStatyaTotalsAreCompared() {
        doc("d4", "cashout", "0004", LocalDate.of(2026, 10, 31), 1_000_00, "counterparty", "cp-1", "ei-zp");
        link(AdeskLink.MONEY, "d4", 9004L, AdeskLink.FROM_MS, "cashout");
        links.get(AdeskLink.MONEY).get(0).setMsCat("ei-zp");   // B5.3: Adesk tomoni bog'lanishdagi MoySklad statyasi bo'yicha
        tx(9004, 2, 1_000_00, LocalDate.of(2026, 11, 1), 501, null);
        String h = svc.check().html();
        assertTrue(h.contains("10.2026 · Чиқим · Зарплата") && h.contains("11.2026 · Чиқим · Зарплата"), h);
    }

    @Test
    void verdictIsConsistentWithUnpairedTransfers() {
        doc("d5", "cashout", "0005", LocalDate.of(2026, 10, 7), 10_000_00, "organization", "org-2", "ei-tr");
        link(AdeskLink.MONEY, "d5", 9005L, AdeskLink.FROM_MS, "cashout");
        links.get(AdeskLink.MONEY).get(0).setMsCat("ei-tr");   // statya va kun teng — farq faqat juftsiz perevodda
        tx(9005, 2, 10_000_00, LocalDate.of(2026, 10, 7), 501, null);
        AdeskCheckService.Result res = svc.check();
        assertFalse(res.equal());
        assertFalse(res.html().contains("Интеграция тўғри"), res.html());
        assertTrue(res.html().contains("Ўтказмада жуфти йўқ"), res.html());
    }

    private Set<String> types(AdeskCheckService.Result res) {
        Set<String> s = new TreeSet<>();
        res.issues().forEach(i -> s.add(i.type()));
        return s;
    }

    @Test
    void staffIssuesAreCollected() {
        // juftsiz perevod (firma o'tkazmasi, kirimi yo'q)
        doc("d5", "cashout", "0005", LocalDate.of(2026, 10, 7), 10_000_00, "organization", "org-2", "ei-tr");
        // firma bo'lmagan oluvchiga «Перемещение»
        doc("d6", "cashout", "02296", LocalDate.of(2026, 9, 28), 139_000_00, "counterparty", "cp-9", "ei-tr");
        // Adesk'da qo'lda ochilgan hisob va bog'lanmagan hisobdagi operatsiya
        accounts.add(new AdAccount(777, "Карта Ozod", "card", 1L, BigDecimal.ZERO, BigDecimal.ZERO, FROM, "open", "UZS"));
        tx(9100, 2, 5_000_00, LocalDate.of(2026, 10, 9), 777, null);
        // davrdan oldingi Adesk operatsiyasi
        before.add(new AdTx(9200, 2, BigDecimal.valueOf(1_500_000_00L, 2), LocalDate.of(2026, 8, 29), 501L, null, null, "", false, false, "", "", "",
                null, "acc"));
        AdeskCheckService.Result res = svc.check();
        assertEquals(Set.of(StaffIssue.TR_UNPAIRED, StaffIssue.TR_NONFIRM, StaffIssue.AD_NEW_ACC, StaffIssue.AD_UNLINKED_ACC, StaffIssue.AD_BEFORE),
                types(res), res.issues().toString());
        StaffIssue nf = res.issues().stream().filter(i -> i.type().equals(StaffIssue.TR_NONFIRM)).findFirst().orElseThrow();
        assertEquals("d6", nf.msId());
        assertEquals("cashout", nf.entity());
        assertEquals("02296", nf.number());
    }

    /**
     * 2026-12-03: davr boshidan oldingi Adesk operatsiyasi MoySklad hujjatini (raqam, summa, sana) takrorlasa — «дубликат»: MS hujjati
     * 01.09 boshlang'ich qoldig'ida bor, Adesk'da summa ikki marta sanalgan (29.08 «MS Расходный ордер №02046 (қўлда киритилди)», 1,5 mln).
     */
    @Test
    void preStartAdeskOperationDuplicatingMsDocumentIsMarked() {
        before.add(new AdTx(148434783L, 2, BigDecimal.valueOf(1_500_000_00L, 2), LocalDate.of(2026, 8, 29), 501L, null, null,
                "Зарплата август MS Расходный ордер №02046 (қўлда киритилди)", false, false, "", "", "", null, "acc"));
        when(msr.findByNumber("cashout", "02046")).thenReturn(List.of(new AdeskMsReader.MsDocRef("cashout", "m-2046", "02046", LocalDate.of(2026, 8, 29))));
        when(msr.moneyDoc("cashout", "m-2046")).thenReturn(Optional.of(new MsMoneyDoc("m-2046", "cashout", "02046", LocalDate.of(2026, 8, 29),
                LocalDate.of(2026, 8, 29).atTime(10, 0), 1_500_000_00L, 1_500_000_00L, "", 1, ORG, CASH, "cp-1", "counterparty", "ei-zp", "", "", true)));
        AdeskCheckService.Result res = svc.check();
        StaffIssue b = res.issues().stream().filter(i -> i.type().equals(StaffIssue.AD_BEFORE)).findFirst().orElseThrow(() -> new AssertionError(res.issues()));
        assertTrue(b.what().contains("дубликат") && b.what().contains("№02046"), b.what());
        assertTrue(b.todo().contains("remove_adesk_record") && b.todo().contains("148434783"), b.todo());
    }

    /**
     * 2026-12-03 (user): korrektirovka boshlang'ich qoldiqqa singib ketgani uchun Adesk'da qoldiq minusga tushgan (Касса · 001 NSB: 31.08 da
     * −1 235 521). Hisobot Adesk'dagi kunlik qoldiqni hisoblaydi (boshlang'ich qoldiq + operatsiyalar) va minus kunlarni ko'rsatadi —
     * eng past qiymat boshlang'ich qoldiq kamida qancha kam ekanini bildiradi.
     */
    @Test
    void negativeAdeskBalanceDaysAreShown() {
        accounts.set(0, new AdAccount(501, "Касса · 001 NSB", "cash", 1L, BigDecimal.ZERO, BigDecimal.valueOf(100_00, 2), FROM.minusDays(1), "open", "UZS"));
        tx(9301, 2, 300_00, LocalDate.of(2026, 9, 5), 501, null);     // 100 − 300 = −200 (05.09)
        tx(9302, 2, 50_00, LocalDate.of(2026, 9, 7), 501, null);      // −250 (07.09) — eng past
        tx(9303, 1, 1_000_00, LocalDate.of(2026, 9, 10), 501, null);  // +750
        String h = svc.check().html();
        assertTrue(h.contains("манфий қолдиқ") && h.contains("Касса · 001 NSB"), h);
        assertTrue(h.contains("05.09.2026 – 09.09.2026") && h.contains("−250"), h);
    }

    /**
     * 2026-12-04: MoySklad'ning o'zida ham o'sha kunlar manfiy bo'lsa (kunlik qoldiq = hozirgi qoldiq − keyingi hujjatlar va
     * korrektirovkalar) — bu farq emas: ℹ️ «MoySklad'да ҳам худди шундай», ⚠️ emas.
     */
    @Test
    void negativeDaysThatMoySkladAlsoHasAreNotAWarning() {
        accounts.set(0, new AdAccount(501, "Касса · 001 NSB", "cash", 1L, BigDecimal.ZERO, BigDecimal.valueOf(100_00, 2), FROM.minusDays(1), "open", "UZS"));
        tx(9301, 2, 300_00, LocalDate.of(2026, 9, 5), 501, null);
        tx(9302, 2, 50_00, LocalDate.of(2026, 9, 7), 501, null);
        tx(9303, 1, 1_000_00, LocalDate.of(2026, 9, 10), 501, null);
        doc("m1", "cashout", "1", LocalDate.of(2026, 9, 5), 300_00, "counterparty", "cp-1", "");
        doc("m2", "cashout", "2", LocalDate.of(2026, 9, 7), 50_00, "counterparty", "cp-1", "");
        doc("m3", "cashin", "3", LocalDate.of(2026, 9, 10), 1_000_00, "counterparty", "cp-1", "");
        when(msr.moneySnapshot(any(), any(), any())).thenAnswer(inv -> new AdeskMsReader.MoneySnap(Map.of(CASH, 750_00L), docs, true));
        String h = svc.check().html();
        assertTrue(h.contains("ℹ️ Манфий қолдиқ кунлари (MoySklad'да ҳам худди шундай): 1 та ҳисоб"), h);
        assertTrue(h.contains("05.09.2026 – 09.09.2026"), h);
        assertFalse(h.contains("⚠️ Adesk'да манфий қолдиқ кунлари"), h);
    }

    /** Adesk'da manfiy, MoySklad'da emas — haqiqiy farq: ⚠️ va MoySklad holati yonida. */
    @Test
    void negativeDaysOnlyInAdeskStayAWarningWithMoySkladState() {
        accounts.set(0, new AdAccount(501, "Касса · 001 NSB", "cash", 1L, BigDecimal.ZERO, BigDecimal.valueOf(100_00, 2), FROM.minusDays(1), "open", "UZS"));
        tx(9301, 2, 300_00, LocalDate.of(2026, 9, 5), 501, null);
        tx(9303, 1, 1_000_00, LocalDate.of(2026, 9, 10), 501, null);
        when(msr.moneySnapshot(any(), any(), any())).thenAnswer(inv -> new AdeskMsReader.MoneySnap(Map.of(CASH, 800_00L), docs, true));
        String h = svc.check().html();
        assertTrue(h.contains("⚠️ Adesk'да манфий қолдиқ кунлари: 1 та"), h);
        assertTrue(h.contains("MoySklad'да манфий эмас"), h);
    }

    @Test
    void noNegativeDaysNoWarning() {
        accounts.set(0, new AdAccount(501, "Касса · 001 NSB", "cash", 1L, BigDecimal.ZERO, BigDecimal.valueOf(1_000_00, 2), FROM.minusDays(1), "open", "UZS"));
        tx(9301, 2, 300_00, LocalDate.of(2026, 9, 5), 501, null);
        assertFalse(svc.check().html().contains("манфий қолдиқ"));
    }

    /** 2026-12-03: boshlang'ich qoldiq muzlatilmagan — hisobotda ogohlantirish (korrektirovka unga singib ketgan bo'lishi mumkin). */
    @Test
    void unfrozenOpeningIsWarned() {
        when(cfg.openingFrozen()).thenReturn(false);
        assertTrue(svc.check().html().contains("музлатилмаган"));
        when(cfg.openingFrozen()).thenReturn(true);
        assertFalse(svc.check().html().contains("музлатилмаган"));
    }

    /** Bir to'lov ikki tizimda: MoySklad'da kiritilgan va Adesk'da kiritilib MoySklad'ga yozilgan — summa, sana, hisob, kontragent bir xil. */
    @Test
    void crossOriginDuplicateIsFlagged() {
        doc("dm", "cashout", "0010", LocalDate.of(2026, 10, 12), 70_000_00, "counterparty", "cp-1", "ei-zp");
        doc("da", "cashout", "0011", LocalDate.of(2026, 10, 12), 70_000_00, "counterparty", "cp-1", "ei-zp");
        link(AdeskLink.MONEY, "dm", 9010L, AdeskLink.FROM_MS, "cashout");
        link(AdeskLink.MONEY, "da", 9011L, AdeskLink.FROM_AD, "cashout");
        tx(9010, 2, 70_000_00, LocalDate.of(2026, 10, 12), 501, null);
        tx(9011, 2, 70_000_00, LocalDate.of(2026, 10, 12), 501, null);
        AdeskCheckService.Result res = svc.check();
        StaffIssue dup = res.issues().stream().filter(i -> i.type().equals(StaffIssue.DUP)).findFirst().orElseThrow(() -> new AssertionError(res.issues()));
        assertEquals("dm", dup.msId(), "MoySklad'da kiritilgani — uning muallifiga");
        assertTrue(dup.what().contains("№0011"), dup.what());
    }

    /** Ikki o'xshash MoySklad hujjati (ikkalasi MoySklad'da kiritilgan) — oddiy holat, dublikat emas. */
    @Test
    void sameOriginLookalikesAreNotDuplicates() {
        doc("d1", "cashout", "0020", LocalDate.of(2026, 10, 12), 70_000_00, "counterparty", "cp-1", "ei-zp");
        doc("d2", "cashout", "0021", LocalDate.of(2026, 10, 12), 70_000_00, "counterparty", "cp-1", "ei-zp");
        link(AdeskLink.MONEY, "d1", 9020L, AdeskLink.FROM_MS, "cashout");
        link(AdeskLink.MONEY, "d2", 9021L, AdeskLink.FROM_MS, "cashout");
        tx(9020, 2, 70_000_00, LocalDate.of(2026, 10, 12), 501, null);
        tx(9021, 2, 70_000_00, LocalDate.of(2026, 10, 12), 501, null);
        assertTrue(svc.check().issues().stream().noneMatch(i -> i.type().equals(StaffIssue.DUP)));
    }

    /** Adesk'da qo'lda kiritilgan (MoySklad'ga yozilmagan) operatsiya bog'langan operatsiya bilan bir xil — ehtimoliy dublikat. */
    @Test
    void manualAdeskTwinOfSyncedOperationIsFlagged() {
        doc("d1", "cashout", "0030", LocalDate.of(2026, 10, 14), 40_000_00, "counterparty", "cp-1", "ei-zp");
        link(AdeskLink.MONEY, "d1", 9030L, AdeskLink.FROM_MS, "cashout");
        tx(9030, 2, 40_000_00, LocalDate.of(2026, 10, 14), 501, 900L);
        tx(9031, 2, 40_000_00, LocalDate.of(2026, 10, 14), 501, 900L);   // qo'lda
        assertTrue(svc.check().issues().stream().anyMatch(i -> i.type().equals(StaffIssue.DUP) && i.what().contains("#9031")));
    }

    /** Xodim xatolarini aniqlashdagi kutilmagan xato kunlik hisobotni yiqitmaydi (aks holda REPORT_SENT yozilmay, har 30 daqiqada). */
    @Test
    void detectorFailureDoesNotBreakTheReport() {
        doAnswer(inv -> {
            if (((LocalDate) inv.getArgument(1)).isBefore(FROM)) throw new IllegalStateException("Adesk javobi kutilmagan");
            return txs;
        }).when(ad).transactions(any(), any());
        AdeskCheckService.Result res = svc.check();
        assertTrue(res.html().contains("Интеграция тўғри"), res.html());
    }

    /** Kesish qator chegarasida — teg o'rtasidan emas. */
    @Test
    void fitCutsOnALineBoundary() {
        String s = "a\n<b>1234567890</b>\n<b>abc</b>";
        assertEquals("a\n<b>1234567890</b>\n…", AdeskCheckService.fit(s, 25));
        assertEquals(s, AdeskCheckService.fit(s, 100));
    }

    /** Uzun hisobot qator chegarasida kesiladi — HTML teg o'rtasidan emas. */
    @Test
    void longReportIsCutOnALineBoundary() {
        for (int i = 0; i < 80; i++) {
            LocalDate d = FROM.plusDays(i);
            doc("x" + i, "cashout", "0" + i, d, 1_000_00 + i, "counterparty", "cp-1", "ei-zp");
        }
        String h = svc.check().html();
        assertTrue(h.length() <= 4000, "uzunlik " + h.length());
        assertEquals(h.split("<b>", -1).length, h.split("</b>", -1).length, "har <b> yopilgan");
        assertTrue(h.endsWith("</b>"), "xulosa oxirida: " + h.substring(Math.max(0, h.length() - 80)));
    }

    /** Bog'lanmagan Adesk hisobidagi operatsiyalar — hisob bo'yicha bitta qator (soni, summasi); yopiq hisob — tegilmaydi. */
    @Test
    void unlinkedAccountOperationsAreGroupedPerAccount() {
        accounts.add(new AdAccount(777, "Карта Ozod", "card", 1L, BigDecimal.ZERO, BigDecimal.ZERO, FROM, "open", "UZS"));
        accounts.add(new AdAccount(778, "5344 NBU", "card", 1L, BigDecimal.ZERO, BigDecimal.ZERO, FROM, "closed", "UZS"));
        for (int i = 0; i < 5; i++) tx(9300 + i, 2, 1_000_00, LocalDate.of(2026, 10, 9), 777, null);
        tx(9400, 2, 2_000_00, LocalDate.of(2026, 10, 9), 778, null);
        List<StaffIssue> un = svc.check().issues().stream().filter(i -> i.type().equals(StaffIssue.AD_UNLINKED_ACC)).toList();
        assertEquals(1, un.size(), un.toString());
        assertTrue(un.get(0).what().contains("Карта Ozod") && un.get(0).what().contains("5 та") && un.get(0).what().contains("5 000"), un.get(0).what());
    }

    /** Kunma-kun yig'indisi davr jamlari bilan bir xil qoidada: korrektirovka MS tomonida, rejadagi Adesk operatsiyasi va davrdan keyingi hujjat yo'q. */
    @Test
    void dailySumsFollowThePeriodRules() {
        links.computeIfAbsent(AdeskLink.ADJUST, k -> new ArrayList<>()).add(AdeskLink.builder().kind(AdeskLink.ADJUST).msKey("msadj:" + CASH + ":2026-10-31")
                .adeskId(9500L).status(AdeskLink.OK).sumTiyin(-500_00L).docDate(LocalDate.of(2026, 10, 31)).build());
        tx(9500, 2, 500_00, LocalDate.of(2026, 10, 31), 501, null);   // bot yozgan korrektirovka
        txs.add(new AdTx(9501, 2, BigDecimal.valueOf(700_00, 2), LocalDate.of(2026, 10, 20), 501L, null, null, "", false, true, "", "", "", null, "acc"));   // rejada
        String h = svc.check().html();
        assertFalse(h.contains("Кунма-кун фарқ"), h);
        assertTrue(h.contains("Чиқим: MoySklad <b>500</b> · Adesk <b>500</b> ✅"), h);
    }

    @Test
    void staffIssuesAreInTheExcel() {
        doc("d6", "cashout", "02296", LocalDate.of(2026, 9, 28), 139_000_00, "counterparty", "cp-9", "ei-tr");
        AdeskCheckService.Result res = svc.check();
        var sheet = res.sheets().stream().filter(s -> s.name().equals("Ходим хатолари")).findFirst().orElseThrow();
        assertTrue(sheet.rows().stream().anyMatch(r -> Arrays.asList(r).contains("02296")), sheet.rows().toString());
    }

    /* ---------- B8 P&L: Выручка va Себестоимость oyma-oy ---------- */

    void profit(Map<java.time.YearMonth, long[]> m) {
        when(msr.profit(any(), any())).thenAnswer(inv -> m.getOrDefault(java.time.YearMonth.from((LocalDate) inv.getArgument(0)), new long[2]));
    }

    /** 2026-12-03: MS Выручка hujjatlardan — shu oyning o'tkazilgan otgruzkasi (qaytarishlar alohida, salesreturn). */
    void sales(int month, long tiyin) {
        when(msr.goodsDocsLite(eq("demand"), any(), any())).thenAnswer(inv -> YearMonthIs(inv.getArgument(1), month)
                ? List.of(gd("dm-" + month, "demand", "S" + month, LocalDate.of(2026, month, 2), tiyin)) : List.of());
    }

    /**
     * 2026-12-03 (user): MS Выручка = o'tkazilgan otgruzkalar − xaridor qaytarishlari (hujjatlardan), «Прибыльность» hisobotidan emas —
     * u sentabrda hujjatlardan 40 so'm ko'p ko'rsatdi; «Прибыли и убытки» ekrani esa hujjatlarga tiyinigacha teng.
     */
    @Test
    void msRevenueComesFromDocumentsNotTheProfitReport() {
        when(ad.pnl(any(), any())).thenReturn(Optional.of(pnl(100_000_00, 60_000_00)));
        profit(Map.of(java.time.YearMonth.of(2026, 10), new long[]{100_040_00, 60_000_00}));   // hisobot 40 so'm ko'p
        sales(10, 100_000_00);
        String h = svc.check().html();
        assertFalse(h.contains("10.2026 · Выручка"), h);
    }

    static AdeskClient.Pnl pnl(long revenue, long cost) {
        return new AdeskClient.Pnl(List.of(java.time.YearMonth.of(2026, 10)), List.of(revenue), List.of(cost));
    }

    @Test
    void equalPnlIsOk() {
        when(ad.pnl(any(), any())).thenReturn(Optional.of(pnl(100_000_00, 60_000_00)));
        profit(Map.of(java.time.YearMonth.of(2026, 10), new long[]{100_000_00, 60_000_00}));
        sales(10, 100_000_00);
        AdeskCheckService.Result res = svc.check();
        assertTrue(res.html().contains("✅ Выручка ва себестоимость тенг"), res.html());
        assertTrue(res.equal(), res.html());
    }

    /** ↩️ Qaytgan tovar tannarxi Adesk'da Выручка va Себестоимость'ni bir xil oshiradi — solishtirishda ayiriladi. */
    @Test
    void returnedGoodsRecordIsNotARevenueDifference() {
        when(ad.pnl(any(), any())).thenReturn(Optional.of(pnl(105_000_00, 65_000_00)));
        profit(Map.of(java.time.YearMonth.of(2026, 10), new long[]{100_000_00, 60_000_00}));
        sales(10, 100_000_00);
        when(repo.findByKind(AdeskLink.STOCK)).thenReturn(List.of(AdeskLink.builder().kind(AdeskLink.STOCK).msKey("retout:R1").adeskId(9L).status(AdeskLink.OK)
                .docDate(LocalDate.of(2026, 10, 5)).sumTiyin(5_000_00L).build()));
        AdeskCheckService.Result res = svc.check();
        assertTrue(res.html().contains("✅ Выручка ва себестоимость тенг"), res.html());
    }

    @Test
    void pnlDifferenceIsShownPerMonth() {
        when(ad.pnl(any(), any())).thenReturn(Optional.of(pnl(100_000_00, 60_000_00)));
        profit(Map.of(java.time.YearMonth.of(2026, 10), new long[]{110_000_00, 60_000_00}));
        sales(10, 110_000_00);
        AdeskCheckService.Result res = svc.check();
        assertTrue(res.html().contains("10.2026 · Выручка: MS <b>110 000</b> · Adesk <b>100 000</b>"), res.html());
        assertFalse(res.html().contains("10.2026 · Себестоимость"), "тенг — кўрсатилмайди: " + res.html());
        assertFalse(res.equal());
    }

    /** Adesk P&L yo'li ishlamasa — Выручка «out» majburiyatlardan (proyektlilar), Себестоимость solishtirilmaydi. */
    @Test
    void pnlFallsBackToShipmentsWhenTheApiIsUnavailable() {
        when(ad.pnl(any(), any())).thenReturn(Optional.empty());
        when(ad.commitments(any(), any())).thenReturn(List.of(
                new AdeskClient.AdCommit(1, 2, new BigDecimal("100000.00"), LocalDate.of(2026, 10, 5), 900L, "MS Отгрузка №1", true, 967986L),
                new AdeskClient.AdCommit(2, 2, new BigDecimal("500.00"), LocalDate.of(2026, 10, 6), 901L, "MS Возврат поставщику №2", true, null)));
        profit(Map.of(java.time.YearMonth.of(2026, 10), new long[]{100_000_00, 60_000_00}));
        sales(10, 100_000_00);
        String h = svc.check().html();
        assertFalse(h.contains("10.2026 · Выручка"), h);
        assertTrue(h.contains("Себестоимость солиштирилмади"), h);
    }

    /** adesk.retail o'chiq — MoySklad Выручка'sidan chakana ayiriladi va alohida qatorda ko'rsatiladi. */
    @Test
    void retailIsSubtractedWhenItIsOff() {
        when(ad.pnl(any(), any())).thenReturn(Optional.of(pnl(100_000_00, 60_000_00)));
        profit(Map.of(java.time.YearMonth.of(2026, 10), new long[]{100_100_00, 60_050_00}));
        sales(10, 100_000_00);   // otgruzkalar chakanasiz
        when(msr.goodsDocsLite(eq("retaildemand"), any(), any())).thenAnswer(inv -> YearMonthIs(inv.getArgument(1), 10)
                ? List.of(new AdeskMsReader.MsGoodsDoc("rd", "retaildemand", "1", LocalDate.of(2026, 10, 3), 150_00, ORG, "cp", "counterparty", "", true, List.of()))
                : List.of());
        when(msr.goodsDocsLite(eq("retailsalesreturn"), any(), any())).thenAnswer(inv -> YearMonthIs(inv.getArgument(1), 10)
                ? List.of(new AdeskMsReader.MsGoodsDoc("rr", "retailsalesreturn", "2", LocalDate.of(2026, 10, 4), 50_00, ORG, "cp", "counterparty", "", true, List.of()))
                : List.of());
        String h = svc.check().html();
        assertTrue(h.contains("Чакана (Adesk'ка ўтмайди)") && h.contains("10.2026 100"), h);
        assertFalse(h.contains("10.2026 · Выручка"), "чакана айирилгач — тенг: " + h);
        assertTrue(h.contains("чакана таннархи ажратилмайди"), h);
    }

    static boolean YearMonthIs(Object from, int month) { return ((LocalDate) from).getMonthValue() == month; }

    /** P&L o'qilmasa (Adesk yo'li token xatosi bersa ham) — kunlik hisobot yiqilmaydi, zaxira yo'l. */
    @Test
    void pnlFailureDoesNotBreakTheReport() {
        when(ad.pnl(any(), any())).thenThrow(new AdeskHttp.AdeskException(403, 0, "Forbidden", true));
        AdeskCheckService.Result res = svc.check();
        assertTrue(res.html().contains("Adesk P&amp;L") || res.html().contains("Adesk P&L"), res.html());
    }

    @Test
    void moySkladProfitFailureIsShownNotThrown() {
        when(msr.profit(any(), any())).thenThrow(new IllegalStateException("MoySklad javobi bo'sh"));
        AdeskCheckService.Result res = svc.check();
        assertTrue(res.html().contains("P&amp;L ўқилмади") || res.html().contains("P&L ўқилмади"), res.html());
        assertFalse(res.equal());
    }

    /** Proyekt sozlanmagan («-») — zaxira Выручка baribir otgruzkalardan (yetkazuvchiga qaytarish — chiqarib tashlanadi). */
    @Test
    void fallbackRevenueDoesNotNeedAProject() {
        when(ad.pnl(any(), any())).thenReturn(Optional.empty());
        when(ad.commitments(any(), any())).thenReturn(List.of(
                new AdeskClient.AdCommit(1, 2, new BigDecimal("100000.00"), LocalDate.of(2026, 10, 5), 900L, "MS Отгрузка №1", true, null),
                new AdeskClient.AdCommit(2, 2, new BigDecimal("500.00"), LocalDate.of(2026, 10, 6), 901L, "MS Возврат поставщику №2", true, null)));
        profit(Map.of(java.time.YearMonth.of(2026, 10), new long[]{100_000_00, 60_000_00}));
        sales(10, 100_000_00);
        assertFalse(svc.check().html().contains("10.2026 · Выручка"));
    }

    /* ---------- 2026-11-30 user: Себестоимость 0,5% chegarasi, Выручка farqi = возвратлар ---------- */

    @Test
    void smallCostDifferenceIsInfoWithItsSum() {
        when(ad.pnl(any(), any())).thenReturn(Optional.of(pnl(100_000_00, 60_000_00)));
        profit(Map.of(java.time.YearMonth.of(2026, 10), new long[]{100_000_00, 60_200_00}));   // 0,33%
        sales(10, 100_000_00);
        AdeskCheckService.Result res = svc.check();
        assertTrue(res.html().contains("ℹ️ 10.2026 · Себестоимость фарқи +200"), res.html());
        assertTrue(res.equal(), res.html());
    }

    @Test
    void bigCostDifferenceIsAWarning() {
        when(ad.pnl(any(), any())).thenReturn(Optional.of(pnl(100_000_00, 60_000_00)));
        profit(Map.of(java.time.YearMonth.of(2026, 10), new long[]{100_000_00, 61_000_00}));   // 1,6%
        sales(10, 100_000_00);
        AdeskCheckService.Result res = svc.check();
        assertTrue(res.html().contains("• 10.2026 · Себестоимость: MS <b>61 000</b>"), res.html());
        assertFalse(res.equal());
    }

    /** Adesk xaridor qaytarishini Выручка'dan ayirmaydi: farq «Возврат покупателя» summasiga teng — sababi ko'rsatiladi. */
    @Test
    void revenueDifferenceEqualToCustomerReturnsIsExplained() {
        when(ad.pnl(any(), any())).thenReturn(Optional.of(pnl(100_000_00, 60_000_00)));
        profit(Map.of(java.time.YearMonth.of(2026, 10), new long[]{99_500_00, 60_000_00}));
        sales(10, 100_000_00);   // 100 000 − qaytarish 500 = 99 500
        when(msr.goodsDocsLite(eq("salesreturn"), any(), any())).thenAnswer(inv -> YearMonthIs(inv.getArgument(1), 10)
                ? List.of(new AdeskMsReader.MsGoodsDoc("sr", "salesreturn", "7", LocalDate.of(2026, 10, 9), 500_00, ORG, "cp", "counterparty", "", true, List.of()))
                : List.of());
        AdeskCheckService.Result res = svc.check();
        assertTrue(res.html().contains("• 10.2026 · Выручка: MS <b>99 500</b> · Adesk <b>100 000</b> · фарқ −500 — сабаби: возвратлар"), res.html());
        assertFalse(res.equal(), "sababi ma'lum bo'lsa ham farq yashirilmaydi (xavfsiz variant)");
    }

    /**
     * 2026-12-04 (user: «sodda va ishlaydigan yechim»): Adesk ОПиУ xaridor qaytarishini Выручка'dan ayirmaydi (manfiy otgruzka rad
     * etiladi, Adesk'da qaytarish turi yo'q). Farq aynan o'sha oy qaytarishlariga teng bo'lsa — ⚠️ emas, ℹ️ izoh va hisobot «teng».
     * Sozlama adesk.pnlReturnsOk (0 — avvalgi ⚠️).
     */
    @Test
    void revenueDifferenceOfExactlyTheReturnsIsNotAWarning() {
        when(cfg.pnlReturnsExplained()).thenReturn(true);
        when(cfg.returnsNegative()).thenReturn(true);
        when(ad.pnl(any(), any())).thenReturn(Optional.of(pnl(100_000_00, 60_000_00)));
        profit(Map.of(java.time.YearMonth.of(2026, 10), new long[]{99_500_00, 60_000_00}));
        sales(10, 100_000_00);
        when(msr.goodsDocsLite(eq("salesreturn"), any(), any())).thenAnswer(inv -> YearMonthIs(inv.getArgument(1), 10)
                ? List.of(new AdeskMsReader.MsGoodsDoc("sr", "salesreturn", "7", LocalDate.of(2026, 10, 9), 500_00, ORG, "cp", "counterparty", "", true, List.of()))
                : List.of());
        AdeskCheckService.Result res = svc.check();
        assertFalse(res.html().contains("• 10.2026 · Выручка:"), res.html());
        assertTrue(res.html().contains("ℹ️ 10.2026 · Выручка: Adesk = MS + возвратлар 500"), res.html());
        assertTrue(res.html().contains("Adesk ОПиУ возвратни Выручка'дан айирмайди"), res.html());
        assertTrue(res.html().contains("✅ Выручка: фарқ фақат возвратлар (пастда)"), res.html());
        assertFalse(res.html().contains("✅ Выручка тенг"), "sarlavha ℹ️ qatorlariga zid bo'lmasin: " + res.html());
        assertTrue(res.equal(), res.html());
        assertTrue(res.html().contains("ҳамма кўрсаткичлар тенг (Выручка — возвратлардан ташқари)"), res.html());
        assertFalse(res.html().contains("(Выручка'дан айирилади)"), "eski noto'g'ri izoh: " + res.html());
    }

    /**
     * 2026-12-03 prod: «Faqat summa» qaytarishi Adesk'da isShipment=false. Bot bog'lagan bo'lsa — hujjat sonida va «ℹ️ Возврат покупателя»
     * qatorida sanaladi (avval 79 ta qaytarish «Adesk'da yo'q» ko'rinardi). Bog'lanmagan isShipment=false (Adesk o'zi yaratgan) — sanalmaydi.
     */
    @Test
    void linkedSumModeReturnIsCountedAsADocument() {
        when(cfg.returnsNegative()).thenReturn(true);
        when(msr.countTransferable(eq("salesreturn"), any(), any())).thenReturn(1);
        links.computeIfAbsent(AdeskLink.COMMIT, k -> new ArrayList<>()).add(AdeskLink.builder().kind(AdeskLink.COMMIT).msKey("sr")
                .adeskId(4200L).status(AdeskLink.OK).origin(AdeskLink.FROM_MS).msType("salesreturn").name("00348").build());
        when(ad.commitments(any(), any())).thenReturn(List.of(
                new AdeskClient.AdCommit(4200, 2, new BigDecimal("-600000.00"), LocalDate.of(2026, 10, 21), 900L,
                        "MS Возврат покупателя №00348 · Jamshid aka", false, 967986L),
                new AdeskClient.AdCommit(4300, 2, new BigDecimal("-100.00"), LocalDate.of(2026, 10, 22), 900L,
                        "MS Возврат покупателя №00999", false, 967986L)));
        String h = svc.check().html();
        assertTrue(h.contains("Отгрузка + возврат поставщику: MoySklad 1 · Adesk 1 ✅"), h);
        assertTrue(h.contains("ℹ️ Возврат покупателя: 1 та · <b>600 000</b> сўм"), h);
    }

    /**
     * 2026-12-04 prod: «Отгрузка + …: MoySklad 6171 · Adesk 6177», hujjatma-hujjat solishtiruvda esa ortiqcha yozuv yo'q. Sabab:
     * MoySklad sanog'i faqat проведён hujjatlarni oladi, keyin barcha SKIP bog'lanishlar ayirilardi — проведён emas (avval xatoli)
     * hujjatlar ikki marta ayirilardi. Endi MoySklad tomoni bot qoidasi bilan sanaladi: проведён va summa > 0 (Adesk'ka o'tadiganlar).
     */
    @Test
    void documentCountUsesTheTransferRuleNotSkipLinks() {
        when(msr.countTransferable(eq("demand"), any(), any())).thenReturn(2);
        links.computeIfAbsent(AdeskLink.COMMIT, k -> new ArrayList<>()).add(AdeskLink.builder().kind(AdeskLink.COMMIT).msKey("na")
                .status(AdeskLink.SKIP).msType("demand").docDate(LocalDate.of(2026, 10, 5)).name("1").build());   // проведён emas (avval xatoli)
        links.get(AdeskLink.COMMIT).add(AdeskLink.builder().kind(AdeskLink.COMMIT).msKey("e0").status(AdeskLink.SKIP).msType("demand")
                .docDate(LocalDate.of(2026, 10, 6)).name("2").error("бўш ҳужжат (0 сўм)").sumTiyin(0L).build());
        when(ad.commitments(any(), any())).thenReturn(List.of(
                new AdeskClient.AdCommit(5001, 2, new BigDecimal("100.00"), LocalDate.of(2026, 10, 7), 900L, "MS Отгрузка №10 · A", true, 967986L),
                new AdeskClient.AdCommit(5002, 2, new BigDecimal("200.00"), LocalDate.of(2026, 10, 8), 900L, "MS Отгрузка №11 · B", true, 967986L)));
        String h = svc.check().html();
        assertTrue(h.contains("Отгрузка + возврат поставщику: MoySklad 2 · Adesk 2 ✅"), h);
        assertTrue(h.contains("ℹ️ Бўш ҳужжатлар (0 сўм, позициясиз): 1 та"), "faqat bo'sh hujjat, проведён emas emas: " + h);
    }

    /** Son farq qilsa — qaysi turda ekani ko'rsatiladi (taxmin qilinmasin). */
    @Test
    void documentCountMismatchShowsWhichTypeDiffers() {
        when(msr.countTransferable(anyString(), any(), any())).thenAnswer(inv -> switch (inv.<String>getArgument(0)) {
            case "demand" -> 2;
            case "purchasereturn" -> 1;
            default -> 0;
        });
        when(ad.commitments(any(), any())).thenReturn(List.of(
                new AdeskClient.AdCommit(5001, 2, new BigDecimal("100.00"), LocalDate.of(2026, 10, 7), 900L, "MS Отгрузка №10 · A", true, 967986L),
                new AdeskClient.AdCommit(5002, 2, new BigDecimal("200.00"), LocalDate.of(2026, 10, 8), 900L, "MS Отгрузка №11 · B", true, 967986L)));
        String h = svc.check().html();
        assertTrue(h.contains("Отгрузка + возврат поставщику: MoySklad 3 · Adesk 2 ⚠️"), h);
        assertTrue(h.contains("   • Возврат поставщику: MoySklad 1 · Adesk 0"), h);
        assertFalse(h.contains("   • Отгрузка: MoySklad"), "teng turi ko'rsatilmaydi: " + h);
    }

    /* ---------- deploy'dan keyin: Выручка farqi hujjatlar bo'yicha, P&L yo'li sababi ---------- */

    @Test
    void pnlReasonIsShownInTheReport() {
        when(ad.pnl(any(), any())).thenReturn(Optional.empty());
        when(ad.pnlNote()).thenReturn("HTTP 404: Not Found");
        assertTrue(svc.check().html().contains("HTTP 404: Not Found"));
    }

    static AdeskMsReader.MsGoodsDoc gd(String id, String entity, String number, LocalDate date, long tiyin) {
        return new AdeskMsReader.MsGoodsDoc(id, entity, number, date, tiyin, ORG, "cp", "counterparty", "", true, List.of());
    }

    void commitLink(String msKey, long adeskId, String entity) {
        links.computeIfAbsent(AdeskLink.COMMIT, k -> new ArrayList<>()).add(AdeskLink.builder().kind(AdeskLink.COMMIT).msKey(msKey).adeskId(adeskId)
                .msType(entity).status(AdeskLink.OK).name(msKey).build());
    }

    /**
     * Sentabr: MS Выручка 800 (otgruzka 1 000 − qaytarish 200), Adesk 1 300 (bog'langan 1 000 + bog'lanmagan 300). Farq 500 =
     * возвратлар 200 + Adesk'da ortiqcha 300 — hujjatlar bilan.
     */
    @Test
    void revenueDifferenceIsOpenedByDocuments() {
        LocalDate s = LocalDate.of(2026, 9, 15);
        when(ad.pnl(any(), any())).thenReturn(Optional.empty());
        when(ad.commitments(any(), any())).thenReturn(List.of(
                new AdeskClient.AdCommit(701, 2, new BigDecimal("1000.00"), s, 900L, "MS Отгрузка №10", true, 967986L),
                new AdeskClient.AdCommit(702, 2, new BigDecimal("300.00"), s, 900L, "MS Отгрузка №11", true, 967986L)));
        commitLink("dm1", 701, "demand");
        when(msr.goodsDocsLite(eq("demand"), any(), any())).thenReturn(List.of(gd("dm1", "demand", "10", s, 1000_00)));
        when(msr.goodsDocsLite(eq("salesreturn"), any(), any())).thenReturn(List.of(gd("sr1", "salesreturn", "5", s, 200_00)));
        profit(Map.of(java.time.YearMonth.of(2026, 9), new long[]{800_00, 0}));
        AdeskCheckService.Result res = svc.check();
        String h = res.html();
        assertTrue(h.contains("09.2026 тафсилот: возвратлар 200 · Adesk'да ортиқча 1 та 300"), h);
        var sheet = res.sheets().stream().filter(x -> x.name().equals("Выручка тафсилоти")).findFirst().orElseThrow();
        assertTrue(sheet.rows().stream().anyMatch(r -> Arrays.asList(r).contains(702L)), sheet.rows().toString());
        assertTrue(sheet.rows().stream().anyMatch(r -> Arrays.asList(r).contains("5")), "qaytarish №5");
    }

    /** MS otgruzkasi Adesk'da boshqa oyda (oy chegarasidagi sana) va summa farqi — alohida ko'rinadi. */
    @Test
    void shiftedMonthAndAmountDifferenceAreShown() {
        when(ad.pnl(any(), any())).thenReturn(Optional.empty());
        when(ad.commitments(any(), any())).thenReturn(List.of(
                new AdeskClient.AdCommit(711, 2, new BigDecimal("500.00"), LocalDate.of(2026, 10, 1), 900L, "MS Отгрузка №20", true, 967986L),
                new AdeskClient.AdCommit(712, 2, new BigDecimal("450.00"), LocalDate.of(2026, 9, 10), 900L, "MS Отгрузка №21", true, 967986L)));
        commitLink("dm20", 711, "demand");
        commitLink("dm21", 712, "demand");
        when(msr.goodsDocsLite(eq("demand"), any(), any())).thenReturn(List.of(
                gd("dm20", "demand", "20", LocalDate.of(2026, 9, 30), 500_00), gd("dm21", "demand", "21", LocalDate.of(2026, 9, 10), 400_00)));
        profit(Map.of(java.time.YearMonth.of(2026, 9), new long[]{900_00, 0}));
        String h = svc.check().html();
        assertTrue(h.contains("09.2026 тафсилот:") && h.contains("бошқа ойда 1 та") && h.contains("сумма фарқи 1 та +50"), h);
    }
}
