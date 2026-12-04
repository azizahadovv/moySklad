package uz.kassa.service.moysklad;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.test.util.ReflectionTestUtils;
import uz.kassa.config.AppProps;
import uz.kassa.service.SettingsService;

import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * B1 (E1, AUDIT 3.3-1): 28.11 dan MoySklad 401 qaytargan, MoySkladHttp esa null berib «bo'sh ro'yxat» qilgan —
 * kursorlar surilgan, hujjatlar o'tmay qolgan, hech kim bilmagan. Endi 401/403 — MsAuthException.
 */
class MoySkladAuthTest {

    HttpClient client;
    MoySkladHttp http;
    List<Object> events;

    @BeforeEach
    void setUp() {
        SettingsService settings = mock(SettingsService.class);
        when(settings.get("moysklad.token")).thenReturn(Optional.of("tok"));
        AppProps props = new AppProps();
        props.getMoysklad().setBaseUrl("https://ms.test");
        http = new MoySkladHttp(props, settings);
        client = mock(HttpClient.class);
        ReflectionTestUtils.setField(http, "http", client);
        events = new ArrayList<>();
        ApplicationEventPublisher pub = events::add;
        ReflectionTestUtils.setField(http, "events", pub);
    }

    @SuppressWarnings("unchecked")
    private static HttpResponse<byte[]> resp(int code, String body) {
        HttpResponse<byte[]> r = mock(HttpResponse.class);
        when(r.statusCode()).thenReturn(code);
        when(r.body()).thenReturn(body.getBytes(StandardCharsets.UTF_8));
        when(r.headers()).thenReturn(HttpHeaders.of(Map.of(), (a, b) -> true));
        return r;
    }

