package uz.kassa.service.adesk;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import uz.kassa.service.moysklad.MoySkladClient;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * B8 P&L (2026-11-30 user): Adesk veb-ilovasi POST business-analytics/pnl (range=custom, метод начисления) — Выручка = directIncomes,
 * Себестоимость = variableCosts «Материальные расходы» (rowType shipments). MoySklad report/profit: Выручка = sellSum − returnSum,
 * Себестоимость = sellCostSum − returnCostSum (tiyin).
 */
class AdeskPnlTest {

    static final ObjectMapper OM = new ObjectMapper();

    /** Foydalanuvchi bergan tuzilish va 01.09–28.11 qiymatlari. */
    static final String SAMPLE = """
            {"success":true,"periods":["2026-09","2026-10","2026-11"],
             "directIncomes":{"total":"13017946486.12","totalsByStep":["4239741077.71","5089605977.80","3688599430.61"],"rowType":"shipments",
                              "items":[{"name":"Товары и услуги","rowType":"shipments","totalsByStep":["1","2","3"]}]},
             "directOutcomes":{"total":"9554499540.00",
               "variableCosts":{"items":[
                 {"name":"Материальные расходы","rowType":"shipments","totalsByStep":[{"amount":"3278758065.00","percent":77.3},{"amount":"3523232409.00","percent":69.2},{"amount":"2752509066.00","percent":74.6}]},
                 {"name":"Зарплата","rowType":"transactions","totalsByStep":[{"amount":"10.00"},{"amount":"20.00"},{"amount":"30.00"}]}]},
               "fixedCosts":{"items":[]}},
             "grossProfit":{"total":"1"},"netProfit":{"total":"1"}}
            """;

    @Test
    @SuppressWarnings("unchecked")
    void adeskPnlIsParsed() throws Exception {
        AdeskHttp http = mock(AdeskHttp.class);
        JsonNode root = OM.readTree(SAMPLE);
        when(http.postForm(eq("business-analytics/pnl"), anyMap())).thenReturn(root);
        Optional<AdeskClient.Pnl> p = new AdeskClient(http).pnl(LocalDate.of(2026, 9, 1), LocalDate.of(2026, 11, 28));
        assertTrue(p.isPresent());
        assertEquals(List.of(YearMonth.of(2026, 9), YearMonth.of(2026, 10), YearMonth.of(2026, 11)), p.get().periods());
        assertEquals(List.of(423_974_107_771L, 508_960_597_780L, 368_859_943_061L), p.get().revenue());
        assertEquals(List.of(327_875_806_500L, 352_323_240_900L, 275_250_906_600L), p.get().materialCost());
        ArgumentCaptor<Map<String, String>> form = ArgumentCaptor.forClass(Map.class);
        verify(http).postForm(eq("business-analytics/pnl"), form.capture());
        assertEquals(Map.of("range", "custom", "range_start", "2026-09-01", "range_end", "2026-11-28"), form.getValue());
    }

    /** api/v1 bu yo'lni bermasa (404 va h.k.) — bo'sh: solishtiruv «out» majburiyatlarga o'tadi. */
    @Test
    void unavailablePnlIsEmpty() {
        AdeskHttp http = mock(AdeskHttp.class);
        when(http.postForm(eq("business-analytics/pnl"), anyMap())).thenThrow(new AdeskHttp.AdeskException(404, 0, "Not Found", false));
        assertTrue(new AdeskClient(http).pnl(LocalDate.of(2026, 9, 1), LocalDate.of(2026, 11, 28)).isEmpty());
    }

    @Test
    void tokenErrorIsNotHidden() {
        AdeskHttp http = mock(AdeskHttp.class);
        when(http.postForm(eq("business-analytics/pnl"), anyMap())).thenThrow(new AdeskHttp.AdeskException(401, 0, "token", true));
        assertThrows(AdeskHttp.AdeskException.class, () -> new AdeskClient(http).pnl(LocalDate.of(2026, 9, 1), LocalDate.of(2026, 11, 28)));
    }

    /** «Материальные расходы» qatori yo'q — Себестоимость noma'lum (null), Выручка bor. */
    @Test
    void missingMaterialCostsIsNull() throws Exception {
        AdeskHttp http = mock(AdeskHttp.class);
        when(http.postForm(eq("business-analytics/pnl"), anyMap())).thenReturn(OM.readTree(
                "{\"success\":true,\"periods\":[\"2026-10\"],\"directIncomes\":{\"totalsByStep\":[{\"amount\":\"100.50\"}]},\"directOutcomes\":{\"variableCosts\":{\"items\":[]}}}"));
        AdeskClient.Pnl p = new AdeskClient(http).pnl(LocalDate.of(2026, 10, 1), LocalDate.of(2026, 10, 31)).orElseThrow();
        assertEquals(List.of(10_050L), p.revenue());
        assertNull(p.materialCost());
    }

