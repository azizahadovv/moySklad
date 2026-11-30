package uz.kassa.service.adesk;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.InlineKeyboardMarkup;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.ReplyKeyboard;
import uz.kassa.bot.Sender;
import uz.kassa.domain.AdeskLink;
import uz.kassa.domain.AppUser;
import uz.kassa.domain.McpFix;
import uz.kassa.domain.Role;
import uz.kassa.mcp.McpPrincipal;
import uz.kassa.repo.AdeskLinkRepo;
import uz.kassa.repo.AppUserRepo;
import uz.kassa.repo.McpFixRepo;
import uz.kassa.service.AuditService;
import uz.kassa.service.NotifySwitches;
import uz.kassa.service.adesk.AdeskClient.AdTx;
import uz.kassa.service.adesk.AdeskClient.AdCommit;
import uz.kassa.service.adesk.AdeskFixService.FixView;
import uz.kassa.service.adesk.AdeskMsReader.MsMoneyDoc;
import uz.kassa.service.moysklad.MoySkladClient;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.*;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** 🤖 MCP tuzatishi: preview hech narsa o'zgartirmaydi, faqat Telegram'dagi ✅ dan keyin bajariladi. */
class AdeskFixServiceTest {

    static final ObjectMapper OM = new ObjectMapper();
    static final McpPrincipal P = new McpPrincipal(5L, "Aziz", 1L);
    static final long TG = 7613051212L;

    McpFixRepo fixes;
    AdeskLinkRepo links;
    AdeskClient ad;
    AdeskSyncService sync;
    AdeskRunner runner;
    MoySkladClient ms;
    AdeskMsReader msr;
    AppUserRepo users;
    Sender sender;
    AuditService audit;
    AdeskConfig cfg;
    AdeskFixService svc;
    Map<String, McpFix> store = new HashMap<>();
    List<AdeskLink> money = new ArrayList<>(), account = new ArrayList<>();
    AppUser admin = AppUser.builder().id(5L).fullName("Aziz").role(Role.SUPERADMIN).telegramId(TG).build();

    @BeforeEach
    void setUp() {
        fixes = mock(McpFixRepo.class);
        links = mock(AdeskLinkRepo.class);
        ad = mock(AdeskClient.class);
        sync = mock(AdeskSyncService.class);
        runner = mock(AdeskRunner.class);
        ms = mock(MoySkladClient.class);
        msr = mock(AdeskMsReader.class);
        users = mock(AppUserRepo.class);
        sender = mock(Sender.class);
        audit = mock(AuditService.class);
        cfg = mock(AdeskConfig.class);
        when(cfg.zone()).thenReturn(ZoneId.of("Asia/Tashkent"));
        when(cfg.start()).thenReturn(LocalDate.of(2026, 9, 1));
        when(cfg.effectiveEnd()).thenReturn(LocalDate.of(2026, 11, 30));
        when(cfg.offAccounts()).thenReturn(Set.of());
        when(fixes.save(any())).thenAnswer(inv -> { McpFix f = inv.getArgument(0); store.put(f.getId(), f); return f; });
        when(fixes.findById(anyString())).thenAnswer(inv -> Optional.ofNullable(store.get(inv.<String>getArgument(0))));
        when(links.findByKind(AdeskLink.MONEY)).thenReturn(money);
        when(links.findByKind(AdeskLink.ACCOUNT)).thenReturn(account);
        when(links.findByKindAndAdeskId(eq(AdeskLink.MONEY), anyLong())).thenAnswer(inv ->
                money.stream().filter(l -> Objects.equals(l.getAdeskId(), inv.getArgument(1))).toList());
        when(links.save(any())).thenAnswer(inv -> inv.getArgument(0));
        when(users.findById(5L)).thenReturn(Optional.of(admin));
        when(sender.sendId(anyLong(), anyString(), any())).thenReturn(77);
        when(sender.sendDocumentOk(anyLong(), any(), anyString(), anyString())).thenReturn(true);
        when(runner.requestJob(anyString(), any())).thenAnswer(inv -> {
            inv.<Consumer<AdeskRun>>getArgument(1).accept(new AdeskRun(false, LocalDateTime.now(), new java.util.concurrent.atomic.AtomicBoolean(false)));
            return true;
        });
        when(ms.toMoscow(any())).thenAnswer(inv -> inv.<LocalDateTime>getArgument(0).minusHours(2));
        when(ms.putEntity(anyString(), anyString())).thenReturn(OM.createObjectNode());
        svc = new AdeskFixService(fixes, links, ad, sync, runner, ms, msr, users, sender, mock(NotifySwitches.class), audit, cfg, OM);
    }

