package uz.kassa.service.adesk;

import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import uz.kassa.domain.AdeskCatMap;
import uz.kassa.domain.AdeskLink;
import uz.kassa.repo.AdeskCatMapRepo;
import uz.kassa.repo.AdeskLinkRepo;
import uz.kassa.service.adesk.AdeskClient.*;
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

/**
 * B5 (E9, E6): statya Adesk'niki. MoySklad statyasi → Adesk statyasi jadvali (adesk_cat_map) bo'yicha, faqat YARATISHDA; keyingi
 * yangilashda statya, kontragent va «Учитывать в обязательствах» yuborilmaydi, to'liq sinxron ularni MoySklad'ga qaytarmaydi.
 */
class AdeskCategoryTableTest {

    static final String ORG = "org-1", CASH = ORG + ":CASH";
    static final LocalDate START = LocalDate.of(2026, 9, 1), DAY = LocalDate.of(2026, 11, 28);

    AdeskConfig cfg;
    AdeskClient ad;
    AdeskMsReader msr;
    AdeskLinkRepo repo;
    AdeskCatMapRepo catMap;
    AdeskSyncService svc;
    Map<String, AdeskLink> db;
    Map<String, AdeskCatMap> table;
    Map<String, String> settings;
    List<ObjectNode> created, updated;

    @BeforeEach
    void setUp() {
        cfg = mock(AdeskConfig.class);
        ad = mock(AdeskClient.class);
        msr = mock(AdeskMsReader.class);
        repo = mock(AdeskLinkRepo.class);
        catMap = mock(AdeskCatMapRepo.class);
        when(cfg.start()).thenReturn(START);
        when(cfg.effectiveEnd()).thenReturn(LocalDate.of(2026, 11, 29));
        when(cfg.today()).thenReturn(LocalDate.of(2026, 11, 29));
        when(cfg.catIncome()).thenReturn("Выручка");
        when(cfg.catTransfer()).thenReturn("Перемещение");
        when(cfg.catAdjust()).thenReturn("Корректировка остатков");
        when(cfg.currency()).thenReturn("UZS");
        settings = new HashMap<>();
        settings.put(AdeskConfig.CURSOR + "money", "2026-11-28T09:20");
        when(cfg.get(anyString())).thenAnswer(inv -> Optional.ofNullable(settings.get((String) inv.getArgument(0))).filter(v -> !v.isBlank()));
        doAnswer(inv -> { settings.put(inv.getArgument(0), inv.getArgument(1)); return null; }).when(cfg).set(anyString(), anyString());
        db = new LinkedHashMap<>();
        db.put("old-0", AdeskLink.builder().kind(AdeskLink.MONEY).msKey("old-0").msType("cashin").adeskId(150000000L).status(AdeskLink.OK)
                .updatedAt(Instant.now().minusSeconds(3600)).build());
        db.put("cp-1", AdeskLink.builder().kind(AdeskLink.CONTRACTOR).msKey("cp-1").adeskId(900L).status(AdeskLink.OK).build());
        when(repo.save(any())).thenAnswer(inv -> { AdeskLink l = inv.getArgument(0); db.put(l.getMsKey(), l); return l; });
        when(repo.findByKind(anyString())).thenAnswer(inv -> db.values().stream().filter(l -> l.getKind().equals(inv.getArgument(0))).toList());
        table = new LinkedHashMap<>();
        when(catMap.findAll()).thenAnswer(inv -> new ArrayList<>(table.values()));
        when(catMap.save(any())).thenAnswer(inv -> { AdeskCatMap m = inv.getArgument(0); table.put(m.getMsExpenseItemId(), m); return m; });
        created = new ArrayList<>();
        updated = new ArrayList<>();
        when(ad.createTransactions(anyList())).thenAnswer(inv -> {
            Map<String, Long> ids = new LinkedHashMap<>();
            for (ObjectNode n : (List<ObjectNode>) inv.getArgument(0)) { created.add(n); ids.put(n.path("importedId").asText(), 8000L + created.size()); }
            return ids;
        });
        doAnswer(inv -> { updated.addAll(inv.getArgument(0)); return null; }).when(ad).updateTransactions(anyList());
        when(ad.transactions(any(), any())).thenReturn(List.of());
        when(ad.createCategory(anyString(), anyInt(), anyInt(), anyBoolean()))
                .thenAnswer(inv -> new AdCategory(500L + table.size(), inv.getArgument(0), inv.getArgument(1), false, false));
        svc = new AdeskSyncService(cfg, ad, msr, repo, mock(AdeskReverseService.class));
        ReflectionTestUtils.setField(svc, "catMap", catMap);
    }

