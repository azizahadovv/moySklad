package uz.kassa.service.adesk;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import uz.kassa.bot.Sender;
import uz.kassa.repo.AppUserRepo;
import uz.kassa.service.NotifySwitches;
import uz.kassa.webapp.ExcelReportService;

import java.time.LocalTime;
import java.time.ZoneId;
import java.util.Optional;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** B2.1: jadval bo'yicha yurish (tick) boshqa mashinada (ADESK_HOST mos emas) hech narsa boshlamaydi va hech kimga yozmaydi. */
class AdeskRunnerTickTest {

    AdeskConfig cfg;
    AdeskSyncService sync;
    AdeskCheckService check;
    Sender sender;
    AdeskRunner runner;

    @BeforeEach
    void setUp() {
        cfg = mock(AdeskConfig.class);
        sync = mock(AdeskSyncService.class);
        check = mock(AdeskCheckService.class);
        sender = mock(Sender.class);
        when(cfg.enabled()).thenReturn(true);
        when(cfg.hasToken()).thenReturn(true);
        when(cfg.zone()).thenReturn(ZoneId.of("Asia/Tashkent"));
        when(cfg.reportTime()).thenReturn(LocalTime.MIN);   // hisobot vaqti o'tgan — to'liq sinxron navbati
        when(cfg.get(anyString())).thenReturn(Optional.empty());
        when(cfg.intervalMin()).thenReturn(10);
        runner = new AdeskRunner(cfg, sync, check, sender, mock(AppUserRepo.class), mock(NotifySwitches.class),
                mock(ExcelReportService.class), mock(AdeskCleanupService.class));
    }

    /** 2026-12-03: korrektirovka va boshlang'ich qoldiq hisoblagichlari xulosada ko'rinadi («O'zgarish yo'q» demaydi). */
    @Test
    void summaryShowsCorrectionAndOpeningCounters() {
        AdeskRun r = new AdeskRun(true, java.time.LocalDateTime.now(ZoneId.of("Asia/Tashkent")), new java.util.concurrent.atomic.AtomicBoolean(false));
        r.stage = "tugadi";
        r.inc("adj.removed");
        r.inc("adj.updated");
        r.inc("acc.openingDiff");
        r.inc("acc.openingShift");
        String s = runner.summary(r);
        org.junit.jupiter.api.Assertions.assertFalse(s.contains("O'zgarish yo'q"), s);
        org.junit.jupiter.api.Assertions.assertTrue(s.contains("Korrektirovka") && s.contains("1 o'chirildi") && s.contains("1 yangilandi"), s);
        org.junit.jupiter.api.Assertions.assertTrue(s.contains("qoldiq farqi") && s.contains("qoldiq surildi"), s);
    }

    @Test
    void otherMachineDoesNothing() {
        when(cfg.hostGuard()).thenReturn("Bu nusxa Adesk'ni boshqarmaydi: ADESK_HOST=nsb-prod, bu mashina — docker-desktop.");
        ReflectionTestUtils.invokeMethod(runner, "tick");
        verifyNoInteractions(sync, check, sender);
        verify(cfg, never()).set(anyString(), anyString());   // REPORT_SENT ham yozilmaydi
    }

    @Test
    void ownMachineRuns() {
        when(cfg.hostGuard()).thenReturn(null);
        ReflectionTestUtils.invokeMethod(runner, "tick");
        verify(sync).run(any());
    }
}
