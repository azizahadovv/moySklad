package uz.kassa.service.adesk;

import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import uz.kassa.config.AppProps;
import uz.kassa.service.SettingsService;
import uz.kassa.service.moysklad.MoySkladClient;
import uz.kassa.service.moysklad.MoySkladHttp;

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
 * 2026-12-03: «yengil» o'qish (solishtirish, kunlik tekshiruv) faqat summa uchun — lekin har otgruzka pozitsiyalarini alohida so'rardi
 * (N+1: 3 oyda ~6 000 ortiqcha so'rov — 🤖 solishtirish tugamasdi, 429 bosimi). Endi bitta ro'yxat so'rovi.
 */
class AdeskMsReaderLiteTest {

    @Test
    @SuppressWarnings("unchecked")
    void liteGoodsDoNotFetchPositions() throws Exception {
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
        when(ok.body()).thenReturn(("{\"meta\":{},\"rows\":[{\"id\":\"d1\",\"name\":\"16222\",\"moment\":\"2026-10-10 10:00:00.000\","
                + "\"sum\":1725294000,\"applicable\":true,\"organization\":" + org + ","
                + "\"positions\":{\"meta\":{\"href\":\"https://ms.test/entity/demand/d1/positions\",\"type\":\"demandposition\",\"size\":3,\"limit\":1000,\"offset\":0}}}]}")
                .getBytes(StandardCharsets.UTF_8));
        when(client.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class))).thenReturn(ok);
        ReflectionTestUtils.setField(http, "http", client);
        AdeskMsReader msr = new AdeskMsReader(new MoySkladClient(props, http));

        List<AdeskMsReader.MsGoodsDoc> docs = msr.goodsDocsLite("demand", LocalDate.of(2026, 10, 1), LocalDate.of(2026, 10, 31));

        assertEquals(1, docs.size());
        assertEquals(1725294000L, docs.get(0).sumTiyin());
        verify(client, times(1)).send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class));
    }

    /** 2026-12-03 (7-band): davr boshidan oldinga ko'chirilgan va keyin o'zgargan hujjatlar so'rovi — moment < boshlanish, updated >= kursor. */
    @Test
    @SuppressWarnings("unchecked")
    void movedBeforeStartQueryFiltersByMomentBeforeStartAndUpdated() throws Exception {
        SettingsService settings = mock(SettingsService.class);
        when(settings.get("moysklad.token")).thenReturn(Optional.of("t"));
        AppProps props = new AppProps();
        props.getMoysklad().setBaseUrl("https://ms.test");
        MoySkladHttp http = new MoySkladHttp(props, settings);
        HttpClient client = mock(HttpClient.class);
        HttpResponse<byte[]> ok = mock(HttpResponse.class);
        when(ok.statusCode()).thenReturn(200);
        when(ok.headers()).thenReturn(HttpHeaders.of(Map.of(), (a, b) -> true));
        when(ok.body()).thenReturn("{\"meta\":{},\"rows\":[{\"id\":\"d-9\",\"name\":\"17978\",\"moment\":\"2026-08-30 10:00:00.000\",\"sum\":100}]}"
                .getBytes(StandardCharsets.UTF_8));
        when(client.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class))).thenReturn(ok);
        ReflectionTestUtils.setField(http, "http", client);
        AdeskMsReader msr = new AdeskMsReader(new MoySkladClient(props, http));

        List<String> ids = msr.goodsMovedBefore("demand", LocalDate.of(2026, 9, 1), java.time.LocalDateTime.of(2026, 12, 3, 9, 0));

        assertEquals(List.of("d-9"), ids);
        org.mockito.ArgumentCaptor<HttpRequest> req = org.mockito.ArgumentCaptor.forClass(HttpRequest.class);
        verify(client).send(req.capture(), any(HttpResponse.BodyHandler.class));
        String q = java.net.URLDecoder.decode(req.getValue().uri().getRawQuery(), StandardCharsets.UTF_8);
        assertTrue(q.contains("entity/demand") || req.getValue().uri().getPath().endsWith("/entity/demand"), req.getValue().uri().toString());
        assertTrue(q.contains("moment<2026-08-31 22:00:00") || q.contains("moment<2026-09-01"), q);
        assertTrue(q.contains("updated>="), q);
    }
}