    AdeskRun run(boolean full) {
        AdeskRun r = new AdeskRun(full, LocalDateTime.of(2026, 11, 29, 12, 0), new AtomicBoolean(false));
        r.orgs = List.of(new MsOrg(ORG, "001 NSB New Star Bukhara МЧЖ", "", "", "001 NSB"));
        r.expenseItems = new LinkedHashMap<>(Map.of("ei-zp", "Зарплата", "ei-zak", "Закупка товаров", "ei-tr", "Перемещение"));
        r.account.put(CASH, 501L);
        r.catIn.put("Выручка", 11L);
        r.catOut.put("Зарплата", 21L);
        r.catOut.put("Закупка товаров", 24L);
        r.catOut.put("Перемещение", 22L);
        r.catOut.put("Прочие расходы", 23L);
        return r;
    }

    static MsMoneyDoc cashout(String id, String number, long tiyin, String expense, String agentType, String agentId) {
        return new MsMoneyDoc(id, "cashout", number, DAY, LocalDateTime.of(2026, 11, 28, 9, 6), tiyin, tiyin, "", 1, ORG, CASH,
                agentId, agentType, expense, "", "", true);
    }

    @Test
    void tableIsFilledByNameOnceAndAdeskOwnerChoiceWins() {
        when(ad.categories()).thenReturn(List.of(new AdCategory(21L, "Зарплата", 2, false, false), new AdCategory(24L, "Закупка товаров", 2, false, false),
                new AdCategory(22L, "Перемещение", 2, true, false)));
        AdeskRun r = run(true);
        svc.categories(r);
        assertEquals(21L, table.get("ei-zp").getAdeskCategoryId(), "birinchi to'ldirish — nom bo'yicha");
        assertEquals("Зарплата", table.get("ei-zp").getMsName());
        table.get("ei-zp").setAdeskCategoryId(99L);   // Adesk egasi o'zgartirdi
        svc.categories(run(true));
        assertEquals(99L, table.get("ei-zp").getAdeskCategoryId(), "qayta to'ldirilmaydi");

        when(msr.moneyDocs(eq(START), any(), notNull(), any())).thenReturn(List.of(cashout("d1", "02873", 2_200_000_00L, "ei-zp", "employee", "emp-1")));
        db.put("emp-1", AdeskLink.builder().kind(AdeskLink.EMPLOYEE).msKey("emp-1").adeskId(901L).status(AdeskLink.OK).build());
        AdeskRun r2 = run(false);
        svc.categories(r2);
        svc.money(r2);
        assertEquals(99L, created.get(0).path("categoryId").asLong(), "yaratishda jadvaldagi statya");
    }

    @Test
    void updateDoesNotSendCategoryContractorOrCommitmentFlag() {
        db.put("d1", AdeskLink.builder().kind(AdeskLink.MONEY).msKey("d1").msType("cashout").adeskId(7001L).status(AdeskLink.OK).hash("eski")
                .msCat("ei-zp").updatedAt(Instant.now().minusSeconds(3600)).build());
        db.put("emp-1", AdeskLink.builder().kind(AdeskLink.EMPLOYEE).msKey("emp-1").adeskId(901L).status(AdeskLink.OK).build());
        when(msr.moneyDocs(eq(START), any(), notNull(), any())).thenReturn(List.of(cashout("d1", "02873", 2_300_000_00L, "ei-zp", "employee", "emp-1")));
        svc.money(run(false));
        assertEquals(1, updated.size());
        ObjectNode u = updated.get(0);
        assertEquals("2300000.00", u.path("amount").asText());
        assertFalse(u.has("categoryId"), u.toString());
        assertFalse(u.has("contractorId"), u.toString());
        assertFalse(u.has("isCommitment"), u.toString());
    }

