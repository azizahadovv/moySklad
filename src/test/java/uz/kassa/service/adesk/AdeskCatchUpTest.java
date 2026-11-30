package uz.kassa.service.adesk;

import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;
import uz.kassa.bot.Sender;
import uz.kassa.domain.AdeskLink;
import uz.kassa.domain.AppUser;
import uz.kassa.domain.Role;
import uz.kassa.repo.AdeskLinkRepo;
import uz.kassa.repo.AppUserRepo;
import uz.kassa.service.NotifySwitches;
import uz.kassa.service.adesk.AdeskMsReader.*;
import uz.kassa.webapp.ExcelReportService;

import java.time.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * B3 (E12): server o'chsa — o'zi tiklanadi. Yurish boshida adesk.run.state=RUNNING, muvaffaqiyatda OK; bot yonganda RUNNING qolgan
 * yoki oxirgi muvaffaqiyatli to'liq sinxron 24 soatdan eski bo'lsa — darhol to'liq sinxron; «yuborildi» belgisi (REPORT_SENT) faqat
 * muvaffaqiyatdan keyin (AUDIT 3.9-10); tugagach «Server N soat o'chiq edi — X yaratildi, Y to'g'rilandi».
 */
class AdeskCatchUpTest {

    static final ZoneId Z = ZoneId.of("Asia/Tashkent");

    /* ==================== yurituvchi (AdeskRunner) ==================== */

    AdeskConfig cfg;
    AdeskSyncService sync;
    AdeskCheckService check;
    Sender sender;
    AdeskRunner runner;
    Map<String, String> store;

    @BeforeEach
    void setUp() {
        cfg = mock(AdeskConfig.class);
        sync = mock(AdeskSyncService.class);
        check = mock(AdeskCheckService.class);
        when(check.check()).thenReturn(new AdeskCheckService.Result("📒 ok", List.of(), true, "✅ тенг"));
        sender = mock(Sender.class);
        store = new HashMap<>();
        when(cfg.enabled()).thenReturn(true);
        when(cfg.hasToken()).thenReturn(true);
        when(cfg.hostGuard()).thenReturn(null);
        when(cfg.zone()).thenReturn(Z);
        when(cfg.reportTime()).thenReturn(LocalTime.of(23, 59, 59));   // kunlik hisobot vaqti hali kelmagan
        when(cfg.intervalMin()).thenReturn(10);
        when(cfg.get(anyString())).thenAnswer(inv -> Optional.ofNullable(store.get((String) inv.getArgument(0))).filter(v -> !v.isBlank()));
        doAnswer(inv -> { store.put(inv.getArgument(0), inv.getArgument(1)); return null; }).when(cfg).set(anyString(), anyString());
        AppUserRepo users = mock(AppUserRepo.class);
        when(users.findByRoleAndActiveTrue(Role.SUPERADMIN)).thenReturn(List.of(AppUser.builder().id(1L).telegramId(555L).role(Role.SUPERADMIN).build()));
        NotifySwitches sw = mock(NotifySwitches.class);
        when(sw.on(anyString())).thenReturn(true);
        when(sw.allow(anyString(), any())).thenReturn(true);
        runner = new AdeskRunner(cfg, sync, check, sender, users, sw, mock(ExcelReportService.class), mock(AdeskCleanupService.class));
        ReflectionTestUtils.setField(runner, "lastIncAt", System.currentTimeMillis());   // oddiy inkremental navbati kelmagan
    }

    private void tick() { ReflectionTestUtils.invokeMethod(runner, "tick"); }

    private static String ago(Duration d) { return LocalDateTime.now(Z).minus(d).toString(); }