    static final LocalDate D8 = LocalDate.of(2026, 11, 8);

    /** Приходный ордер №633 MoySklad'da korzinada, Adesk'da 50 000 qolgan. */
    void trashed633() {
        money.add(AdeskLink.builder().kind(AdeskLink.MONEY).msKey("4f26").adeskId(147821715L).msType("cashin").name("633").status(AdeskLink.OK).build());
        when(ad.transaction(147821715L)).thenReturn(Optional.of(new AdTx(147821715L, 1, new BigDecimal("50000.00"), D8, 501L, null, null,
                "MS Приходный ордер №633", false, false, "", "", "", null, "Касса · 001 NSB")));
        when(msr.moneyDoc("cashin", "4f26")).thenReturn(Optional.of(new MsMoneyDoc("4f26", "cashin", "633", D8, LocalDateTime.now(), 50_000_00, 50_000_00,
                "", 1, "org", "org:CASH", "ag", "counterparty", "", "", "", false)));
    }

    JsonNode json(String s) throws Exception { return OM.readTree(s); }

    @Test
    void previewChangesNothing() throws Exception {
        trashed633();
        FixView v = svc.preview("remove_adesk_record", json("{\"transactions\":[147821715]}"), null, P);
        assertEquals(McpFix.PREVIEW, v.status());
        assertEquals(10, v.fixId().length());
        assertTrue(v.changes().get(0).contains("#147821715") && v.changes().get(0).contains("50 000"), v.changes().toString());
        verify(ad, never()).removeTransactions(anyCollection());
        verifyNoInteractions(sender);
    }

    @Test
    void applyWithoutTelegramApprovalChangesNothing() throws Exception {
        trashed633();
        FixView v = svc.preview("remove_adesk_record", json("{\"transactions\":[147821715]}"), null, P);
        FixView p = svc.requestApply(v.fixId(), P);
        assertEquals(McpFix.PENDING, p.status());
        ArgumentCaptor<ReplyKeyboard> kb = ArgumentCaptor.forClass(ReplyKeyboard.class);
        verify(sender).sendId(eq(TG), contains("Tasdiqlaysizmi?"), kb.capture());
        InlineKeyboardMarkup m = (InlineKeyboardMarkup) kb.getValue();
        String yes = m.getKeyboard().get(0).get(0).getCallbackData(), no = m.getKeyboard().get(0).get(1).getCallbackData();
        assertEquals("a:adqy:" + v.fixId(), yes);
        assertEquals("a:adqn:" + v.fixId(), no);
        assertTrue(yes.getBytes().length <= 64);
        verify(ad, never()).removeTransactions(anyCollection());
        verify(runner, never()).requestJob(anyString(), any());
    }

    @Test
    void approveExecutesRemoveAndClosesLink() throws Exception {
        trashed633();
        FixView v = svc.preview("remove_adesk_record", json("{\"transactions\":[147821715]}"), null, P);
        svc.requestApply(v.fixId(), P);
        svc.onTelegram(v.fixId(), true, admin, TG, 77);
        verify(ad).removeTransactions(List.of(147821715L));
        assertEquals(AdeskLink.DELETED, money.get(0).getStatus());
        assertEquals(McpFix.APPLIED, svc.status(v.fixId()).status());
        assertEquals(5L, store.get(v.fixId()).getApprovedBy());
        verify(audit).log(eq(5L), eq("ADESK_MCP_FIX"), anyString(), isNull(), contains(v.fixId()));
        verify(sender, atLeastOnce()).edit(eq(TG), eq(77), contains("✅"), isNull());
    }

