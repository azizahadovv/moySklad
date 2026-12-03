package uz.kassa.service.adesk;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * 2026-12-03: 🤖 adesk_check 1–3 daqiqa yurardi va MCP so'rovi uni kutib qolardi — claude.ai «502 Bad Gateway». Endi tekshiruv fon
 * ishida (bir vaqtda bitta), natija 10 daqiqa saqlanadi, xato va osilish aniq qaytadi.
 */
class AdeskCheckJobTest {

    static final AdeskCheckService.Result OK = new AdeskCheckService.Result("<b>✅ тенг</b>", List.of(), true, "✅ тенг");

    AdeskCheckService check;
    AdeskRunner runner;
    AdeskCheckJob job;

    @BeforeEach
    void setUp() {
        check = mock(AdeskCheckService.class);
        runner = mock(AdeskRunner.class);
        job = new AdeskCheckJob(check, runner);
    }

    @Test
    void slowCheckReturnsPreparingThenTheResult() throws Exception {
        CountDownLatch gate = new CountDownLatch(1);
        when(check.check()).thenAnswer(inv -> { gate.await(); return OK; });
        try {
            job.waitMs = 50;
            AdeskCheckJob.Outcome first = assertTimeoutPreemptively(Duration.ofSeconds(2), () -> job.get(false), "so'rov kutib qolmaydi");
            assertNull(first.result());
            assertTrue(first.state().running());
        } finally { gate.countDown(); }
        job.awaitBackground();
        AdeskCheckJob.Outcome second = job.get(false);
        assertSame(OK, second.result());
        assertNotNull(second.builtAt());
        verify(check, times(1)).check();
    }

    /** Ish yurayotganda kelgan so'rovlar (refresh ham) ikkinchi tekshiruvni boshlamaydi. */
    @Test
    void callsWhileRunningShareOneRun() throws Exception {
        CountDownLatch gate = new CountDownLatch(1);
        when(check.check()).thenAnswer(inv -> { gate.await(); return OK; });
        try {
            job.waitMs = 20;
            assertTimeoutPreemptively(Duration.ofSeconds(3), () -> { job.get(false); job.get(false); job.get(true); });
        } finally { gate.countDown(); }
        job.awaitBackground();
        verify(check, times(1)).check();
    }

    /** Yiqilgan tekshiruv xatosi qaytadi va o'zi qayta boshlanmaydi; refresh=true qayta boshlaydi. */
    @Test
    void failureIsReturnedAndRefreshRestarts() throws Exception {
        when(check.check()).thenThrow(new IllegalStateException("MoySklad HTTP 429")).thenReturn(OK);
        job.waitMs = 2000;
        IllegalStateException e = assertThrows(IllegalStateException.class, () -> job.get(false));
        assertTrue(e.getMessage().contains("429"), e.getMessage());
        assertThrows(IllegalStateException.class, () -> job.get(false));
        verify(check, times(1)).check();
        assertSame(OK, job.get(true).result());
    }

    /** maxRun dan uzoq yurgan tekshiruv bekor qilinadi — so'ragan odam xato oladi. */
    @Test
    void stuckRunIsCancelledAfterMaxRuntime() throws Exception {
        CountDownLatch never = new CountDownLatch(1);
        when(check.check()).thenAnswer(inv -> { never.await(); return OK; });
        try {
            job.waitMs = 0;
            job.maxRun = Duration.ofMillis(100);
            assertNull(assertTimeoutPreemptively(Duration.ofSeconds(2), () -> job.get(false)).result());
            Thread.sleep(300);
            IllegalStateException e = assertThrows(IllegalStateException.class, () -> job.get(false));
            assertTrue(e.getMessage().contains("vaqt tugadi"), e.getMessage());
        } finally { never.countDown(); }
    }

    /** Sinxron yurayotganda yangi tekshiruv boshlanmaydi (avvalgidek). */
    @Test
    void doesNotStartWhileSyncRuns() {
        when(runner.running()).thenReturn(true);
        when(runner.status()).thenReturn("otgruzka 120/400");
        IllegalStateException e = assertThrows(IllegalStateException.class, () -> job.get(false));
        assertTrue(e.getMessage().contains("Sinxron yurmoqda"), e.getMessage());
        verify(check, never()).check();
    }
}
