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
        when(fixes.save(any())).thenAnswer(inv -> { McpFix f = inv.getArgument(0); store.put(f.getId(), f); return f; });
        when(fixes.findById(anyString())).thenAnswer(inv -> Optional.ofNullable(store.get(inv.<String>getArgument(0))));
        when(links.findByKind(AdeskLink.MONEY)).thenReturn(money);
        when(links.findByKind(AdeskLink.ACCOUNT)).thenReturn(account);
        when(links.findByKindAndAdeskId(eq(AdeskLink.MONEY), anyLong())).thenAnswer(inv ->
                money.stream().filter(l -> Objects.equals(l.getAdeskId(), inv.getArgument(1))).toList());
        when(links.save(any())).thenAnswer(inv -> inv.getArgument(0));
        when(users.findById(5L)).thenReturn(Optional.of(admin));
        when(sender.sendId(anyLong(), anyString(), any())).thenReturn(77);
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
}
