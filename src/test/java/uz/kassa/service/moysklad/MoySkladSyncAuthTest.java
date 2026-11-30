package uz.kassa.service.moysklad;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import uz.kassa.config.AppProps;
import uz.kassa.repo.ClickAccountRepo;
import uz.kassa.repo.OperationRepo;
import uz.kassa.service.LedgerService;
import uz.kassa.service.NotificationService;
import uz.kassa.service.NotifySwitches;
import uz.kassa.service.SettingsService;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * B1 (AUDIT 3.3-1/2/3): sinxron va reconcile xatoni ichida yutib «ok» qaytarardi (Jobs jobOk — «10 marta xato» signali
 * hech qachon ishlamagan), to'liq qayta yuklash esa chala bo'lsa ham «✅ tugadi» deb watermark'ni surardi.
 */
class MoySkladSyncAuthTest {

    MoySkladClient client;
    LedgerService ledger;
    OperationRepo opRepo;
    SettingsService settings;
    SyncSupport sup;
    MoySkladDocApplier applier;
    NotificationService notify;
    MoySkladSyncService svc;

    @BeforeEach
    void setUp() {
        client = mock(MoySkladClient.class);
        ledger = mock(LedgerService.class);
        opRepo = mock(OperationRepo.class);
        settings = mock(SettingsService.class);
        sup = mock(SyncSupport.class);
        applier = mock(MoySkladDocApplier.class);
        notify = mock(NotificationService.class);
        when(client.currentToken()).thenReturn("tok");
        when(settings.get(anyString())).thenReturn(Optional.empty());
        when(settings.get("moysklad.lastSync")).thenReturn(Optional.of("2026-11-28T09:40:00"));
        when(sup.epoch()).thenReturn(LocalDate.of(2026, 9, 1));
        AppProps props = new AppProps();
        svc = new MoySkladSyncService(client, ledger, mock(ClickAccountRepo.class), opRepo, settings,
                notify, mock(NotifySwitches.class), props, sup, applier);
    }

    private void allListsEmpty() {
        when(client.fetchSales(anyString(), any())).thenReturn(List.of());
        when(client.fetchDrawerCashouts(any())).thenReturn(List.of());
        when(client.fetchCashins(any())).thenReturn(List.of());
        when(client.fetchPaymentsIn(any())).thenReturn(List.of());
        when(client.fetchCashouts(any())).thenReturn(List.of());
        when(client.fetchPaymentsOut(any())).thenReturn(List.of());
    }

    /**
     * Eski M4 bloki: muvaffaqiyatli sinxrondan keyin «oxirgi soatda 401/403 bo'lgan» bo'lsa «token HUQUQI yetmayapti» yuborardi —
     * token tiklangan zahoti, MsAuthMonitor'ning «✅ tiklandi» xabari yonida soxta ogohlantirish. Endi xabarlarni faqat monitor beradi.
     */
    @Test
    void successRightAfterRecoverySendsNoStalePermissionWarning() {
        allListsEmpty();
        when(client.last403At()).thenReturn(System.currentTimeMillis() - 60_000);
        when(client.last403Url()).thenReturn("https://ms.test/entity/cashin");
        svc.sync();
        verifyNoInteractions(notify);
    }

    @Test
    void syncFailureIsRaisedAndWatermarkStays() {
        when(client.fetchSales(eq("retaildemand"), any())).thenThrow(new MsAuthException(401, "https://ms.test/entity/retaildemand"));
        assertThrows(MsAuthException.class, () -> svc.sync(), "Jobs jobFail chaqirishi uchun xato tashqariga chiqadi");
        verify(settings, never()).set(eq("moysklad.lastSync"), anyString());
        verify(settings, never()).set(eq(MoySkladSyncService.LAST_OK_KEY), anyString());
    }