    /** Eski formatdagi hash (statya va kontragent bilan) — boshqa hech narsa o'zgarmagan bo'lsa yangilash yuborilmaydi, iz yangilanadi. */
    @Test
    void legacyHashDoesNotCauseMassUpdate() {
        MsMoneyDoc d = cashout("d1", "02873", 2_200_000_00L, "ei-zp", "employee", "emp-1");
        db.put("emp-1", AdeskLink.builder().kind(AdeskLink.EMPLOYEE).msKey("emp-1").adeskId(901L).status(AdeskLink.OK).build());
        String legacy = AdeskSyncService.legacyTxHash("outcome", 501L, "2200000.00", DAY, AdeskSyncService.txDesc(d), 21L, 901L, null);
        db.put("d1", AdeskLink.builder().kind(AdeskLink.MONEY).msKey("d1").msType("cashout").adeskId(7001L).status(AdeskLink.OK).hash(legacy)
                .updatedAt(Instant.now().minusSeconds(3600)).build());
        when(msr.moneyDocs(eq(START), any(), notNull(), any())).thenReturn(List.of(d));
        svc.money(run(false));
        assertTrue(updated.isEmpty(), "~6000 hujjat bir yo'la yangilanmasin");
        assertNotEquals(legacy, db.get("d1").getHash());
        assertEquals("ei-zp", db.get("d1").getMsCat());
        assertEquals(21L, db.get("d1").getAdCat(), "eski bog'lanish — eski kod yuborgan statya");
    }

    /** MoySklad'da egasi 902 → 901 almashgan to'lov; Adesk qayta o'qilganda after kontragenti bilan ko'rinadi. */
    private AdeskRun agentRun(boolean on, long after) { return agentRun(on, 902L, after, 55L, true); }

    private AdeskRun agentRun(boolean on, Long before, long after, long catAfter, boolean flagAfter) {
        when(cfg.payAgents()).thenReturn(on);
        MsMoneyDoc d = cashout("d1", "02873", 2_200_000_00L, "ei-zp", "employee", "emp-1");
        db.put("emp-1", AdeskLink.builder().kind(AdeskLink.EMPLOYEE).msKey("emp-1").adeskId(901L).name("Yangi").status(AdeskLink.OK).build());
        MsMoneyDoc d2 = cashout("d2", "02874", 2_200_000_00L, "ei-zp", "employee", "emp-1");
        long id = 7001L;
        for (MsMoneyDoc x : List.of(d, d2)) db.put(x.id(), AdeskLink.builder().kind(AdeskLink.MONEY).msKey(x.id()).msType("cashout").adeskId(id++).status(AdeskLink.OK)
                .hash(AdeskSyncService.txHash("outcome", 501L, "2200000.00", DAY, AdeskSyncService.txDesc(x), null))
                .updatedAt(Instant.now().minusSeconds(3600)).build());
        when(ad.transactions(any(), any())).thenReturn(List.of(paid(d, 7001L, before, 55L, true), paid(d2, 7002L, before, 55L, true)),
                List.of(paid(d, 7001L, after, catAfter, flagAfter), paid(d2, 7002L, after, catAfter, flagAfter)));
        AdeskRun r = run(true);
        r.allMoney = List.of(d, d2);
        svc.money(r);
        return r;
    }

    private static AdTx paid(MsMoneyDoc d, long id, Long ctr, long cat, boolean flag) {
        return new AdTx(id, 2, new BigDecimal("2200000.00"), DAY, 501L, cat, ctr, AdeskSyncService.txDesc(d), false, false, "", "Ойлик", "Eski", null, "Касса", null, flag, null);
    }

    @Test
    void changedAgentIsOnlyListedUntilApproved() {
        agentRun(false, 902L);
        assertTrue(updated.isEmpty(), updated.toString());
        assertEquals(2, svc.agentDiffs().size());
        assertTrue(svc.agentDiffs().contains(new AdeskSyncService.AgentDiff(DAY, "02873", false, 2_200_000_00L, "Eski", "Yangi", 7001L)), svc.agentDiffs().toString());
    }

    @Test
    void changedAgentIsSentWithoutTouchingCategory() {
        AdeskRun r = agentRun(true, 901L);
        assertEquals(2, updated.size());
        assertEquals(901L, updated.get(0).path("contractorId").asLong());
        assertFalse(updated.get(0).has("categoryId"), "statya Adesk egasiniki");
        assertFalse(updated.get(0).has("isCommitment"), "belgi o'zgarmaydi");
        assertEquals(2, r.get("tx.agent"));
        assertTrue(svc.agentDiffs().isEmpty());
    }

