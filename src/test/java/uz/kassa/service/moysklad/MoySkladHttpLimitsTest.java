package uz.kassa.service.moysklad;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;
import uz.kassa.config.AppProps;
import uz.kassa.service.SettingsService;

import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * 2026-12-03: MoySklad so'rovlarida timeout yo'q edi (bitta osilgan so'rov 🤖 solishtirish fon ishini abadiy to'xtatardi);
 * 429 qayta urinishi 5xx/tarmoq urinishlari bilan bitta hisoblagichda edi; fetchDocStatus darvozadan o'tmasdi.
 */
class MoySkladHttpLimitsTest {

    AppProps props;
    HttpClient client;
    MoySkladHttp http;

    @BeforeEach
    void setUp() {
        SettingsService settings = mock(SettingsService.class);
        when(settings.get("moysklad.token")).thenReturn(Optional.of("tok"));
        props = new AppProps();
        props.getMoysklad().setBaseUrl("https://ms.test");
        http = new MoySkladHttp(props, settings);
        client = mock(HttpClient.class);
    }

    @SuppressWarnings("unchecked")
    private static HttpResponse<byte[]> resp(int code, String body, Map<String, List<String>> headers) {
        HttpResponse<byte[]> r = mock(HttpResponse.class);
        when(r.statusCode()).thenReturn(code);
        when(r.body()).thenReturn(body.getBytes(StandardCharsets.UTF_8));
        when(r.headers()).thenReturn(HttpHeaders.of(headers, (a, b) -> true));
        return r;
    }

    private static final Map<String, List<String>> FAST = Map.of("X-Lognex-Retry-After", List.of("1"));

    @Test
    @SuppressWarnings("unchecked")
    void clientAndRequestsHaveTimeouts() throws Exception {
        assertTrue(http.http.connectTimeout().isPresent(), "ulanish timeout");
        ReflectionTestUtils.setField(http, "http", client);
        HttpResponse<byte[]> ok = resp(200, "{}", Map.of());
        when(client.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class))).thenReturn(ok);
        http.getJson("https://ms.test/entity/demand");
        ArgumentCaptor<HttpRequest> req = ArgumentCaptor.forClass(HttpRequest.class);
        verify(client).send(req.capture(), any(HttpResponse.BodyHandler.class));
        assertTrue(req.getValue().timeout().isPresent(), "so'rov timeout");
    }

    /** 503 dan keyingi ikkita 429 ham qayta uriniladi — 429 hisoblagichi alohida. */
    @Test
    @SuppressWarnings("unchecked")
    void rateLimitRetriesHaveTheirOwnBudget() throws Exception {
        ReflectionTestUtils.setField(http, "http", client);
        HttpResponse<byte[]> bad = resp(503, "x", Map.of()), lim1 = resp(429, "{}", FAST), lim2 = resp(429, "{}", FAST),
                ok = resp(200, "{\"a\":1}", Map.of());
        when(client.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class))).thenReturn(bad, lim1, lim2, ok);
        assertEquals(1, http.getJson("https://ms.test/entity/demand").path("a").asInt());
        verify(client, times(4)).send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class));
    }

    @Test
    void retryWaitReadsMoySkladAndStandardHeaders() {
        assertEquals(3000, MoySkladHttp.retryAfterMs(resp(429, "", Map.of("X-Lognex-Retry-After", List.of("3000")))));
        assertEquals(2000, MoySkladHttp.retryAfterMs(resp(429, "", Map.of("Retry-After", List.of("2")))));
        assertEquals(1500, MoySkladHttp.retryAfterMs(resp(429, "", Map.of())));
    }

    /** Hujjat holati ham umumiy darvozadan o'tadi: 429 da qayta uriniladi (avval darhol UNKNOWN edi). */
    @Test
    @SuppressWarnings("unchecked")
    void docStatusGoesThroughTheGateAndRetries429() throws Exception {
        ReflectionTestUtils.setField(http, "http", client);
        HttpResponse<byte[]> lim = resp(429, "{}", FAST), ok = resp(200, "{\"applicable\":false}", Map.of());
        when(client.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class))).thenReturn(lim, ok);
        MoySkladClient ms = new MoySkladClient(props, http);
        assertEquals(MoySkladClient.DocStatus.UNAPPLIED, ms.fetchDocStatus("demand", "d-1"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void docStatusKeepsDeletedAndUnknown() throws Exception {
        ReflectionTestUtils.setField(http, "http", client);
        HttpResponse<byte[]> gone = resp(404, "{}", Map.of()), err = resp(500, "x", Map.of());
        when(client.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class))).thenReturn(gone, err);
        MoySkladClient ms = new MoySkladClient(props, http);
        assertEquals(MoySkladClient.DocStatus.DELETED, ms.fetchDocStatus("demand", "d-1"));
        assertEquals(MoySkladClient.DocStatus.UNKNOWN, ms.fetchDocStatus("demand", "d-2"));
    }
}
