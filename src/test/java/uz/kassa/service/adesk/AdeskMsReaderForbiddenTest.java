package uz.kassa.service.adesk;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import uz.kassa.service.moysklad.MoySkladClient;
import uz.kassa.service.moysklad.MsAuthException;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** 403 faqat o'sha bo'lim: pul hujjatlari o'qilganda yiqilgan tur ajratiladi, qolganlari qaytadi; 401 — hammasi to'xtaydi. */
class AdeskMsReaderForbiddenTest {

    static final ObjectMapper OM = new ObjectMapper();

    static JsonNode row(String id) throws Exception {
        return OM.readTree("{\"id\":\"" + id + "\",\"name\":\"0" + id + "\",\"sum\":100000,\"moment\":\"2026-11-28 10:25:00.000\","
                + "\"organization\":{\"meta\":{\"href\":\"https://ms.test/entity/organization/org-1\"}},\"applicable\":true}");
    }

    @Test
    void forbiddenTypeIsReportedWithTheRestOfTheDocuments() throws Exception {
        MoySkladClient ms = mock(MoySkladClient.class);
        when(ms.idOf(any())).thenAnswer(inv -> {
            String h = ((JsonNode) inv.getArgument(0)).path("meta").path("href").asText("");
            return h.isEmpty() ? "" : h.substring(h.lastIndexOf('/') + 1);
        });
        when(ms.filterTime(any())).thenReturn("2026-09-01 00:00:00");
        when(ms.listAll(startsWith("entity/cashin"), anyInt())).thenReturn(List.of(row("a")));
        when(ms.listAll(startsWith("entity/cashout"), anyInt())).thenReturn(List.of());
        when(ms.listAll(startsWith("entity/paymentin"), anyInt())).thenReturn(List.of());
        when(ms.listAll(startsWith("entity/paymentout"), anyInt())).thenThrow(new MsAuthException(403, "https://ms.test/entity/paymentout"));
        AdeskMsReader msr = new AdeskMsReader(ms);
        MsPartialRead p = assertThrows(MsPartialRead.class,
                () -> msr.moneyDocs(LocalDate.of(2026, 9, 1), LocalDate.of(2026, 11, 29), null, Map.of()));
        assertEquals(Set.of("paymentout"), p.entities());
        assertEquals(1, p.docs().size());
        assertEquals("a", p.docs().get(0).id());
    }

    @Test
    void unauthorizedStopsTheWholeRead() {
        MoySkladClient ms = mock(MoySkladClient.class);
        when(ms.filterTime(any())).thenReturn("2026-09-01 00:00:00");
        when(ms.listAll(anyString(), anyInt())).thenThrow(new MsAuthException(401, "https://ms.test/entity/cashin"));
        AdeskMsReader msr = new AdeskMsReader(ms);
        MsAuthException e = assertThrows(MsAuthException.class,
                () -> msr.moneyDocs(LocalDate.of(2026, 9, 1), LocalDate.of(2026, 11, 29), null, Map.of()));
        assertFalse(e instanceof MsPartialRead);
        assertEquals(401, e.status());
    }
}
