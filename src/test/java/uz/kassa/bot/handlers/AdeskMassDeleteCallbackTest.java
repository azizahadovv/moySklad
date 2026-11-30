package uz.kassa.bot.handlers;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import uz.kassa.bot.Sender;
import uz.kassa.bot.Session;
import uz.kassa.domain.AppUser;
import uz.kassa.domain.Role;
import uz.kassa.repo.AdeskLinkRepo;
import uz.kassa.service.AppVersion;
import uz.kassa.service.AuditService;
import uz.kassa.service.adesk.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** B2.7: «✅ Ha, o'chirilsin» tugmasi (a:addly:MONEY.30,COMMIT.25) — tasdiq vaqt bilan saqlanadi va to'liq sinxron boshlanadi. */
class AdeskMassDeleteCallbackTest {

    AdeskConfig cfg;
    AdeskRunner runner;
    Sender sender;
    AdeskHandler h;
    AppUser admin;

    @BeforeEach
    void setUp() {
        cfg = mock(AdeskConfig.class);
        runner = mock(AdeskRunner.class);
        sender = mock(Sender.class);
        h = new AdeskHandler(sender, cfg, runner, mock(AdeskHttp.class), mock(AdeskMsReader.class), mock(AdeskSyncService.class),
                mock(AdeskLinkRepo.class), mock(AuditService.class), mock(AdeskAccountMapper.class), mock(AdeskReverseService.class),
                mock(AppVersion.class), mock(AdeskFixService.class), mock(uz.kassa.mcp.McpOAuthService.class), mock(AdeskMcpPanel.class),
                mock(AdeskOpeningService.class), mock(AdeskCatTableService.class));
        admin = AppUser.builder().id(1L).role(Role.SUPERADMIN).build();
    }

    @Test
    void approvalIsStoredWithTimeAndFullRunStarts() {
        when(runner.requestRun(true, 10L)).thenReturn(true);
        long before = System.currentTimeMillis();
        assertTrue(h.adminCallback(admin, new Session(), "addly", "MONEY.30,COMMIT.25", 10L, 5));
        verify(cfg).set(eq(AdeskSyncService.MASS_OK + "MONEY"), argThat(v -> v.startsWith("30|") && Long.parseLong(v.substring(3)) >= before));
        verify(cfg).set(eq(AdeskSyncService.MASS_OK + "COMMIT"), argThat(v -> v.startsWith("25|")));
        verify(runner).requestRun(true, 10L);
    }

    @Test
    void unknownKindIsIgnored() {
        h.adminCallback(admin, new Session(), "addly", "ACCOUNT.999", 10L, 5);
        verify(cfg, never()).set(anyString(), anyString());
        verify(runner, never()).requestRun(anyBoolean(), anyLong());
    }

    @Test
    void declineChangesNothing() {
        h.adminCallback(admin, new Session(), "addln", "", 10L, 5);
        verify(cfg, never()).set(anyString(), anyString());
        verify(sender).edit(eq(10L), eq(5), contains("Bekor qilindi"));
    }

    @Test
    void onlySuperAdminMayApprove() {
        AppUser bux = AppUser.builder().id(2L).role(Role.BUXGALTER).build();
        h.adminCallback(bux, new Session(), "addly", "MONEY.30", 10L, 5);
        verify(cfg, never()).set(anyString(), anyString());
    }

    /** 2026-11-30: MoySklad'ni ommaviy qayta yozish tasdig'i (a:addly:MSFIX.12) — xuddi o'chirishdagidek, son va vaqt bilan. */
    @Test
    void msRewriteApprovalIsStoredAndFullRunStarts() {
        when(runner.requestRun(true, 10L)).thenReturn(true);
        h.adminCallback(admin, new Session(), "addly", "MSFIX.12", 10L, 5);
        verify(cfg).set(eq(AdeskSyncService.MASS_OK + "MSFIX"), argThat((String v) -> v.startsWith("12|")));
        verify(runner).requestRun(true, 10L);
    }

    @Test
    void msRewriteRejectionSaysNothingWasChanged() {
        h.adminCallback(admin, new Session(), "addln", "MSFIX", 10L, 5);
        verify(sender).edit(eq(10L), eq(5), argThat((String t) -> t.contains("MoySklad'da hech narsa o'zgartirilmadi")));
    }
}