    /** Adesk statyani yoki belgini ham o'zgartirsa — birinchisidayoq to'xtaydi. */
    @Test
    void sideEffectStopsAfterFirst() {
        AdeskRun r = agentRun(true, 902L, 901L, 77L, true);
        assertEquals(1, updated.size(), "ikkinchisiga tegilmaydi");
        assertEquals(1, r.get("tx.agentError"));
        assertEquals(1, svc.agentDiffs().size());
        updated.clear();
        AdeskRun f = agentRun(true, 902L, 901L, 55L, false);
        assertEquals(1, updated.size());
        assertEquals(1, f.get("tx.agentError"));
    }

    /** Kontragentsiz to'lovga egasi qo'yilsa — yaratilgandagi kabi «в обязательствах» ham qo'yiladi. */
    @Test
    void agentAddedToPaymentWithoutOne() {
        AdeskRun r = agentRun(true, null, 901L, 55L, true);
        assertTrue(updated.get(0).path("isCommitment").asBoolean());
        assertEquals(2, r.get("tx.agent"));
    }

    /** Adesk xatosiz e'tiborsiz qoldirsa — muvaffaqiyat deb sanalmaydi, ro'yxatda qoladi. */
    @Test
    void ignoredAgentChangeIsReported() {
        AdeskRun r = agentRun(true, 902L);
        assertEquals(0, r.get("tx.agent"));
        assertEquals(1, r.get("tx.agentError"));
        assertEquals(1, updated.size(), "birinchisi o'tmasa, qolganiga tegilmaydi");
        assertEquals(2, svc.agentDiffs().size());
    }

    /** To'liq sinxron Adesk'dagi statyani MoySklad'nikiga qaytarmaydi. */
    @Test
    void fullSyncKeepsAdeskCategory() {
        MsMoneyDoc d = cashout("d1", "02873", 2_200_000_00L, "ei-zp", "employee", "emp-1");
        db.put("emp-1", AdeskLink.builder().kind(AdeskLink.EMPLOYEE).msKey("emp-1").adeskId(901L).status(AdeskLink.OK).build());
        AdeskRun r = run(true);
        r.allMoney = List.of(d);
        db.put("d1", AdeskLink.builder().kind(AdeskLink.MONEY).msKey("d1").msType("cashout").adeskId(7001L).status(AdeskLink.OK)
                .updatedAt(Instant.now().minusSeconds(3600)).build());
        svc.money(r);   // birinchi — izni yozadi
        updated.clear();
        when(ad.transactions(any(), any())).thenReturn(List.of(new AdTx(7001L, 2, new BigDecimal("2200000.00"), DAY, 501L, 55L, 902L,
                AdeskSyncService.txDesc(d), false, false, "", "Ойлик", "Бошқа", null, "Касса", null)));
        AdeskRun r2 = run(true);
        r2.allMoney = List.of(d);
        svc.money(r2);
        assertTrue(updated.isEmpty(), "statya 55 va kontragent 902 Adesk'dagicha qoladi");
    }

    /**
     * 2026-11-29 user: Adesk «Перемещение» — faqat o'z hisoblar orasidagi o'tkazma. Oluvchi firma bo'lmagan «Перемещение» uchun jadvalda
     * alohida qator, standart «Прочие расходы» (egasi o'zgartira oladi), kontragent bilan. MS «Перемещение» o'zi jadvalda emas.
     */
    @Test
    void transferToNonFirmHasItsOwnRowDefaultOtherExpense() {
        when(msr.moneyDocs(eq(START), any(), notNull(), any())).thenReturn(List.of(cashout("d9", "02296", 139_000_00L, "ei-tr", "counterparty", "cp-1")));
        AdeskRun r = run(false);
        svc.categories(r);
        AdeskCatMap row = table.get(AdeskSyncService.NONFIRM_TRANSFER);
        assertNotNull(row, table.keySet().toString());
        assertEquals("Перемещение — oluvchi firma emas", row.getMsName());
        assertEquals(r.catOut.get("Прочие расходы"), row.getAdeskCategoryId());
        assertNull(table.get("ei-tr"), "firma o'tkazmasi doim Adesk «Перемещение» — jadvalda tanlanmaydi");
        svc.money(r);
        assertEquals(r.catOut.get("Прочие расходы").longValue(), created.get(0).path("categoryId").asLong());
        assertEquals(900L, created.get(0).path("contractorId").asLong(), "oluvchi kontragent sifatida qoladi");
    }