    @Test
    void interruptedRunTriggersFullCatchUpAndReportsDowntime() {
        store.put(AdeskConfig.RUN_STATE, "RUNNING|" + ago(Duration.ofHours(3)));
        store.put(AdeskConfig.LAST_FULL_OK, ago(Duration.ofHours(5)));
        store.put(AdeskConfig.HEARTBEAT, ago(Duration.ofHours(3)));
        doAnswer(inv -> { AdeskRun r = inv.getArgument(0); r.inc("tx.created", 38); r.inc("tx.updated", 3); return null; }).when(sync).run(any());
        tick();
        ArgumentCaptor<AdeskRun> run = ArgumentCaptor.forClass(AdeskRun.class);
        verify(sync).run(run.capture());
        assertTrue(run.getValue().full, "to'liq sinxron (catch-up)");
        assertTrue(store.get(AdeskConfig.RUN_STATE).startsWith("OK|"));
        assertNotNull(store.get(AdeskConfig.LAST_FULL_OK));
        ArgumentCaptor<String> text = ArgumentCaptor.forClass(String.class);
        verify(sender).send(eq(555L), text.capture());
        assertTrue(text.getValue().contains("3 soat o'chiq edi") && text.getValue().contains("38") && text.getValue().contains("3 ta to'g'rilandi"), text.getValue());
    }

    @Test
    void staleLastFullSyncTriggersCatchUp() {
        store.put(AdeskConfig.RUN_STATE, "OK|" + ago(Duration.ofMinutes(20)));
        store.put(AdeskConfig.LAST_FULL_OK, ago(Duration.ofHours(30)));
        tick();
        ArgumentCaptor<AdeskRun> run = ArgumentCaptor.forClass(AdeskRun.class);
        verify(sync).run(run.capture());
        assertTrue(run.getValue().full);
    }

    /** 2026-11-29 user qarori: tiriklik belgisi bo'yicha 1 soatdan uzun uzilish — oxirgi to'liq sinxron yangi bo'lsa ham catch-up va xabar. */
    @Test
    void longOutageTriggersCatchUpEvenWithRecentFullSync() {
        store.put(AdeskConfig.RUN_STATE, "OK|" + ago(Duration.ofHours(6)));
        store.put(AdeskConfig.LAST_FULL_OK, ago(Duration.ofHours(8)));
        store.put(AdeskConfig.HEARTBEAT, ago(Duration.ofHours(6)));
        doAnswer(inv -> { AdeskRun r = inv.getArgument(0); r.inc("tx.created", 12); return null; }).when(sync).run(any());
        tick();
        ArgumentCaptor<AdeskRun> run = ArgumentCaptor.forClass(AdeskRun.class);
        verify(sync).run(run.capture());
        assertTrue(run.getValue().full);
        ArgumentCaptor<String> text = ArgumentCaptor.forClass(String.class);
        verify(sender).send(eq(555L), text.capture());
        assertTrue(text.getValue().contains("6 soat o'chiq edi") && text.getValue().contains("12 ta yaratildi"), text.getValue());
    }

    @Test
    void shortOutageResumesIncrementally() {
        store.put(AdeskConfig.RUN_STATE, "OK|" + ago(Duration.ofMinutes(40)));
        store.put(AdeskConfig.LAST_FULL_OK, ago(Duration.ofHours(2)));
        store.put(AdeskConfig.HEARTBEAT, ago(Duration.ofMinutes(40)));
        tick();
        verify(sync, never()).run(any());   // 40 daqiqa — chegaradan qisqa: inkremental kursordan davom etadi
    }

    @Test
    void healthyRestartDoesNotForceFullSync() {
        store.put(AdeskConfig.RUN_STATE, "OK|" + ago(Duration.ofMinutes(20)));
        store.put(AdeskConfig.LAST_FULL_OK, ago(Duration.ofHours(2)));
        tick();
        verify(sync, never()).run(any());
    }