    @Test
    void successfulSyncRecordsTimeAndDocumentCount() {
        when(client.fetchSales(anyString(), any())).thenReturn(List.of());
        when(client.fetchDrawerCashouts(any())).thenReturn(List.of());
        when(client.fetchCashins(any())).thenReturn(List.of(
                exp("a", "00001", LocalDate.of(2026, 11, 29), 100),
                exp("b", "00002", LocalDate.of(2026, 11, 29), 200)));
        when(client.fetchPaymentsIn(any())).thenReturn(List.of());
        when(client.fetchCashouts(any())).thenReturn(List.of());
        when(client.fetchPaymentsOut(any())).thenReturn(List.of());
        svc.sync();
        verify(settings).set(eq("moysklad.lastSync"), anyString());
        verify(settings).set(eq(MoySkladSyncService.LAST_OK_KEY), endsWith("|2"));
    }

    @Test
    void reconcileFailureIsRaised() {
        when(client.fetchDocsByMoment(anyString(), any(), any())).thenThrow(new MsAuthException(401, "x"));
        assertThrows(MsAuthException.class, () -> svc.reconcile());
    }

    @Test
    void fullReloadChecksTokenBeforeWipingAnything() {
        when(client.testToken("tok")).thenReturn(false);
        assertEquals(-2, svc.fullReload());
        verify(ledger, never()).wipeAllFinancialData();
    }

    @Test
    void partialFullReloadIsNotReportedAsDoneAndKeepsWatermark() {
        when(client.testToken("tok")).thenReturn(true);
        when(opRepo.findByStatusAndType(any(), any())).thenReturn(List.of());
        when(client.fetchDocsByMoment(eq("cashin"), any(), any())).thenReturn(List.of(
                exp("a", "00001", LocalDate.of(2026, 9, 2), 100)));
        when(applier.applyIncome(any(), any(), anyString(), any())).thenReturn(true);
        when(client.fetchDocsByMoment(eq("paymentin"), any(), any())).thenThrow(new IllegalStateException("MoySklad HTTP 503: down"));
        MoySkladSyncService.ReloadIncompleteException e =
                assertThrows(MoySkladSyncService.ReloadIncompleteException.class, () -> svc.fullReload());
        assertEquals(1, e.loaded(), "nechta hujjat yuklangani xabarda");
        assertTrue(e.getMessage().contains("chala"), e.getMessage());
        verify(settings, never()).set(eq("moysklad.lastSync"), anyString());
    }

    static MoySkladClient.MsExpense exp(String id, String no, LocalDate d, long tiyin) {
        return new MoySkladClient.MsExpense(id, no, d, tiyin, "", "", "", "", "", "", "", 1, true, "");
    }

    /* ==================== 403 — faqat o'sha bo'lim (2026-11-29 user qarori) ==================== */

    @Test
    void forbiddenEntityStopsAloneOthersKeepSyncing() {
        allListsEmpty();
        when(client.fetchSales(eq("retaildemand"), any())).thenThrow(new MsAuthException(403, "https://ms.test/entity/retaildemand"));
        when(client.fetchCashins(any())).thenReturn(List.of(exp("a", "01307", LocalDate.of(2026, 11, 28), 1_900_000_00L)));
        assertDoesNotThrow(() -> svc.sync());
        verify(applier).applyIncome(any(), any(), eq("ci:a"), any());
        verify(settings).set(eq("moysklad.lastSync"), anyString());
        verify(settings).set(MoySkladSyncService.LAG_KEY + "retaildemand", "2026-11-28T09:40:00");   // o'z joyidan davom etadi
        verify(settings, never()).set(eq(MoySkladSyncService.LAST_OK_KEY), anyString());   // to'liq muvaffaqiyat emas
        verify(settings).set(MoySkladSyncService.FORBIDDEN_KEY, "retaildemand");
    }

    @Test
    void forbiddenEntityResumesFromItsOwnWatermarkAndClearsIt() {
        allListsEmpty();
        when(settings.get(MoySkladSyncService.LAG_KEY + "retaildemand")).thenReturn(Optional.of("2026-11-20T08:00:00"));
        svc.sync();
        verify(client).fetchSales(eq("retaildemand"), eq(LocalDateTime.of(2026, 11, 20, 8, 0).minusMinutes(2)));
        verify(client).fetchSales(eq("retailsalesreturn"), eq(LocalDateTime.of(2026, 11, 28, 9, 40).minusMinutes(2)));
        verify(settings).set(MoySkladSyncService.LAG_KEY + "retaildemand", "");
        verify(settings).set(MoySkladSyncService.FORBIDDEN_KEY, "");
        verify(settings).set(eq(MoySkladSyncService.LAST_OK_KEY), anyString());
    }