    @Test
    void nonFirmTransferRowCanBeChangedByOwner() {
        table.put(AdeskSyncService.NONFIRM_TRANSFER, AdeskCatMap.builder().msExpenseItemId(AdeskSyncService.NONFIRM_TRANSFER)
                .msName("Перемещение — oluvchi firma emas").adeskCategoryId(77L).build());
        when(msr.moneyDocs(eq(START), any(), notNull(), any())).thenReturn(List.of(cashout("d9", "02296", 139_000_00L, "ei-tr", "counterparty", "cp-1")));
        AdeskRun r = run(false);
        svc.categories(r);
        svc.money(r);
        assertEquals(77L, created.get(0).path("categoryId").asLong());
        assertEquals(77L, table.get(AdeskSyncService.NONFIRM_TRANSFER).getAdeskCategoryId(), "qayta yozilmaydi");
    }

    @Test
    void firmTransferStaysOnAdeskTransferCategory() {
        db.put("org-2", AdeskLink.builder().kind(AdeskLink.ORGC).msKey("org-2").adeskId(905L).status(AdeskLink.OK).build());
        when(msr.moneyDocs(eq(START), any(), notNull(), any())).thenReturn(List.of(cashout("d8", "02297", 50_000_00L, "ei-tr", "organization", "org-2")));
        AdeskRun r = run(false);
        svc.categories(r);
        svc.money(r);
        assertEquals(r.catOut.get("Перемещение").longValue(), created.get(0).path("categoryId").asLong());
        assertTrue(created.get(0).path("contractorId").isNull(), created.get(0).toString());
    }

    /** B6.3 (E7): «Перемещение» statyasi (kirim va chiqim) yaratilganda P&L'dan tashqari — sozlamadagi Adesk maydoni bilan. */
    @Test
    void transferCategoryIsCreatedOutsidePnl() {
        Map<String, String> pnl = Map.of("pnlSection", "exclude");
        when(cfg.pnlExcludeParam()).thenReturn(pnl);
        when(ad.createCategory(anyString(), anyInt(), anyInt(), anyBoolean(), anyMap()))
                .thenAnswer(inv -> new AdCategory(700L, inv.getArgument(0), inv.getArgument(1), true, false));
        svc.categories(run(true));
        verify(ad).createCategory("Перемещение", 2, 3, true, pnl);
        verify(ad).createCategory("Перемещение", 1, 3, true, pnl);
        verify(ad, never()).createCategory(eq("Перемещение"), anyInt(), anyInt(), anyBoolean());
    }

    /* ---------- ad_cat: yaratishda Adesk'ka yuborilgan statya (solishtirishda «Adesk'da o'zgartirilgan» uchun) ---------- */

    @Test
    void createdOperationRemembersSentCategory() {
        db.put("emp-1", AdeskLink.builder().kind(AdeskLink.EMPLOYEE).msKey("emp-1").adeskId(901L).status(AdeskLink.OK).build());
        moneyWith(cashout("d1", "02873", 2_200_000_00L, "ei-zp", "employee", "emp-1"));
        assertEquals(21L, db.get("d1").getAdCat());
    }

    @Test
    void updateKeepsRememberedCategory() {
        db.put("d1", AdeskLink.builder().kind(AdeskLink.MONEY).msKey("d1").msType("cashout").adeskId(7001L).status(AdeskLink.OK).hash("eski")
                .msCat("ei-zp").adCat(55L).updatedAt(Instant.now().minusSeconds(3600)).build());
        db.put("emp-1", AdeskLink.builder().kind(AdeskLink.EMPLOYEE).msKey("emp-1").adeskId(901L).status(AdeskLink.OK).build());
        moneyWith(cashout("d1", "02873", 2_300_000_00L, "ei-zp", "employee", "emp-1"));
        assertEquals(1, updated.size());
        assertEquals(55L, db.get("d1").getAdCat());
    }

