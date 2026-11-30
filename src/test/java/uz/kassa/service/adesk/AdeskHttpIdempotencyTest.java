package uz.kassa.service.adesk;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * B2.5 (AUDIT 3.9-6): majburiyat yaratish idempotent emas, lekin timeout/5xx da qayta yuborilardi — Adesk'da takror majburiyat va
 * Выручка oshishi. Endi yaratish so'rovlari faqat 429 da (bajarilmagan) qayta yuboriladi; qolgan holatda keyingi yurish
 * hujjatni Adesk'da qidirib bog'laydi (takeFree / importedId).
 */
class AdeskHttpIdempotencyTest {

    AdeskConfig cfg;
    AdeskHttp http;
    HttpClient client;

    @BeforeEach
    void setUp() {
        cfg = mock(AdeskConfig.class);
        when(cfg.token()).thenReturn("tok");
        when(cfg.baseUrl()).thenReturn("https://adesk.test");
        when(cfg.rps()).thenReturn(20);
        when(cfg.hostGuard()).thenReturn(null);
        http = new AdeskHttp(cfg);
        client = mock(HttpClient.class);
        ReflectionTestUtils.setField(http, "http", client);
    }

    @SuppressWarnings("unchecked")
    static HttpResponse<String> resp(int st, String body) {
        HttpResponse<String> r = mock(HttpResponse.class);
        when(r.statusCode()).thenReturn(st);
        when(r.body()).thenReturn(body);
        when(r.headers()).thenReturn(HttpHeaders.of(Map.of(), (a, b) -> true));
        return r;
    }

    @Test
    @SuppressWarnings("unchecked")
    void createIsNotResentAfterServerError() throws Exception {
        HttpResponse<String> bad = resp(502, "<html>bad gateway</html>");
        when(client.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class))).thenReturn(bad);
        assertThrows(AdeskHttp.AdeskException.class, () -> http.postForm("commitment", Map.of("amount", "1"), false));
        verify(client, times(1)).send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class));
    }

    @Test
    @SuppressWarnings("unchecked")
    void createIsNotResentAfterTimeout() throws Exception {
        when(client.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class))).thenThrow(new HttpTimeoutException("request timed out"));
        assertThrows(AdeskHttp.AdeskException.class, () -> http.postJson("transactions/create", "{}", false));
        verify(client, times(1)).send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class));
    }

    @Test
    void clientCreatesAreSentAsNonIdempotent() {
        AdeskHttp h = mock(AdeskHttp.class);
        ReflectionTestUtils.setField(h, "om", new com.fasterxml.jackson.databind.ObjectMapper());
        when(h.postForm(anyString(), anyMap(), anyBoolean())).thenReturn(JsonNodeFactory.instance.objectNode());
        when(h.postJson(anyString(), any(), anyBoolean())).thenReturn(JsonNodeFactory.instance.objectNode());
        AdeskClient ad = new AdeskClient(h);
        ad.createCommitment(Map.of("amount", "1"));
        ad.createContractor("X", "", "", "");
        ad.createProduct(Map.of("name", "T"));
        ad.createCategory("Зарплата", 2, 1, false);
        ad.createLegalEntity("NSB", "", "");
        ad.createBankAccount("Касса", "UZS", 1, 1, "", "", java.math.BigDecimal.ZERO, java.time.LocalDate.of(2026, 8, 31));
        ad.createTransactions(List.of(JsonNodeFactory.instance.objectNode().put("importedId", "ms:1")));
        verify(h).postForm(eq("commitment"), anyMap(), eq(false));
        verify(h).postForm(eq("contractor"), anyMap(), eq(false));
        verify(h).postForm(eq("warehouse/product"), anyMap(), eq(false));
        verify(h).postForm(eq("transactions/category"), anyMap(), eq(false));
        verify(h).postForm(eq("legal-entity"), anyMap(), eq(false));
        verify(h).postForm(eq("bank-account"), anyMap(), eq(false));
        verify(h).postJson(eq("transactions/create"), any(), eq(false));
    }
}