    @Test
    void unauthorizedStillStopsEverything() {
        when(client.fetchSales(eq("retaildemand"), any())).thenThrow(new MsAuthException(401, "x"));
        assertThrows(MsAuthException.class, () -> svc.sync());
        verify(client, never()).fetchCashins(any());
        verify(settings, never()).set(anyString(), anyString());
    }

    @Test
    void reconcileSkipsForbiddenEntityWithoutStorno() {
        when(client.fetchDocsByMoment(anyString(), any(), any())).thenReturn(List.of());
        when(client.fetchDocsByMoment(eq("paymentin"), any(), any())).thenThrow(new MsAuthException(403, "https://ms.test/entity/paymentin"));
        when(client.fetchSalesByMoment(anyString(), any(), any())).thenReturn(List.of());
        when(client.fetchDrawerCashoutsByMoment(any(), any())).thenReturn(List.of());
        when(opRepo.findByOpDateBetweenAndMoyskladIdStartingWith(any(), any(), anyString())).thenReturn(List.of());
        assertDoesNotThrow(() -> svc.reconcile());
        verify(opRepo, never()).findByOpDateBetweenAndMoyskladIdStartingWith(any(), any(), eq("pi:"));   // o'qilmagan bo'lim — storno yo'q
        verify(opRepo).findByOpDateBetweenAndMoyskladIdStartingWith(any(), any(), eq("ci:"));             // qolganlari ishlaydi
    }

    @Test
    void fullReloadWithForbiddenEntityIsIncomplete() {
        when(client.testToken("tok")).thenReturn(true);
        when(opRepo.findByStatusAndType(any(), any())).thenReturn(List.of());
        when(client.fetchDocsByMoment(anyString(), any(), any())).thenReturn(List.of());
        when(client.fetchSalesByMoment(anyString(), any(), any())).thenReturn(List.of());
        when(client.fetchSalesByMoment(eq("retaildemand"), any(), any())).thenThrow(new MsAuthException(403, "https://ms.test/entity/retaildemand"));
        when(client.fetchDrawerCashoutsByMoment(any(), any())).thenReturn(List.of());
        when(opRepo.findByOpDateBetweenAndMoyskladIdStartingWith(any(), any(), anyString())).thenReturn(List.of());
        MoySkladSyncService.ReloadIncompleteException e =
                assertThrows(MoySkladSyncService.ReloadIncompleteException.class, () -> svc.fullReload());
        assertTrue(e.getMessage().contains("retaildemand"), e.getMessage());
        verify(settings, never()).set(eq("moysklad.lastSync"), anyString());
    }

    @Test
    void lastOkLineIsRedAfterSixtyMinutes() {
        LocalDateTime now = LocalDateTime.of(2026, 11, 29, 19, 30);
        String fresh = MoySkladSyncService.lastOkLine("2026-11-29T19:00:00|12", now);
        assertTrue(fresh.startsWith("🟢"), fresh);
        assertTrue(fresh.contains("29.11 19:00") && fresh.contains("12 ta hujjat"), fresh);
        String stale = MoySkladSyncService.lastOkLine("2026-11-28T09:50:00|476", now);
        assertTrue(stale.startsWith("🔴"), stale);
        assertTrue(MoySkladSyncService.lastOkLine("", now).startsWith("🔴"));
        assertTrue(MoySkladSyncService.lastOkLine("2026-11-29T18:30:00|1", now).startsWith("🟢"), "aynan 60 daqiqa — hali yashil");
        assertTrue(MoySkladSyncService.lastOkLine("2026-11-29T18:29:00|1", now).startsWith("🔴"), "61 daqiqa — qizil");
    }
}