    @Test
    void adoptedOperationRemembersItsAdeskCategory() {
        MsMoneyDoc d = cashout("d1", "02873", 2_200_000_00L, "ei-zp", "employee", "emp-1");
        db.put("emp-1", AdeskLink.builder().kind(AdeskLink.EMPLOYEE).msKey("emp-1").adeskId(901L).status(AdeskLink.OK).build());
        when(ad.transactions(any(), any())).thenReturn(List.of(new AdTx(7005L, 2, new BigDecimal("2200000.00"), DAY, 501L, 55L, 901L,
                AdeskSyncService.txDesc(d), false, false, "ms:d1", "Ойлик", "", null, "Касса")));
        moneyWith(d);
        assertTrue(created.isEmpty());
        assertEquals(7005L, db.get("d1").getAdeskId());
        assertEquals(55L, db.get("d1").getAdCat());
    }

    /** MoySklad'da statya o'zgarsa Adesk'ka ko'chmaydi — kunlik hisobot uchun yozib qo'yiladi. */
    @Test
    void moySkladCategoryChangeIsOnlyReported() {
        MsMoneyDoc now = cashout("d1", "02869", 3_000_000_00L, "ei-zp", "employee", "emp-1");
        db.put("emp-1", AdeskLink.builder().kind(AdeskLink.EMPLOYEE).msKey("emp-1").adeskId(901L).status(AdeskLink.OK).build());
        AdeskRun r0 = run(false);
        // yaratilgandagi holat: «Закупка товаров»
        MsMoneyDoc was = cashout("d1", "02869", 3_000_000_00L, "ei-zak", "employee", "emp-1");
        when(msr.moneyDocs(eq(START), any(), notNull(), any())).thenReturn(List.of(was));
        svc.money(r0);
        created.clear();
        when(msr.moneyDocs(eq(START), any(), notNull(), any())).thenReturn(List.of(now));
        svc.money(run(false));
        assertTrue(created.isEmpty() && updated.isEmpty(), "Adesk'ka hech narsa yuborilmadi");
        String changes = settings.getOrDefault(AdeskConfig.CAT_CHANGES, "");
        assertTrue(changes.contains("02869") && changes.contains("Закупка товаров") && changes.contains("Зарплата"), changes);
        assertEquals("ei-zp", db.get("d1").getMsCat());
    }

    private List<AdeskSyncService.CatChange> changes() {
        return AdeskSyncService.parseCatChanges(settings.getOrDefault(AdeskConfig.CAT_CHANGES, ""));
    }

    private void moneyWith(MsMoneyDoc d) {
        when(msr.moneyDocs(eq(START), any(), notNull(), any())).thenReturn(List.of(d));
        svc.money(run(false));
    }

    /** A→B→C: «qaysidan» birinchi holat saqlanadi; A→B→A: qator olib tashlanadi; bo'sh statya o'qiladigan nom bilan. */
    @Test
    void repeatedChangesKeepOneRowPerDocument() {
        db.put("emp-1", AdeskLink.builder().kind(AdeskLink.EMPLOYEE).msKey("emp-1").adeskId(901L).status(AdeskLink.OK).build());
        moneyWith(cashout("d1", "02869", 3_000_000_00L, "ei-zak", "employee", "emp-1"));
        moneyWith(cashout("d1", "02869", 3_000_000_00L, "ei-zp", "employee", "emp-1"));
        moneyWith(cashout("d1", "02869", 3_000_000_00L, "", "employee", "emp-1"));
        assertEquals(1, changes().size(), changes().toString());
        assertEquals("Закупка товаров", changes().get(0).from());
        assertEquals("Статьясиз", changes().get(0).to());
        moneyWith(cashout("d1", "02869", 3_000_000_00L, "ei-zak", "employee", "emp-1"));
        assertTrue(changes().isEmpty(), "asl holiga qaytdi — xabar kerak emas");
        assertTrue(updated.isEmpty() && created.size() == 1, "Adesk'ka faqat birinchi yaratish ketdi");
    }