    /** Bot yonganda token hali 401 (yoki tarmoq yo'q) — catch-up 30 daqiqada bir qayta uriniladi, muvaffaqiyatgacha; xabar bir marta. */
    @Test
    void failedCatchUpIsRetriedAfterBackoffUntilSuccess() {
        store.put(AdeskConfig.RUN_STATE, "RUNNING|" + ago(Duration.ofHours(1)));
        store.put(AdeskConfig.HEARTBEAT, ago(Duration.ofHours(1)));
        doThrow(new IllegalStateException("MoySklad tokeni ishlamayapti (HTTP 401)")).when(sync).run(any());
        tick();
        tick();   // darhol — kutadi
        verify(sync, times(1)).run(any());
        assertTrue(store.get(AdeskConfig.RUN_STATE).startsWith("FAILED"), "uzilgan emas — xato bilan tugagan");
        ReflectionTestUtils.setField(runner, "fullFailedAt", System.currentTimeMillis() - 31 * 60_000L);
        tick();   // yana yiqildi
        verify(sync, times(2)).run(any());
        ReflectionTestUtils.setField(runner, "fullFailedAt", System.currentTimeMillis() - 31 * 60_000L);
        doNothing().when(sync).run(any());
        tick();   // endi muvaffaqiyat
        verify(sync, times(3)).run(any());
        ArgumentCaptor<AdeskRun> run = ArgumentCaptor.forClass(AdeskRun.class);
        verify(sync, times(3)).run(run.capture());
        assertTrue(run.getAllValues().stream().allMatch(x -> x.full), "har urinish — to'liq sinxron");
        ReflectionTestUtils.setField(runner, "fullFailedAt", System.currentTimeMillis() - 31 * 60_000L);
        tick();   // catch-up tugadi — boshqa to'liq yurish yo'q
        verify(sync, times(3)).run(any());
        ArgumentCaptor<String> texts = ArgumentCaptor.forClass(String.class);
        verify(sender, atLeastOnce()).send(eq(555L), texts.capture());
        assertEquals(1, texts.getAllValues().stream().filter(t -> t.contains("bajarilmadi")).count(), "xato xabari bir marta");
        assertTrue(texts.getAllValues().stream().anyMatch(t -> t.contains("o'chiq edi")));
    }

    /** docker stop / qayta deploy: @PreDestroy yurish o'rtasida chaqirilsa ham RUNNING belgisi qoladi — keyingi yonishda catch-up bo'ladi. */
    @Test
    void gracefulShutdownMidRunKeepsRunningMark() {
        store.put(AdeskConfig.RUN_STATE, "OK|" + ago(Duration.ofMinutes(20)));
        store.put(AdeskConfig.LAST_FULL_OK, ago(Duration.ofHours(2)));
        ReflectionTestUtils.setField(runner, "lastIncAt", 0L);   // inkremental navbati keldi
        doAnswer(inv -> { ReflectionTestUtils.invokeMethod(runner, "shutdown"); return null; }).when(sync).run(any());
        tick();
        verify(sync).run(any());
        assertTrue(store.get(AdeskConfig.RUN_STATE).startsWith("RUNNING"), store.get(AdeskConfig.RUN_STATE));
    }

    /** AUDIT 3.9-10: kunlik hisobot yuborilmasa (solishtirish yiqildi) — kun «yuborildi» deb belgilanmaydi. */
    @Test
    void dailyMarkWaitsForTheReportItself() {
        when(cfg.reportTime()).thenReturn(LocalTime.MIN);
        store.put(AdeskConfig.RUN_STATE, "OK|" + ago(Duration.ofMinutes(5)));
        store.put(AdeskConfig.LAST_FULL_OK, ago(Duration.ofHours(2)));
        when(check.check()).thenThrow(new IllegalStateException("Adesk ro'yxati to'liq o'qilmadi"));
        tick();
        verify(sync).run(any());
        assertNull(store.get(AdeskConfig.REPORT_SENT));
    }

    @Test
    void dailyMarkIsWrittenOnlyAfterSuccess() {
        when(cfg.reportTime()).thenReturn(LocalTime.MIN);   // hisobot vaqti o'tdi
        store.put(AdeskConfig.RUN_STATE, "OK|" + ago(Duration.ofMinutes(5)));
        store.put(AdeskConfig.LAST_FULL_OK, ago(Duration.ofHours(2)));
        doThrow(new IllegalStateException("tarmoq")).when(sync).run(any());
        tick();
        assertNull(store.get(AdeskConfig.REPORT_SENT), "yiqilgan yurish «yuborildi» deb belgilanmaydi");
        tick();   // darhol qayta — har daqiqada to'liq sinxron urinilmaydi (30 daqiqa kutadi)
        verify(sync, times(1)).run(any());
        ReflectionTestUtils.setField(runner, "fullFailedAt", System.currentTimeMillis() - 31 * 60_000L);
        doNothing().when(sync).run(any());
        tick();
        verify(sync, times(2)).run(any());
        assertEquals(LocalDate.now(Z).toString(), store.get(AdeskConfig.REPORT_SENT));
    }

