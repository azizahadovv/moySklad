package uz.kassa.service.adesk;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import uz.kassa.bot.Sender;
import uz.kassa.config.AppProps;
import uz.kassa.domain.AppUser;
import uz.kassa.domain.Role;
import uz.kassa.repo.AdeskLinkRepo;
import uz.kassa.repo.AppUserRepo;
import uz.kassa.repo.McpFixRepo;
import uz.kassa.service.AuditService;
import uz.kassa.service.NotifySwitches;
import uz.kassa.service.moysklad.MoySkladClient;
import uz.kassa.webapp.ExcelReportService;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** F5 / Q12: verify_only (test bot) — Adesk rejadagi sinxroni va 🤖 MCP tuzatishini bajarish ishlamaydi. */
class AdeskVerifyOnlyTest {

    private static AdeskConfig cfg(boolean verifyOnly) {
        AdeskConfig cfg = mock(AdeskConfig.class);
        when(cfg.verifyOnly()).thenReturn(verifyOnly);
        when(cfg.enabled()).thenReturn(true);
        when(cfg.hasToken()).thenReturn(true);
        return cfg;
    }

    @Test void runnerTickDoesNothing() {
        AdeskConfig cfg = cfg(true);
        AdeskSyncService sync = mock(AdeskSyncService.class);
        AdeskCheckService check = mock(AdeskCheckService.class);
        Sender sender = mock(Sender.class);
        AdeskCleanupService cleanup = mock(AdeskCleanupService.class);
        AdeskRunner r = new AdeskRunner(cfg, sync, check, sender, mock(AppUserRepo.class), mock(NotifySwitches.class),
                mock(ExcelReportService.class), cleanup);

        r.tick();

        verify(cfg, never()).enabled();      // birinchi tekshiruvgacha ham yetmaydi
        verify(cfg, never()).hostGuard();
        verifyNoInteractions(sync, check, sender, cleanup);
    }

    @Test void fixApplyRejected() {
        AdeskConfig cfg = cfg(true);
        McpFixRepo fixes = mock(McpFixRepo.class);
        AdeskRunner runner = mock(AdeskRunner.class);
        Sender sender = mock(Sender.class);
        AdeskFixService svc = new AdeskFixService(fixes, mock(AdeskLinkRepo.class), mock(AdeskClient.class),
                mock(AdeskSyncService.class), runner, mock(MoySkladClient.class), mock(AdeskMsReader.class),
                mock(AppUserRepo.class), sender, mock(NotifySwitches.class), mock(AuditService.class), cfg, new ObjectMapper());

        // MCP adesk_fix_apply — Telegram'ga tasdiq so'rovi ham ketmaydi (IllegalArgumentException — MCP xabari)
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, () -> svc.requestApply("f1", null));
        assertEquals(AppProps.VERIFY_ONLY_TEXT, ex.getMessage());
        // allaqachon kutayotgan tuzatishning ✅ tugmasi — bajarilmaydi
        AppUser sa = AppUser.builder().id(1L).role(Role.SUPERADMIN).fullName("SA").build();
        svc.onTelegram("f1", true, sa, 10L, 5);

        verify(sender).send(10L, AppProps.VERIFY_ONLY_TEXT);
        verifyNoInteractions(fixes, runner);
    }
}