    @SuppressWarnings("unchecked")
    private void answer(HttpResponse<byte[]>... rs) throws Exception {
        if (rs.length == 1) when(client.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class))).thenReturn(rs[0]);
        else when(client.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class))).thenReturn(rs[0], java.util.Arrays.copyOfRange(rs, 1, rs.length));
    }

    @Test
    void unauthorizedIsAnErrorNotAnEmptyList() throws Exception {
        answer(resp(401, "{\"errors\":[{\"error\":\"Ошибка аутентификации\"}]}"));
        MsAuthException e = assertThrows(MsAuthException.class, () -> http.getJson("https://ms.test/entity/cashin?limit=100"));
        assertEquals(401, e.status());
    }

    @Test
    void forbiddenIsAlsoFatal() throws Exception {
        answer(resp(403, "{}"));
        MsAuthException e = assertThrows(MsAuthException.class, () -> http.getJsonOr404("https://ms.test/entity/counterparty/x"));
        assertEquals(403, e.status());
    }

    /**
     * 2026-12-04: tekshiruv so'rovi (hujjatlanmagan korrektirovka hujjati, audit) 403 bersa — xato qaytadi, lekin SuperAdmin'ga «token
     * ishlamayapti» ogohlantirishi ketmaydi va bo'lim «to'xtagan» deb qolmaydi (u endpoint hech qachon tiklanmaydi).
     */
    @Test
    void quietReadDoesNotRaiseTheTokenAlarm() throws Exception {
        answer(resp(403, "{}"));
        MsAuthException e = assertThrows(MsAuthException.class, () -> http.getJsonQuiet("https://ms.test/entity/cashboxadjustment/u9"));
        assertEquals(403, e.status());
        assertTrue(events.isEmpty(), events.toString());
        assertEquals(0, http.last403At());
    }

    @Test
    void notFoundStaysNullForSingleObjectRead() throws Exception {
        answer(resp(404, "{}"));
        assertNull(http.getJsonOr404("https://ms.test/entity/counterparty/x"));
    }

    @Test
    void pagedReadThrowsInsteadOfReturningEmpty() throws Exception {
        answer(resp(401, "{}"));
        assertThrows(MsAuthException.class, () -> http.rowsFiltered("cashin", "", "updated%3E%3D2026-11-28"));
    }

    @Test
    void failureAndRecoveryArePublishedForTheMonitor() throws Exception {
        answer(resp(401, "{}"), resp(200, "{\"rows\":[]}"));
        assertThrows(MsAuthException.class, () -> http.getJson("https://ms.test/entity/cashin"));
        http.getJson("https://ms.test/entity/cashin");
        assertEquals(2, events.size());
        MsAuthEvent fail = (MsAuthEvent) events.get(0), ok = (MsAuthEvent) events.get(1);
        assertFalse(fail.ok());
        assertEquals(401, fail.status());
        assertTrue(ok.ok(), "200 dan keyin — tiklandi");
    }

    /**
     * Bitta bo'lim 403 da qolsa (retail huquqi tarixi), boshqa bo'limning 200 javobi «✅ tiklandi» bermasin — sinxron hali o'lik.
     * Tiklanish: 403 bo'lgan yo'l 200 qaytarganda; 401 (token) — istalgan 200 da.
     */
    @Test
    void partialForbiddenIsNotReportedAsRecoveredByAnotherEndpoint() throws Exception {
        answer(resp(403, "{}"), resp(200, "{\"rows\":[]}"), resp(200, "{\"rows\":[]}"));
        assertThrows(MsAuthException.class, () -> http.getJson("https://ms.test/entity/retaildemand?limit=100&offset=0"));
        http.getJson("https://ms.test/entity/cashin?limit=100");
        assertEquals(1, events.size(), "boshqa bo'limning 200 javobi tiklanish emas");
        http.getJson("https://ms.test/entity/retaildemand?limit=100&offset=100");
        assertEquals(2, events.size());
        assertTrue(((MsAuthEvent) events.get(1)).ok(), "yiqilgan bo'limning o'zi 200 berdi — tiklandi");
    }

    @Test
    void successWithoutPriorFailurePublishesNothing() throws Exception {
        answer(resp(200, "{\"rows\":[]}"));
        http.getJson("https://ms.test/entity/cashin");
        http.getJson("https://ms.test/entity/cashout");
        assertTrue(events.isEmpty(), "har muvaffaqiyatli so'rovga hodisa chiqmaydi");
    }

    @Test
    void listAllDoesNotTreatMissingPageAsEmpty() {
        MoySkladHttp api = mock(MoySkladHttp.class);
        AppProps props = new AppProps();
        props.getMoysklad().setBaseUrl("https://ms.test");
        MoySkladClient ms = new MoySkladClient(props, api);
        when(api.getJson(anyString())).thenReturn(null);
        assertThrows(IllegalStateException.class, () -> ms.listAll("entity/organization?limit=100", 5));
    }

    @Test
    void listAllPropagatesAuthFailure() {
        MoySkladHttp api = mock(MoySkladHttp.class);
        AppProps props = new AppProps();
        props.getMoysklad().setBaseUrl("https://ms.test");
        MoySkladClient ms = new MoySkladClient(props, api);
        when(api.getJson(anyString())).thenThrow(new MsAuthException(401, "https://ms.test/entity/organization"));
        assertThrows(MsAuthException.class, () -> ms.listAll("entity/organization?limit=100", 5));
    }

    /** Admin ekranlari (otdel tanlash, nomlar) 401 da do'stona «⚠️ API kalitini tekshiring» ko'rsatardi — shu saqlanadi. */
    @Test
    void groupsForScreensStayEmptyOnAuthFailure() {
        MoySkladHttp api = mock(MoySkladHttp.class);
        AppProps props = new AppProps();
        props.getMoysklad().setBaseUrl("https://ms.test");
        MoySkladClient ms = new MoySkladClient(props, api);
        when(api.getJson(anyString())).thenThrow(new MsAuthException(401, "https://ms.test/entity/group"));
        assertTrue(ms.fetchGroups().isEmpty());
    }

    /** Sinxron esa qat'iy: faqat otdellar 403 bo'lsa ham hamma hujjat Buxgalteriyaga yozilib ketmasin. */
    @Test
    void groupsForSyncFailLoudly() {
        MoySkladHttp api = mock(MoySkladHttp.class);
        AppProps props = new AppProps();
        props.getMoysklad().setBaseUrl("https://ms.test");
        MoySkladClient ms = new MoySkladClient(props, api);
        when(api.getJson(anyString())).thenThrow(new MsAuthException(403, "https://ms.test/entity/group"));
        assertThrows(MsAuthException.class, ms::fetchGroupsStrict);
    }

    @Test
    void pageReadStillWorks() throws Exception {
        answer(resp(200, "{\"rows\":[{\"id\":\"a\"},{\"id\":\"b\"}]}"));
        List<JsonNode> rows = http.rowsFiltered("cashin", "", "x");
        assertEquals(2, rows.size());
    }
}
