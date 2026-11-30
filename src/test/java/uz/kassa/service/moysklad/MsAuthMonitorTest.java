package uz.kassa.service.moysklad;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import uz.kassa.config.AppProps;
import uz.kassa.domain.Role;
import uz.kassa.service.NotificationService;
import uz.kassa.service.NotifySwitches;

import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** B1: birinchi 401 da SuperAdmin'ga darhol, keyin soatiga bir marta (tiklanguncha); tiklanganda bitta «✅». */
class MsAuthMonitorTest {

    static final long MIN = 60_000L;
    NotificationService notify;
    MsAuthMonitor mon;
    AtomicLong now;

    @BeforeEach
    void setUp() {
        notify = mock(NotificationService.class);
        mon = new MsAuthMonitor(notify, new AppProps());
        now = new AtomicLong(1_764_400_000_000L);   // 2026-11-29 atrofi
        mon.clock = now::get;
    }

    private String lastText() {
        ArgumentCaptor<String> t = ArgumentCaptor.forClass(String.class);
        verify(notify, atLeastOnce()).toRole(eq(NotifySwitches.TEXNIK_OGOH), eq(Role.SUPERADMIN), t.capture(), isNull());
        return t.getValue();
    }

    @Test
    void firstFailureAlertsAtOnce() {
        mon.on(new MsAuthEvent(false, 401, "https://ms.test/entity/cashin?limit=100"));
        String t = lastText();
        assertTrue(t.contains("MoySklad tokeni ishlamayapti — sinxron to'xtadi"), t);
        assertTrue(t.contains("401"), t);
    }

    @Test
    void repeatsHourlyNotOnEveryRequest() {
        mon.on(new MsAuthEvent(false, 401, "u"));
        for (int i = 1; i <= 59; i++) { now.addAndGet(MIN); mon.on(new MsAuthEvent(false, 401, "u")); }
        verify(notify, times(1)).toRole(anyString(), any(), anyString(), any());
        now.addAndGet(MIN);   // 60 daqiqa o'tdi
        mon.on(new MsAuthEvent(false, 401, "u"));
        verify(notify, times(2)).toRole(anyString(), any(), anyString(), any());
    }

    @Test
    void recoveryIsAnnouncedOnce() {
        mon.on(new MsAuthEvent(false, 401, "u"));
        now.addAndGet(5 * MIN);
        mon.on(new MsAuthEvent(true, 200, "u"));
        assertTrue(lastText().startsWith("✅"), lastText());
        mon.on(new MsAuthEvent(true, 200, "u"));
        verify(notify, times(2)).toRole(anyString(), any(), anyString(), any());
        assertFalse(mon.failing());
    }

    /**
     * 403 bitta bo'limda qolib ketdi (har 30 soniyada sinxron yiqiladi): 2 soatda faqat soatlik eslatmalar, «✅» yo'q.
     * Boshqa bo'limlarning 200 javobi monitorga yetib kelmaydi — buni MoySkladAuthTest
     * (partialForbiddenIsNotReportedAsRecoveredByAnotherEndpoint) qo'riqlaydi.
     */
    @Test
    void stuckForbiddenRemindsHourlyWithoutFalseRecovery() {
        for (int i = 0; i <= 240; i++) {   // 2 soat, har 30 soniya
            mon.on(new MsAuthEvent(false, 403, "https://ms.test/entity/retaildemand?limit=100"));
            now.addAndGet(30_000);
        }
        ArgumentCaptor<String> t = ArgumentCaptor.forClass(String.class);
        verify(notify, times(3)).toRole(anyString(), any(), t.capture(), any());   // 0, 60, 120 daqiqa
        assertTrue(t.getAllValues().stream().noneMatch(s -> s.startsWith("✅")));
        assertTrue(mon.failing());
    }

    @Test
    void forbiddenNamesTheEndpoint() {
        mon.on(new MsAuthEvent(false, 403, "https://ms.test/entity/retaildemand?limit=100&filter=x"));
        String t = lastText();
        assertTrue(t.contains("403") && t.contains("entity/retaildemand"), t);
        assertFalse(t.contains("filter="), "so'rov parametrlari ko'rsatilmaydi");
        // 403 — faqat shu bo'lim to'xtaydi (2026-11-29 user qarori): «sinxron to'xtadi» yolg'on bo'lardi
        assertTrue(t.contains("bo'limi to'xtadi") && t.contains("qolgan bo'limlar ishlayapti"), t);
        assertFalse(t.contains("sinxron to'xtadi"), t);
    }
}
