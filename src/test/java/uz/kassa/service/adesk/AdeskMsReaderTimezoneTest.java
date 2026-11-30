package uz.kassa.service.adesk;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;
import uz.kassa.config.AppProps;
import uz.kassa.service.SettingsService;
import uz.kassa.service.moysklad.MoySkladClient;
import uz.kassa.service.moysklad.MoySkladHttp;

import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * B6.2 (AUDIT 4.1-30, E5): Adesk yo'lida MoySklad «moment» (Moskva vaqti) Toshkent kuniga o'giriladi. Moskva 06.10 23:30 = Toshkent
 * 07.10 01:30 — Adesk'ka 07.10 bo'lib boradi; kun filtri ham Toshkent kuni bo'yicha (00:00 Toshkent = 22:00 Moskva, oldingi kun).
 */
class AdeskMsReaderTimezoneTest {

    @Test
    @SuppressWarnings("unchecked")
    void momentIsTakenAsTashkentDay() throws Exception {
        SettingsService settings = mock(SettingsService.class);
        when(settings.get("moysklad.token")).thenReturn(Optional.of("t"));
        AppProps props = new AppProps();
        props.getMoysklad().setBaseUrl("https://ms.test");
        MoySkladHttp http = new MoySkladHttp(props, settings);
        HttpClient client = mock(HttpClient.class);
        HttpResponse<byte[]> ok = mock(HttpResponse.class);
        when(ok.statusCode()).thenReturn(200);
        when(ok.headers()).thenReturn(HttpHeaders.of(Map.of(), (a, b) -> true));
        String org = "{\"meta\":{\"href\":\"https://ms.test/entity/organization/org-1\"}}";
        when(ok.body()).thenReturn(("{\"meta\":{},\"rows\":["
                + "{\"id\":\"late\",\"name\":\"02100\",\"moment\":\"2026-10-06 23:30:00.000\",\"sum\":100,\"organization\":" + org + "},"
                + "{\"id\":\"early\",\"name\":\"02101\",\"moment\":\"2026-10-06 21:59:00.000\",\"sum\":100,\"organization\":" + org + "}"
                + "]}").getBytes(StandardCharsets.UTF_8));
        when(client.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class))).thenReturn(ok);
        ReflectionTestUtils.setField(http, "http", client);
        AdeskMsReader msr = new AdeskMsReader(new MoySkladClient(props, http));

        List<AdeskMsReader.MsMoneyDoc> docs = msr.moneyDocs("cashout", LocalDate.of(2026, 10, 7), LocalDate.of(2026, 10, 7), null, Map.of());

        Map<String, LocalDate> day = new HashMap<>();
        docs.forEach(d -> day.put(d.id(), d.date()));
        assertEquals(LocalDate.of(2026, 10, 7), day.get("late"), "Moskva 23:30 — Toshkentda ertasi kun 01:30");
        assertEquals(LocalDate.of(2026, 10, 6), day.get("early"), "Moskva 21:59 — Toshkentda 23:59, o'sha kun");

        ArgumentCaptor<HttpRequest> req = ArgumentCaptor.forClass(HttpRequest.class);
        verify(client, atLeastOnce()).send(req.capture(), any(HttpResponse.BodyHandler.class));
        String q = URLDecoder.decode(req.getValue().uri().getRawQuery(), StandardCharsets.UTF_8);
        assertTrue(q.contains("moment>=2026-10-06 22:00:00"), q);
        assertTrue(q.contains("moment<=2026-10-07 21:59:59"), q);
    }
}