    @Test
    void changeListIsCapped() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < AdeskSyncService.CAT_CHANGES_MAX; i++) sb.append(i == 0 ? "" : "\n").append("x").append(i).append("|0").append(i).append("|2026-11-01|A|B");
        settings.put(AdeskConfig.CAT_CHANGES, sb.toString());
        db.put("emp-1", AdeskLink.builder().kind(AdeskLink.EMPLOYEE).msKey("emp-1").adeskId(901L).status(AdeskLink.OK).build());
        moneyWith(cashout("d1", "02869", 3_000_000_00L, "ei-zak", "employee", "emp-1"));
        moneyWith(cashout("d1", "02869", 3_000_000_00L, "ei-zp", "employee", "emp-1"));
        assertEquals(AdeskSyncService.CAT_CHANGES_MAX, changes().size());
        assertEquals("02869", changes().get(changes().size() - 1).number());
        assertNotEquals("x0", changes().get(0).msId(), "eng eskisi tushib qoladi");
    }

    /** O'chirilib qayta yaratilgan hujjat: eski statya izi qolmasin (aks holda keyingi yurish soxta «o'zgardi» deydi). */
    @Test
    void recreatedDocumentTakesCurrentStatya() {
        db.put("emp-1", AdeskLink.builder().kind(AdeskLink.EMPLOYEE).msKey("emp-1").adeskId(901L).status(AdeskLink.OK).build());
        db.put("d1", AdeskLink.builder().kind(AdeskLink.MONEY).msKey("d1").msType("cashout").adeskId(7001L).status(AdeskLink.DELETED)
                .msCat("ei-zak").updatedAt(Instant.now().minusSeconds(3600)).build());
        moneyWith(cashout("d1", "02869", 3_000_000_00L, "ei-zp", "employee", "emp-1"));
        assertEquals(1, created.size());
        assertEquals("ei-zp", db.get("d1").getMsCat());
        moneyWith(cashout("d1", "02869", 3_000_000_00L, "ei-zp", "employee", "emp-1"));
        assertTrue(changes().isEmpty(), changes().toString());
    }

    /** Iz jimgina almashtirilgan bog'lanish shu to'liq yurishning Adesk tekshiruvidan chetda qolmaydi (updatedAt o'zgarmaydi). */
    @Test
    void rehashedLinkIsStillCheckedAgainstAdesk() {
        MsMoneyDoc d = cashout("d1", "02873", 2_200_000_00L, "ei-zp", "employee", "emp-1");
        db.put("emp-1", AdeskLink.builder().kind(AdeskLink.EMPLOYEE).msKey("emp-1").adeskId(901L).status(AdeskLink.OK).build());
        String legacy = AdeskSyncService.legacyTxHash("outcome", 501L, "2200000.00", DAY, AdeskSyncService.txDesc(d), 21L, 901L, null);
        db.put("d1", AdeskLink.builder().kind(AdeskLink.MONEY).msKey("d1").msType("cashout").adeskId(7001L).status(AdeskLink.OK).hash(legacy)
                .updatedAt(Instant.now().minusSeconds(3600)).build());
        when(ad.transactions(any(), any())).thenReturn(List.of(new AdTx(7001L, 2, new BigDecimal("1000.00"), DAY, 501L, 21L, 901L,
                AdeskSyncService.txDesc(d), false, false, "", "Зарплата", "", null, "Касса", null)));   // Adesk'da summa o'zgartirilgan
        AdeskRun r = run(true);
        r.allMoney = List.of(d);
        svc.money(r);
        assertEquals(1, updated.size(), "summa MoySklad holatiga qaytarildi");
        assertEquals("2200000.00", updated.get(0).path("amount").asText());
    }

    /** MoySklad'da statya nomi o'zgarsa jadvalda faqat nom yangilanadi — Adesk egasining tanlovi qoladi. */
    @Test
    void renameInMoySkladKeepsOwnerChoice() {
        table.put("ei-zp", AdeskCatMap.builder().msExpenseItemId("ei-zp").msName("Зарплата").adeskCategoryId(99L).build());
        when(ad.categories()).thenReturn(List.of(new AdCategory(21L, "Зарплата", 2, false, false)));
        AdeskRun r = run(true);
        r.expenseItems = new LinkedHashMap<>(Map.of("ei-zp", "Ойлик"));
        svc.categories(r);
        assertEquals("Ойлик", table.get("ei-zp").getMsName());
        assertEquals(99L, table.get("ei-zp").getAdeskCategoryId());
        assertEquals(99L, r.catTable.get("ei-zp"));
    }
}