    /** B5: MoySklad'da o'zgargan statyalar kunlik hisobotda ko'rsatiladi (Adesk'ka ko'chirilmaydi) va yuborilgach tozalanadi. */
    @Test
    void dailyReportListsMoySkladCategoryChangesAndClearsThem() {
        when(cfg.reportTime()).thenReturn(LocalTime.MIN);
        store.put(AdeskConfig.RUN_STATE, "OK|" + ago(Duration.ofMinutes(5)));
        store.put(AdeskConfig.LAST_FULL_OK, ago(Duration.ofHours(2)));
        store.put(AdeskConfig.CAT_CHANGES, "d1|02869|2026-11-28|Закупка товаров|Зарплата");
        tick();
        ArgumentCaptor<String> text = ArgumentCaptor.forClass(String.class);
        verify(sender, atLeastOnce()).send(eq(555L), text.capture());
        assertTrue(text.getAllValues().stream().anyMatch(t -> t.contains("02869") && t.contains("Закупка товаров") && t.contains("Зарплата")),
                text.getAllValues().toString());
        assertEquals("", store.getOrDefault(AdeskConfig.CAT_CHANGES, ""), "yuborilgach tozalanadi");
    }

    /** Oluvchi yo'q (🔕 o'chiq, hisobot chati yo'q) — ro'yxat hech kimga ko'rinmay yo'qolmasin. */
    @Test
    void categoryChangesKeptWhenNobodyReceivesTheReport() {
        NotifySwitches off = mock(NotifySwitches.class);
        runner = new AdeskRunner(cfg, sync, check, sender, mock(AppUserRepo.class), off, mock(ExcelReportService.class), mock(AdeskCleanupService.class));
        ReflectionTestUtils.setField(runner, "lastIncAt", System.currentTimeMillis());
        when(cfg.reportTime()).thenReturn(LocalTime.MIN);
        store.put(AdeskConfig.RUN_STATE, "OK|" + ago(Duration.ofMinutes(5)));
        store.put(AdeskConfig.LAST_FULL_OK, ago(Duration.ofHours(2)));
        store.put(AdeskConfig.CAT_CHANGES, "d1|02869|2026-11-28|Закупка товаров|Зарплата");
        tick();
        assertEquals("d1|02869|2026-11-28|Закупка товаров|Зарплата", store.get(AdeskConfig.CAT_CHANGES));
    }

    @Test
    void categoryChangesWaitWhenReportFails() {
        when(cfg.reportTime()).thenReturn(LocalTime.MIN);
        store.put(AdeskConfig.RUN_STATE, "OK|" + ago(Duration.ofMinutes(5)));
        store.put(AdeskConfig.LAST_FULL_OK, ago(Duration.ofHours(2)));
        store.put(AdeskConfig.CAT_CHANGES, "d1|02869|2026-11-28|Закупка товаров|Зарплата");
        when(check.check()).thenThrow(new IllegalStateException("Adesk ro'yxati to'liq o'qilmadi"));
        tick();
        assertEquals("d1|02869|2026-11-28|Закупка товаров|Зарплата", store.get(AdeskConfig.CAT_CHANGES));
    }

    /** 2026-11-30 user: MoySklad'ni ommaviy qayta yozish to'xtatildi — tasdiq xabari: soni, 10 ta misol, to'liq ro'yxat fayl bilan. */
    @Test
    void massRewriteAsksForApprovalWithExamplesAndFile() {
        store.put(AdeskConfig.RUN_STATE, "RUNNING|" + ago(Duration.ofHours(3)));
        store.put(AdeskConfig.LAST_FULL_OK, ago(Duration.ofHours(5)));
        store.put(AdeskConfig.HEARTBEAT, ago(Duration.ofHours(3)));
        doAnswer(inv -> {
            AdeskRun r = inv.getArgument(0);
            for (int i = 0; i < 12; i++) r.msFixPending.add(new AdeskRun.MsFix("0210" + i + "x", "Расходный ордер", List.of("summa 12 000 → 10 000")));
            return null;
        }).when(sync).run(any());
        tick();
        ArgumentCaptor<String> text = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<org.telegram.telegrambots.meta.api.objects.replykeyboard.InlineKeyboardMarkup> kb =
                ArgumentCaptor.forClass(org.telegram.telegrambots.meta.api.objects.replykeyboard.InlineKeyboardMarkup.class);
        verify(sender).send(eq(555L), text.capture(), kb.capture());
        String t = text.getValue();
        assertTrue(t.contains("<b>12</b>"), t);
        assertTrue(t.contains("№02100x") && t.contains("№02109x") && !t.contains("№021010x") && !t.contains("№021011x"), t);
        assertTrue(t.contains("summa 12 000 → 10 000"), t);
        List<String> data = kb.getValue().getKeyboard().stream().flatMap(List::stream).map(b -> b.getCallbackData()).toList();
        assertEquals(List.of("a:addly:MSFIX.12", "a:addln:MSFIX"), data);
        verify(sender).sendDocument(eq(555L), any(), argThat((String n) -> n.endsWith(".xlsx")), anyString());
    }