    @Test
    void rejectMarksRejected() throws Exception {
        trashed633();
        FixView v = svc.preview("remove_adesk_record", json("{\"transactions\":[147821715]}"), null, P);
        svc.requestApply(v.fixId(), P);
        svc.onTelegram(v.fixId(), false, admin, TG, 77);
        assertEquals(McpFix.REJECTED, svc.status(v.fixId()).status());
        verify(ad, never()).removeTransactions(anyCollection());
    }

    @Test
    void targetChangedAfterPreviewIsRefused() throws Exception {
        trashed633();
        FixView v = svc.preview("remove_adesk_record", json("{\"transactions\":[147821715]}"), null, P);
        svc.requestApply(v.fixId(), P);
        when(ad.transaction(147821715L)).thenReturn(Optional.empty());   // kimdir allaqachon o'chirgan
        svc.onTelegram(v.fixId(), true, admin, TG, 77);
        FixView s = svc.status(v.fixId());
        assertEquals(McpFix.FAILED, s.status());
        assertTrue(s.result().contains("o'zgargan"), s.result());
        verify(ad, never()).removeTransactions(anyCollection());
    }

    @Test
    void approvedFixWaitsForRunningSync() throws Exception {
        trashed633();
        doReturn(false).when(runner).requestJob(anyString(), any());
        FixView v = svc.preview("remove_adesk_record", json("{\"transactions\":[147821715]}"), null, P);
        svc.requestApply(v.fixId(), P);
        svc.onTelegram(v.fixId(), true, admin, TG, 77);
        assertEquals(McpFix.PENDING, svc.status(v.fixId()).status());
        verify(sender).send(eq(TG), contains("Sinxron yurmoqda"));
        verify(ad, never()).removeTransactions(anyCollection());
    }