    @Test
    void returnCostIsPerUnit() throws Exception {
        MoySkladClient ms = mock(MoySkladClient.class);
        when(ms.filterTime(any())).thenReturn("t");
        when(ms.idOf(any())).thenAnswer(i -> i.<JsonNode>getArgument(0).path("id").asText());
        when(ms.listAll(startsWith("report/profit/byproduct"), anyInt())).thenReturn(List.of(
                OM.readTree("{\"assortment\":{\"id\":\"a\"},\"returnQuantity\":2,\"returnCostSum\":120000}"),
                OM.readTree("{\"assortment\":{\"id\":\"b\"},\"returnQuantity\":1,\"returnCostSum\":0}")));
        assertEquals(java.util.Map.of("a", 60_000L), new AdeskMsReader(ms).returnCosts(LocalDate.of(2026, 10, 1), LocalDate.of(2026, 10, 31)));
    }

    @Test
    void moySkladProfitIsSummed() throws Exception {
        MoySkladClient ms = mock(MoySkladClient.class);
        when(ms.filterTime(any())).thenAnswer(inv -> ((LocalDateTime) inv.getArgument(0)).minusHours(2).toString().replace('T', ' ') + ":00");
        List<JsonNode> rows = List.of(
                OM.readTree("{\"sellSum\":1000000,\"sellCostSum\":600000,\"returnSum\":100000,\"returnCostSum\":60000}"),
                OM.readTree("{\"sellSum\":500000.4,\"sellCostSum\":300000,\"returnSum\":0,\"returnCostSum\":0}"));
        when(ms.listAll(startsWith("report/profit/byproduct"), anyInt())).thenReturn(rows);
        long[] p = new AdeskMsReader(ms).profit(LocalDate.of(2026, 10, 1), LocalDate.of(2026, 10, 31));
        assertArrayEquals(new long[]{1_400_000L, 840_000L}, p);
        ArgumentCaptor<String> q = ArgumentCaptor.forClass(String.class);
        verify(ms).listAll(q.capture(), anyInt());
        String dq = java.net.URLDecoder.decode(q.getValue(), java.nio.charset.StandardCharsets.UTF_8);
        assertTrue(dq.contains("momentFrom=2026-09-30 22:00:00") && dq.contains("momentTo=2026-10-31 22:00:00"), dq);
    }

    /* ---------- deploy'dan keyin: P&L yo'li nega ishlamagani log'da va hisobotda ko'rinsin ---------- */

    @Test
    void unavailableReasonIsKept() {
        AdeskHttp http = mock(AdeskHttp.class);
        when(http.postForm(eq("business-analytics/pnl"), anyMap())).thenThrow(new AdeskHttp.AdeskException(404, 0, "Not Found", false));
        AdeskClient c = new AdeskClient(http);
        assertTrue(c.pnl(LocalDate.of(2026, 9, 1), LocalDate.of(2026, 11, 28)).isEmpty());
        assertTrue(c.pnlNote().contains("404") && c.pnlNote().contains("Not Found"), c.pnlNote());
    }

    @Test
    void unknownAnswerIsQuotedInTheReason() throws Exception {
        AdeskHttp http = mock(AdeskHttp.class);
        when(http.postForm(eq("business-analytics/pnl"), anyMap())).thenReturn(OM.readTree("{\"success\":true,\"data\":{\"rows\":[]}}"));
        AdeskClient c = new AdeskClient(http);
        assertTrue(c.pnl(LocalDate.of(2026, 9, 1), LocalDate.of(2026, 11, 28)).isEmpty());
        assertTrue(c.pnlNote().contains("periods") && c.pnlNote().contains("\"data\""), c.pnlNote());
    }

    /** «Себестоимость bo'sh» — qaysi qatorlar kelgani ko'rinsin («Материальные расходы» nomi boshqacha bo'lishi mumkin). */
    @Test
    void missingMaterialCostsListsTheRows() throws Exception {
        AdeskHttp http = mock(AdeskHttp.class);
        when(http.postForm(eq("business-analytics/pnl"), anyMap())).thenReturn(OM.readTree(
                "{\"success\":true,\"periods\":[\"2026-10\"],\"directIncomes\":{\"totalsByStep\":[\"100.50\"]},"
                        + "\"directOutcomes\":{\"variableCosts\":{\"items\":[{\"name\":\"Себестоимость товаров\",\"rowType\":\"shipments\"}]}}}"));
        AdeskClient c = new AdeskClient(http);
        assertNull(c.pnl(LocalDate.of(2026, 10, 1), LocalDate.of(2026, 10, 31)).orElseThrow().materialCost());
        assertTrue(c.pnlNote().contains("Материальные расходы") && c.pnlNote().contains("Себестоимость товаров"), c.pnlNote());
    }

    @Test
    void successClearsTheReason() throws Exception {
        AdeskHttp http = mock(AdeskHttp.class);
        when(http.postForm(eq("business-analytics/pnl"), anyMap()))
                .thenThrow(new AdeskHttp.AdeskException(404, 0, "Not Found", false)).thenReturn(OM.readTree(SAMPLE));
        AdeskClient c = new AdeskClient(http);
        c.pnl(LocalDate.of(2026, 9, 1), LocalDate.of(2026, 11, 28));
        c.pnl(LocalDate.of(2026, 9, 1), LocalDate.of(2026, 11, 28));
        assertNull(c.pnlNote());
    }
}