    /* ---------- B8: xodim xatolari kunlik hisobotdan keyin ---------- */

    private void reportDue() {
        when(cfg.reportTime()).thenReturn(LocalTime.MIN);
        store.put(AdeskConfig.RUN_STATE, "OK|" + ago(Duration.ofMinutes(5)));
        store.put(AdeskConfig.LAST_FULL_OK, ago(Duration.ofHours(2)));
    }

    static StaffIssue issue(String type, String id) {
        return new StaffIssue(type, "cashout", id, "N" + id, LocalDate.of(2026, 11, 28), "nima", "qanday", false);
    }

    @Test
    @SuppressWarnings("unchecked")
    void dailyReportSendsStaffIssuesAndDrainsQueue() {
        reportDue();
        AdeskStaffNotifier staff = mock(AdeskStaffNotifier.class);
        when(staff.notify(anyList())).thenReturn(true);
        ReflectionTestUtils.setField(runner, "staff", staff);
        when(check.check()).thenReturn(new AdeskCheckService.Result("📒 ok", List.of(), false, "⚠️", List.of(issue(StaffIssue.TR_NONFIRM, "d6"))));
        store.put(AdeskConfig.STAFF_QUEUE, StaffIssue.format(List.of(issue(StaffIssue.AD_IN_MS, "d7"))));
        store.put(AdeskConfig.CAT_CHANGES, "d8|02869|2026-11-28|Закупка товаров|Зарплата|cashout");
        tick();
        ArgumentCaptor<List<StaffIssue>> cap = ArgumentCaptor.forClass(List.class);
        verify(staff).notify(cap.capture());
        Set<String> ids = new HashSet<>();
        cap.getValue().forEach(i -> ids.add(i.type() + ":" + i.msId()));
        assertEquals(Set.of(StaffIssue.TR_NONFIRM + ":d6", StaffIssue.AD_IN_MS + ":d7", StaffIssue.MS_CAT + ":d8"), ids);
        StaffIssue cat = cap.getValue().stream().filter(i -> i.type().equals(StaffIssue.MS_CAT)).findFirst().orElseThrow();
        assertEquals("cashout", cat.entity());
        assertTrue(cat.what().contains("Закупка товаров") && cat.what().contains("Зарплата"), cat.what());
        assertEquals("", store.getOrDefault(AdeskConfig.STAFF_QUEUE, ""), "yuborilgach navbat tozalanadi");
        assertEquals(LocalDate.now(Z).toString(), store.get(AdeskConfig.REPORT_SENT));
    }

    @Test
    void queueIsKeptWhenTheNotifierSkips() {
        reportDue();
        AdeskStaffNotifier staff = mock(AdeskStaffNotifier.class);
        when(staff.notify(anyList())).thenReturn(false);   // bugun yuborilgan / o'chiq
        ReflectionTestUtils.setField(runner, "staff", staff);
        store.put(AdeskConfig.STAFF_QUEUE, StaffIssue.format(List.of(issue(StaffIssue.AD_IN_MS, "d7"))));
        tick();
        assertEquals(1, StaffIssue.parse(store.get(AdeskConfig.STAFF_QUEUE)).size());
    }