    @Test
    void moreThan50RecordsRefusedWithCleanupHint() throws Exception {
        StringBuilder ids = new StringBuilder();
        for (int i = 0; i < 51; i++) ids.append(i == 0 ? "" : ",").append(1000 + i);
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> svc.preview("remove_adesk_record", json("{\"transactions\":[" + ids + "]}"), null, P));
        assertTrue(e.getMessage().contains("🧹"), e.getMessage());
        assertThrows(IllegalArgumentException.class, () -> svc.preview("delete_everything", json("{}"), null, P));
    }

    /** 02639/04520: perevod Adesk'da 07.10, MoySklad'da qo'lda 06.10 qilingan — MoySklad Adesk'ka tenglanadi (ikkala hujjat). */
    @Test
    void alignAdeskToMsPutsMomentOnBothTransferLegs() throws Exception {
        money.add(AdeskLink.builder().kind(AdeskLink.MONEY).msKey("m1").adeskId(143916286L).msType("paymentout").origin(AdeskLink.FROM_AD)
                .status(AdeskLink.OK).docDate(LocalDate.of(2026, 10, 7)).build());
        money.add(AdeskLink.builder().kind(AdeskLink.MONEY).msKey("m2").adeskId(143916287L).msType("paymentin").origin(AdeskLink.FROM_AD)
                .status(AdeskLink.OK).docDate(LocalDate.of(2026, 10, 7)).build());
        LocalDate d7 = LocalDate.of(2026, 10, 7), d6 = LocalDate.of(2026, 10, 6);
        when(ad.transaction(143916286L)).thenReturn(Optional.of(new AdTx(143916286L, 2, new BigDecimal("15000000.00"), d7, 502L, null, null, "", true,
                false, "", "", "", null, "р/с · 003 ITT", 143916287L)));
        when(msr.moneyDoc("paymentout", "m1")).thenReturn(Optional.of(new MsMoneyDoc("m1", "paymentout", "02639", d6, LocalDateTime.now(), 15_000_000_00L,
                15_000_000_00L, "", 1, "o", "o:a", "o2", "organization", "ei", "[Adesk #143916286] Перемещение", "", true)));
        when(msr.moneyDoc("paymentin", "m2")).thenReturn(Optional.of(new MsMoneyDoc("m2", "paymentin", "04520", d6, LocalDateTime.now(), 15_000_000_00L,
                15_000_000_00L, "", 1, "o2", "o2:b", "o", "organization", "", "[Adesk #143916287] Перемещение", "", true)));
        FixView v = svc.preview("align", json("{\"entity\":\"paymentout\",\"msId\":\"m1\",\"direction\":\"adesk_to_ms\"}"), null, P);
        assertTrue(v.changes().stream().anyMatch(c -> c.contains("06.10.2026") && c.contains("07.10.2026")), v.changes().toString());
        svc.requestApply(v.fixId(), P);
        svc.onTelegram(v.fixId(), true, admin, TG, 77);
        ArgumentCaptor<String> b1 = ArgumentCaptor.forClass(String.class), b2 = ArgumentCaptor.forClass(String.class);
        verify(ms).putEntity(eq("entity/paymentout/m1"), b1.capture());
        verify(ms).putEntity(eq("entity/paymentin/m2"), b2.capture());
        assertTrue(b1.getValue().contains("\"moment\":\"2026-10-07 10:00:00\""), b1.getValue());
        assertTrue(b2.getValue().contains("\"moment\":\"2026-10-07 10:00:00\""), b2.getValue());
        assertEquals(McpFix.APPLIED, svc.status(v.fixId()).status());
    }

    @Test
    void alignRefusedForMsOriginDoc() {
        money.add(AdeskLink.builder().kind(AdeskLink.MONEY).msKey("m1").adeskId(7001L).msType("cashout").origin(AdeskLink.FROM_MS).status(AdeskLink.OK).build());
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> svc.preview("align", json("{\"entity\":\"cashout\",\"msId\":\"m1\",\"direction\":\"adesk_to_ms\"}"), null, P));
        assertTrue(e.getMessage().contains("resync"), e.getMessage());
    }

    @Test
    void linkAccountRefusedWhenMsAccountAlreadyLinked() {
        account.add(AdeskLink.builder().kind(AdeskLink.ACCOUNT).msKey("org:acc").adeskId(316000L).status(AdeskLink.OK).name("5344 NBU").build());
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> svc.preview("link_account", json("{\"msAccountKey\":\"org:acc\",\"adeskAccountId\":316082}"), null, P));
        assertTrue(e.getMessage().contains("bog'langan"), e.getMessage());
    }

    @Test
    void expiredFixCannotBeApproved() throws Exception {
        trashed633();
        FixView v = svc.preview("remove_adesk_record", json("{\"transactions\":[147821715]}"), null, P);
        svc.requestApply(v.fixId(), P);
        store.get(v.fixId()).setExpiresAt(Instant.now().minusSeconds(1));
        svc.onTelegram(v.fixId(), true, admin, TG, 77);
        assertEquals(McpFix.EXPIRED, svc.status(v.fixId()).status());
        verify(ad, never()).removeTransactions(anyCollection());
    }

    @Test
    void nonSuperAdminCannotApprove() throws Exception {
        trashed633();
        FixView v = svc.preview("remove_adesk_record", json("{\"transactions\":[147821715]}"), null, P);
        svc.requestApply(v.fixId(), P);
        AppUser bux = AppUser.builder().id(9L).fullName("Bux").role(Role.BUXGALTER).telegramId(1L).build();
        svc.onTelegram(v.fixId(), true, bux, 1L, 5);
        assertEquals(McpFix.PENDING, svc.status(v.fixId()).status());
        verify(ad, never()).removeTransactions(anyCollection());
    }

    /* ---- yakuniy tekshiruv topilmalari (2026-11-11) ---- */

    static AdTx leg(long id, int type, long paired) {
        return new AdTx(id, type, new BigDecimal("5000.00"), D8, 501L, null, null, "", true, false, "", "", "", null, "acc", paired);
    }

    static MsMoneyDoc live(String id, String entity) {
        return new MsMoneyDoc(id, entity, "N" + id, D8, LocalDateTime.of(2026, 11, 8, 12, 0), 5_000_00, 5_000_00, "", 1, "org", "org:CASH", "ag",
                "counterparty", "", "", "", true);
    }

    /** I2: perevodning ikkinchi legi tirik MoySklad hujjatiga bog'langan bo'lsa — butun perevod o'chirilmaydi. */
    @Test
    void pairedTransferLegOfLiveDocIsProtected() throws Exception {
        when(ad.transaction(100L)).thenReturn(Optional.of(leg(100, 2, 101)));
        when(ad.transaction(101L)).thenReturn(Optional.of(leg(101, 1, 100)));
        money.add(AdeskLink.builder().kind(AdeskLink.MONEY).msKey("mi").adeskId(101L).msType("cashin").name("700").status(AdeskLink.OK).build());
        when(msr.moneyDoc("cashin", "mi")).thenReturn(Optional.of(live("mi", "cashin")));
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> svc.preview("remove_adesk_record", json("{\"transactions\":[100]}"), null, P));
        assertTrue(e.getMessage().contains("#101"), e.getMessage());
    }

    /** I1: MoySklad o'qilmasa — o'chirishga ruxsat berilmaydi. */
    @Test
    void unreadableMoySkladRefusesRemoval() throws Exception {
        trashed633();
        when(msr.moneyDoc("cashin", "4f26")).thenThrow(new IllegalStateException("MoySklad ruxsat bermadi"));
        assertThrows(IllegalStateException.class, () -> svc.preview("remove_adesk_record", json("{\"transactions\":[147821715]}"), null, P));
    }

    /** I3: hujjat boshqa tirik Adesk yozuviga bog'langan, hisob yoki yo'nalish mos emas, perevod legi — bog'lanmaydi. */
    @Test
    void relinkRefusesWhenItWouldOrphanOrMismatch() throws Exception {
        when(msr.moneyDoc("cashin", "m1")).thenReturn(Optional.of(live("m1", "cashin")));
        account.add(AdeskLink.builder().kind(AdeskLink.ACCOUNT).msKey("org:CASH").adeskId(501L).status(AdeskLink.OK).build());
        AdTx same = new AdTx(900, 1, new BigDecimal("5000.00"), D8, 501L, null, null, "", false, false, "", "", "", null, "acc");
        when(ad.transaction(900L)).thenReturn(Optional.of(same));
        assertEquals(McpFix.PREVIEW, svc.preview("relink", json("{\"entity\":\"cashin\",\"msId\":\"m1\",\"adeskId\":900}"), null, P).status());

        when(ad.transaction(901L)).thenReturn(Optional.of(new AdTx(901, 2, new BigDecimal("5000.00"), D8, 501L, null, null, "", false, false, "", "", "", null, "acc")));
        assertThrows(IllegalArgumentException.class, () -> svc.preview("relink", json("{\"entity\":\"cashin\",\"msId\":\"m1\",\"adeskId\":901}"), null, P), "yo'nalish");
        when(ad.transaction(902L)).thenReturn(Optional.of(new AdTx(902, 1, new BigDecimal("5000.00"), D8, 777L, null, null, "", false, false, "", "", "", null, "boshqa")));
        assertThrows(IllegalArgumentException.class, () -> svc.preview("relink", json("{\"entity\":\"cashin\",\"msId\":\"m1\",\"adeskId\":902}"), null, P), "hisob");
        when(ad.transaction(903L)).thenReturn(Optional.of(leg(903, 1, 904)));
        assertThrows(IllegalArgumentException.class, () -> svc.preview("relink", json("{\"entity\":\"cashin\",\"msId\":\"m1\",\"adeskId\":903}"), null, P), "perevod");

        money.add(AdeskLink.builder().kind(AdeskLink.MONEY).msKey("m1").adeskId(800L).msType("cashin").status(AdeskLink.OK).build());
        when(ad.transaction(800L)).thenReturn(Optional.of(same));
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> svc.preview("relink", json("{\"entity\":\"cashin\",\"msId\":\"m1\",\"adeskId\":900}"), null, P));
        assertTrue(e.getMessage().contains("#800"), e.getMessage());
    }

    /** I4: Telegram xabari ketmasa — tuzatish PENDING bo'lib qolmaydi. */
    @Test
    void telegramSendFailureKeepsPreview() throws Exception {
        trashed633();
        when(sender.sendId(anyLong(), anyString(), any())).thenReturn(null);
        FixView v = svc.preview("remove_adesk_record", json("{\"transactions\":[147821715]}"), null, P);
        assertThrows(IllegalStateException.class, () -> svc.requestApply(v.fixId(), P));
        assertEquals(McpFix.PREVIEW, svc.status(v.fixId()).status());
    }

    /** I4: 50 yozuvli preview Telegram chegarasiga (4096) sig'adi. */
    @Test
    void longPreviewIsShortenedForTelegram() throws Exception {
        StringBuilder ids = new StringBuilder();
        for (long i = 1; i <= 50; i++) {
            ids.append(i == 1 ? "" : ",").append(5000 + i);
            when(ad.transaction(5000 + i)).thenReturn(Optional.of(new AdTx(5000 + i, 1, new BigDecimal("123456.00"), D8, 501L, null, null,
                    "MS Приходный ордер №" + i + " · " + "izoh ".repeat(15), false, false, "", "", "", null, "acc")));
        }
        FixView v = svc.preview("remove_adesk_record", json("{\"transactions\":[" + ids + "]}"), null, P);
        assertEquals(50, v.changes().size());
        svc.requestApply(v.fixId(), P);
        ArgumentCaptor<String> text = ArgumentCaptor.forClass(String.class);
        verify(sender).sendId(eq(TG), text.capture(), any());
        assertTrue(text.getValue().length() <= 4000, "uzunlik " + text.getValue().length());
        assertTrue(text.getValue().contains("50 ta"), "jami son ko'rinadi");
    }

    /** I8: mavjud (bog'lanmagan) qator qayta ishlatiladi; mavjud bo'lmagan hisob rad etiladi. */
    @Test
    void linkAccountReusesExistingRowAndValidates() throws Exception {
        AdeskLink old = AdeskLink.builder().id(9L).kind(AdeskLink.ACCOUNT).msKey("org:acc").adeskId(null).status(AdeskLink.ERROR).build();
        account.add(old);
        when(links.findByKindAndMsKey(AdeskLink.ACCOUNT, "org:acc")).thenReturn(Optional.of(old));
        when(msr.orgs()).thenReturn(List.of());
        when(msr.accounts(any())).thenReturn(List.of(new AdeskMsReader.MsAccount("org:acc", "org", "acc", "5344 NBU", "", "", false, false)));
        when(ad.bankAccounts()).thenReturn(List.of(new AdeskClient.AdAccount(316082L, "5344 NBU", "bank", 1L, BigDecimal.TEN, BigDecimal.ZERO, null, "open", "UZS")));
        assertThrows(IllegalArgumentException.class, () -> svc.preview("link_account", json("{\"msAccountKey\":\"org:yoq\",\"adeskAccountId\":316082}"), null, P));
        assertThrows(IllegalArgumentException.class, () -> svc.preview("link_account", json("{\"msAccountKey\":\"org:acc\",\"adeskAccountId\":1}"), null, P));
        FixView v = svc.preview("link_account", json("{\"msAccountKey\":\"org:acc\",\"adeskAccountId\":316082}"), null, P);
        assertTrue(v.preview().contains("boshlang'ich qoldig'i"), v.preview());
        svc.requestApply(v.fixId(), P);
        svc.onTelegram(v.fixId(), true, admin, TG, 77);
        assertEquals(McpFix.APPLIED, svc.status(v.fixId()).status());
        assertEquals(316082L, old.getAdeskId());
        assertEquals(AdeskLink.OK, old.getStatus());
        assertEquals(9L, old.getId(), "yangi qator emas — unique (kind, ms_key) buzilmaydi");
    }

    /** I7: davrdan tashqari yoki uzilgan hisobdagi hujjat qayta yuborilmaydi. */
    @Test
    void resyncOutsidePeriodOrOffAccountRefused() throws Exception {
        when(msr.moneyDoc("cashin", "old")).thenReturn(Optional.of(new MsMoneyDoc("old", "cashin", "1", LocalDate.of(2026, 8, 20), LocalDateTime.now(),
                100, 100, "", 1, "org", "org:CASH", "ag", "counterparty", "", "", "", true)));
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> svc.preview("resync", json("{\"docs\":[{\"entity\":\"cashin\",\"id\":\"old\"}]}"), null, P));
        assertTrue(e.getMessage().contains("davr"), e.getMessage());
        when(msr.moneyDoc("cashin", "off")).thenReturn(Optional.of(live("off", "cashin")));
        when(cfg.offAccounts()).thenReturn(Set.of("org:CASH"));
        assertThrows(IllegalArgumentException.class, () -> svc.preview("resync", json("{\"docs\":[{\"entity\":\"cashin\",\"id\":\"off\"}]}"), null, P));
    }

    /** I9: korzinadagi hujjat uchun preview «o'chiriladi» deydi; hech narsa o'zgarmasa natija shuni aytadi. */
    @Test
    void resyncPreviewAndResultTellTheTruth() throws Exception {
        when(msr.moneyDoc("cashin", "4f26")).thenReturn(Optional.of(new MsMoneyDoc("4f26", "cashin", "633", D8, LocalDateTime.of(2026, 11, 9, 10, 20),
                50_000_00, 50_000_00, "", 1, "org", "org:CASH", "ag", "counterparty", "", "", "", false)));
        FixView v = svc.preview("resync", json("{\"docs\":[{\"entity\":\"cashin\",\"id\":\"4f26\"}]}"), null, P);
        assertTrue(v.preview().contains("o'chiriladi"), v.preview());
        assertFalse(v.preview().contains("qayta yuboriladi"), v.preview());
        svc.requestApply(v.fixId(), P);
        svc.onTelegram(v.fixId(), true, admin, TG, 77);   // sync mock — hech narsa qilmaydi
        assertTrue(svc.status(v.fixId()).result().contains("O'zgarish bo'lmadi"), svc.status(v.fixId()).result());
    }

    /* ---------- B9 (AUDIT 3.10-3/4/5) ---------- */

    /** 3.10-3: Telegram'da ro'yxat kesilsa — to'liq ro'yxat fayl bilan (✅ hammasini bajaradi, egasi hammasini ko'rgan bo'lsin). */
    @Test
    void truncatedPreviewSendsTheFullListAsAFile() throws Exception {
        StringBuilder ids = new StringBuilder();
        for (long i = 1; i <= 50; i++) {
            ids.append(i == 1 ? "" : ",").append(5000 + i);
            when(ad.transaction(5000 + i)).thenReturn(Optional.of(new AdTx(5000 + i, 1, new BigDecimal("123456.00"), D8, 501L, null, null,
                    "MS Приходный ордер №" + i + " · " + "izoh ".repeat(15), false, false, "", "", "", null, "acc")));
        }
        FixView v = svc.preview("remove_adesk_record", json("{\"transactions\":[" + ids + "]}"), null, P);
        svc.requestApply(v.fixId(), P);
        ArgumentCaptor<String> text = ArgumentCaptor.forClass(String.class);
        verify(sender).sendId(eq(TG), text.capture(), any());
        assertTrue(text.getValue().contains("faylda"), text.getValue());
        ArgumentCaptor<byte[]> file = ArgumentCaptor.forClass(byte[].class);
        verify(sender).sendDocumentOk(eq(TG), file.capture(), argThat((String n) -> n.endsWith(".txt")), anyString());
        String all = new String(file.getValue(), java.nio.charset.StandardCharsets.UTF_8);
        for (long i = 1; i <= 50; i++) assertTrue(all.contains("#" + (5000 + i)), "#" + (5000 + i));
    }

    @Test
    void shortPreviewSendsNoFile() throws Exception {
        trashed633();
        FixView v = svc.preview("remove_adesk_record", json("{\"transactions\":[147821715]}"), null, P);
        svc.requestApply(v.fixId(), P);
        verify(sender, never()).sendDocumentOk(anyLong(), any(), anyString(), anyString());
    }

    /** To'liq ro'yxat fayli yetmasa — tasdiq so'ralmaydi (✅ egasi ko'rmagan yozuvlarni bajarmasin). */
    @Test
    void approvalWaitsForTheFullListFile() throws Exception {
        StringBuilder ids = new StringBuilder();
        for (long i = 1; i <= 50; i++) {
            ids.append(i == 1 ? "" : ",").append(5000 + i);
            when(ad.transaction(5000 + i)).thenReturn(Optional.of(new AdTx(5000 + i, 1, new BigDecimal("123456.00"), D8, 501L, null, null,
                    "MS Приходный ордер №" + i + " · " + "izoh ".repeat(15), false, false, "", "", "", null, "acc")));
        }
        when(sender.sendDocumentOk(anyLong(), any(), anyString(), anyString())).thenReturn(false);
        FixView v = svc.preview("remove_adesk_record", json("{\"transactions\":[" + ids + "]}"), null, P);
        assertThrows(IllegalStateException.class, () -> svc.requestApply(v.fixId(), P));
        verify(sender, never()).sendId(anyLong(), anyString(), any());
        assertEquals(McpFix.PREVIEW, svc.status(v.fixId()).status());
    }

    static AdCommit commit(long id, String amount, String desc) {
        return new AdCommit(id, 2, new BigDecimal(amount), D8, 900L, desc, true, 967986L);
    }

    /** 3.10-4: начисление o'chirishda summa/sana/izoh ko'rsatiladi va fingerprint'ga kiradi — preview'dan keyin o'zgarsa bajarilmaydi. */
    @Test
    void commitmentRemovalShowsDetailsAndIsFingerprinted() throws Exception {
        when(ad.commitments(any(), any())).thenReturn(List.of(commit(7001, "100000.00", "MS Отгрузка №5 · izoh")));
        FixView v = svc.preview("remove_adesk_record", json("{\"commitments\":[7001]}"), null, P);
        assertTrue(v.changes().get(0).contains("100 000") && v.changes().get(0).contains("08.11.2026") && v.changes().get(0).contains("Отгрузка №5"),
                v.changes().toString());
        svc.requestApply(v.fixId(), P);
        when(ad.commitments(any(), any())).thenReturn(List.of(commit(7001, "250000.00", "MS Отгрузка №5 · izoh")));   // Adesk'da o'zgardi
        svc.onTelegram(v.fixId(), true, admin, TG, 77);
        verify(ad, never()).removeCommitment(anyLong());
        assertEquals(McpFix.FAILED, svc.status(v.fixId()).status());
    }

    /** 3.10-4: Adesk'da qo'lda kiritilgan, bog'lanmagan начисление MCP orqali o'chirilmaydi. */
    @Test
    void manualUnlinkedCommitmentIsRefused() throws Exception {
        when(ad.commitments(any(), any())).thenReturn(List.of(commit(7002, "5000.00", "Ижара олдиндан")));
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> svc.preview("remove_adesk_record", json("{\"commitments\":[7002]}"), null, P));
        assertTrue(e.getMessage().contains("qo'lda"), e.getMessage());
    }

    @Test
    void unknownCommitmentIsRefused() {
        when(ad.commitments(any(), any())).thenReturn(List.of());
        assertThrows(IllegalArgumentException.class, () -> svc.preview("remove_adesk_record", json("{\"commitments\":[7003]}"), null, P));
    }

    /** 3.10-5: align — entity bog'lanishdagi hujjat turi bilan bir xil va pul hujjati bo'lishi shart (MoySklad PUT yo'liga qo'shiladi). */
    @Test
    void alignChecksTheEntity() {
        money.add(AdeskLink.builder().kind(AdeskLink.MONEY).msKey("m1").adeskId(143916286L).msType("paymentout").origin(AdeskLink.FROM_AD)
                .status(AdeskLink.OK).build());
        for (String bad : new String[]{"paymentin", "../organization", "demand"}) {
            IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                    () -> svc.preview("align", json("{\"entity\":\"" + bad + "\",\"msId\":\"m1\",\"direction\":\"adesk_to_ms\"}"), null, P), bad);
            assertTrue(e.getMessage().contains("entity"), e.getMessage());
        }
        verifyNoInteractions(msr);
    }
}
