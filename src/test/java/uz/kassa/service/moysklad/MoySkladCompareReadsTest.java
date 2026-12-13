package uz.kassa.service.moysklad;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import uz.kassa.config.AppProps;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** 🔍 Solishtirish namunasi uchun o'qishlar: kontragent bo'yicha otgruzkalar filtri va qaytarishdagi kontragent. */
class MoySkladCompareReadsTest {

    MoySkladHttp api;
    MoySkladClient ms;

    @BeforeEach
    void setUp() {
        api = mock(MoySkladHttp.class);
        AppProps props = new AppProps();
        props.getMoysklad().setBaseUrl("https://ms.test");
        when(api.toMs(any())).thenAnswer(i -> i.getArgument(0));
        ms = new MoySkladClient(props, api);
    }

    @Test
    void demandsForAgentFilterByMomentAndAgent() {
        when(api.rowsFiltered(anyString(), anyString(), anyString())).thenReturn(List.of());

        ms.fetchDemandsByMomentForAgent(LocalDateTime.of(2024, 7, 1, 0, 0), LocalDateTime.of(2026, 12, 12, 10, 0), "A1");

        ArgumentCaptor<String> f = ArgumentCaptor.forClass(String.class);
        verify(api).rowsFiltered(eq("demand"), eq("&expand=agent,owner,state"), f.capture());
        assertEquals("moment>=2024-07-01 00:00:00;moment<=2026-12-12 10:00:00;agent=https://ms.test/entity/counterparty/A1",
                URLDecoder.decode(f.getValue(), StandardCharsets.UTF_8));
    }

    @Test
    void salesReturnCarriesAgentId() throws Exception {
        JsonNode r = new ObjectMapper().readTree("{\"id\":\"r1\",\"sum\":50000,\"applicable\":true,"
                + "\"agent\":{\"meta\":{\"href\":\"https://ms.test/entity/counterparty/A1\"}}}");
        when(api.rows(eq("salesreturn"), eq(""), any())).thenReturn(List.of(r));

        List<MoySkladClient.MsReturn> l = ms.fetchSalesReturnsUpdated(LocalDateTime.of(2024, 7, 1, 0, 0));

        assertEquals(1, l.size());
        assertEquals("A1", l.get(0).agentId());
        assertEquals("", l.get(0).demandId());
        assertEquals(500, l.get(0).sumSom());
        // eski 5 maydonli konstruktor — agentId bo'sh
        assertEquals("", new MoySkladClient.MsReturn("x", 1, true, "d", null).agentId());
    }
}