    /** Navbatdagi voqealar holat xatolaridan oldin keladi. */
    @Test
    @SuppressWarnings("unchecked")
    void queuedEventsComeFirst() {
        reportDue();
        AdeskStaffNotifier staff = mock(AdeskStaffNotifier.class);
        when(staff.notify(anyList())).thenReturn(true);
        ReflectionTestUtils.setField(runner, "staff", staff);
        when(check.check()).thenReturn(new AdeskCheckService.Result("📒 ok", List.of(), false, "⚠️", List.of(issue(StaffIssue.TR_NONFIRM, "d6"))));
        store.put(AdeskConfig.STAFF_QUEUE, StaffIssue.format(List.of(issue(StaffIssue.AD_IN_MS, "d7"))));
        tick();
        ArgumentCaptor<List<StaffIssue>> cap = ArgumentCaptor.forClass(List.class);
        verify(staff).notify(cap.capture());
        assertEquals("d7", cap.getValue().get(0).msId());
    }

    /** Oluvchi yo'q — statya o'zgarishlari 🏷 xabarida ham qoladi, xodim navbatiga har kuni qayta qo'shilmaydi. */
    @Test
    void catChangesAreQueuedOnlyWhenTheyAreSent() {
        NotifySwitches off = mock(NotifySwitches.class);
        runner = new AdeskRunner(cfg, sync, check, sender, mock(AppUserRepo.class), off, mock(ExcelReportService.class), mock(AdeskCleanupService.class));
        ReflectionTestUtils.setField(runner, "lastIncAt", System.currentTimeMillis());
        reportDue();
        store.put(AdeskConfig.CAT_CHANGES, "d8|02869|2026-11-28|Закупка товаров|Зарплата|cashout");
        tick();
        assertTrue(store.getOrDefault(AdeskConfig.STAFF_QUEUE, "").isBlank(), store.get(AdeskConfig.STAFF_QUEUE));
    }

    @Test
    void staffNotifierFailureDoesNotBlockTheDailyMark() {
        reportDue();
        AdeskStaffNotifier staff = mock(AdeskStaffNotifier.class);
        doThrow(new IllegalStateException("MoySklad")).when(staff).notify(anyList());
        ReflectionTestUtils.setField(runner, "staff", staff);
        store.put(AdeskConfig.STAFF_QUEUE, StaffIssue.format(List.of(issue(StaffIssue.AD_IN_MS, "d7"))));
        tick();
        assertEquals(LocalDate.now(Z).toString(), store.get(AdeskConfig.REPORT_SENT), "hisobot yuborilgan — kun belgilanadi");
        assertFalse(store.getOrDefault(AdeskConfig.STAFF_QUEUE, "").isBlank(), "yuborilmagan voqealar navbatda qoladi");
    }

    /** Hisobot bo'lmagan yurish (catch-up, qo'lda 🔁, tasdiqdan keyingi) voqealari yo'qolmaydi — navbatga yoziladi. */
    @Test
    void runEventsAreQueuedForTheNextReport() {
        store.put(AdeskConfig.RUN_STATE, "RUNNING|" + ago(Duration.ofHours(3)));
        store.put(AdeskConfig.LAST_FULL_OK, ago(Duration.ofHours(5)));
        store.put(AdeskConfig.HEARTBEAT, ago(Duration.ofHours(3)));
        doAnswer(inv -> { AdeskRun r = inv.getArgument(0); r.staffEvents.add(issue(StaffIssue.AD_IN_MS, "d9")); return null; }).when(sync).run(any());
        tick();
        List<StaffIssue> q = StaffIssue.parse(store.getOrDefault(AdeskConfig.STAFF_QUEUE, ""));
        assertEquals(1, q.size());
        assertEquals("d9", q.get(0).msId());
    }

    @Test
    void heartbeatIsRecorded() {
        store.put(AdeskConfig.RUN_STATE, "OK|" + ago(Duration.ofMinutes(20)));
        store.put(AdeskConfig.LAST_FULL_OK, ago(Duration.ofHours(2)));
        tick();
        assertNotNull(store.get(AdeskConfig.HEARTBEAT));
    }

    /* ==================== sinxron: yarmida uzilgan yurish ==================== */

