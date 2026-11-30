package uz.kassa.service.adesk;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;
import uz.kassa.config.AppProps;
import uz.kassa.service.SettingsService;

import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * B2.1 (E10): yagona ishlovchi nusxa. 27–28.10 va 28.11 da kompyuterdagi nusxa haqiqiy Adesk tokeni bilan ishlab, minglab takror
 * yaratgan. Endi .env ADESK_HOST (server nomi) host'ning /etc/hostname bilan mos kelmasa (yoki kiritilmagan bo'lsa) Adesk'ka umuman
 * so'rov ketmaydi. Konteyner ichidagi hostname har qayta yaratishda o'zgaradi — shuning uchun host fayli o'qiladi.
 */
class AdeskHostGuardTest {

    @TempDir Path dir;

    AdeskConfig cfg(String adeskHost, String machine) throws Exception {
        AppProps props = new AppProps();
        props.getAdesk().setHost(adeskHost);
        Path f = dir.resolve("host_hostname");
        if (machine != null) Files.writeString(f, machine + "\n");
        props.getAdesk().setHostFile(f.toString());
        SettingsService s = mock(SettingsService.class);
        when(s.get(anyString())).thenReturn(Optional.empty());
        return new AdeskConfig(s, props);
    }

    @Test
    void sameMachineIsAllowed() throws Exception {
        assertNull(cfg("nsb-prod", "nsb-prod").hostGuard());
        assertNull(cfg(" NSB-Prod ", "nsb-prod").hostGuard(), "katta-kichik harf va bo'shliq farq qilmaydi");
    }

    @Test
    void otherMachineIsRefused() throws Exception {
        String why = cfg("nsb-prod", "docker-desktop").hostGuard();
        assertNotNull(why);
        assertTrue(why.contains("nsb-prod") && why.contains("docker-desktop"), why);
    }

    @Test
    void missingSettingIsRefusedAndNamesThisMachine() throws Exception {
        String why = cfg("", "nsb-prod").hostGuard();
        assertNotNull(why, "ADESK_HOST yo'q — Adesk ishlamaydi (user qarori 2026-11-29)");
        assertTrue(why.contains("ADESK_HOST") && why.contains("nsb-prod"), why);
    }

    @Test
    void unreadableHostFileIsRefused() throws Exception {
        String why = cfg("nsb-prod", null).hostGuard();
        assertNotNull(why);
        assertTrue(why.contains("/etc/hostname"), why);
    }

    @Test
    @SuppressWarnings("unchecked")
    void noRequestLeavesTheWrongMachine() throws Exception {
        AdeskConfig c = cfg("nsb-prod", "docker-desktop");
        AdeskConfig spy = spy(c);
        doReturn("tok").when(spy).token();
        AdeskHttp http = new AdeskHttp(spy);
        HttpClient client = mock(HttpClient.class);
        ReflectionTestUtils.setField(http, "http", client);
        AdeskHttp.AdeskException e = assertThrows(AdeskHttp.AdeskException.class, () -> http.get("transactions", Map.of()));
        assertTrue(e.fatal, "yurish shu zahoti to'xtaydi");
        assertTrue(e.hostGuard(), "ogohlantirish xabari yuborilmaydi — bu server emas");
        assertThrows(AdeskHttp.AdeskException.class, () -> http.postForm("commitment", Map.of("a", "1"), false));
        verify(client, never()).send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class));
    }
}