    @Test
    void interruptedRunIsCompletedNextTimeWithoutDuplicates() {
        AdeskConfig c = mock(AdeskConfig.class);
        AdeskClient ad = mock(AdeskClient.class);
        AdeskMsReader msr = mock(AdeskMsReader.class);
        AdeskLinkRepo repo = mock(AdeskLinkRepo.class);
        LocalDate start = LocalDate.of(2026, 9, 1), day = LocalDate.of(2026, 11, 28);
        when(c.start()).thenReturn(start);
        when(c.effectiveEnd()).thenReturn(LocalDate.of(2026, 11, 29));
        when(c.today()).thenReturn(LocalDate.of(2026, 11, 29));
        when(c.catIncome()).thenReturn("Выручка");
        when(c.catTransfer()).thenReturn("Перемещение");
        Map<String, String> cs = new HashMap<>();
        cs.put(AdeskConfig.CURSOR + "money", "2026-11-28T09:20");
        when(c.get(anyString())).thenAnswer(inv -> Optional.ofNullable(cs.get((String) inv.getArgument(0))).filter(v -> !v.isBlank()));
        doAnswer(inv -> { cs.put(inv.getArgument(0), inv.getArgument(1)); return null; }).when(c).set(anyString(), anyString());
        Map<String, AdeskLink> db = new LinkedHashMap<>();   // adesk_link jadvali
        db.put("old-0", AdeskLink.builder().kind(AdeskLink.MONEY).msKey("old-0").msType("cashin").adeskId(150000000L).status(AdeskLink.OK)
                .updatedAt(java.time.Instant.now().minusSeconds(3600)).build());
        when(repo.save(any())).thenAnswer(inv -> { AdeskLink l = inv.getArgument(0); db.put(l.getMsKey(), l); return l; });
        when(repo.findByKind(anyString())).thenAnswer(inv -> db.values().stream().filter(l -> l.getKind().equals(inv.getArgument(0))).toList());
        List<MsMoneyDoc> docs = new ArrayList<>();
        for (int i = 1; i <= 60; i++)
            docs.add(new MsMoneyDoc("d" + i, "cashin", String.format("%05d", 1300 + i), day, LocalDateTime.of(2026, 11, 28, 10, 25),
                    100_000_00L + i, 100_000_00L + i, "", 1, "org-1", "org-1:CASH", "org-1", "organization", "", "", "", true));
        when(msr.moneyDocs(eq(start), any(), notNull(), any())).thenReturn(docs);
        when(ad.transactions(any(), any())).thenReturn(List.of());
        AtomicBoolean stop = new AtomicBoolean(false);
        Set<String> createdIds = new HashSet<>();
        long[] next = {7000};
        when(ad.createTransactions(anyList())).thenAnswer(inv -> {
            List<ObjectNode> l = inv.getArgument(0);
            Map<String, Long> ids = new LinkedHashMap<>();
            for (ObjectNode n : l) {
                assertTrue(createdIds.add(n.path("importedId").asText()), "dublikat: " + n.path("importedId").asText());
                ids.put(n.path("importedId").asText(), ++next[0]);
            }
            stop.set(true);   // birinchi to'plamdan keyin server «o'chdi»
            return ids;
        });
        AdeskSyncService svc = new AdeskSyncService(c, ad, msr, repo, mock(AdeskReverseService.class));
        AdeskRun r1 = new AdeskRun(false, LocalDateTime.of(2026, 11, 28, 10, 30), stop);
        r1.orgs = List.of(new MsOrg("org-1", "001 NSB", "", "", "001 NSB"));
        r1.expenseItems = Map.of();
        r1.account.put("org-1:CASH", 501L);
        r1.catIn.put("Выручка", 11L);
        svc.money(r1);
        assertEquals(50, createdIds.size(), "birinchi to'plam (50) yozildi");
        assertEquals("2026-11-28T09:20", cs.get(AdeskConfig.CURSOR + "money"), "uzilgan yurish kursorni surmaydi");

        stop.set(false);
        AdeskRun r2 = new AdeskRun(false, LocalDateTime.of(2026, 11, 28, 12, 0), new AtomicBoolean(false));
        r2.orgs = r1.orgs;
        r2.expenseItems = Map.of();
        r2.account.put("org-1:CASH", 501L);
        r2.catIn.put("Выручка", 11L);
        svc.money(r2);
        assertEquals(60, createdIds.size(), "qolgan 10 tasi to'ldirildi, takror yo'q");
        assertEquals(60, db.values().stream().filter(l -> l.getMsKey().startsWith("d") && AdeskSyncService.linked(l)).count());
        assertNotEquals("2026-11-28T09:20", cs.get(AdeskConfig.CURSOR + "money"), "tugagan yurish kursorni suradi");
    }
}
