package uz.kassa.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import uz.kassa.service.adesk.AdeskConfig;
import uz.kassa.webapp.WebUrlService;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/** /mcp: o'chiq — 404, kalitsiz — 401 + resource_metadata, initialize — sessiya id. */
class McpControllerTest {

    AdeskConfig cfg;
    McpTokenService tokens;
    McpController c;
    HttpServletRequest req;

    @BeforeEach
    void setUp() {
        cfg = mock(AdeskConfig.class);
        tokens = mock(McpTokenService.class);
        WebUrlService web = mock(WebUrlService.class);
        when(web.url()).thenReturn("https://kassa.nsb.uz");
        when(tokens.authenticate(anyString())).thenReturn(Optional.empty());
        when(tokens.authenticate("good")).thenReturn(Optional.of(new McpPrincipal(1L, "Aziz", 2L)));
        c = new McpController(new McpDispatcher(List.of(), new ObjectMapper()), tokens, cfg, web, new ObjectMapper());
        req = mock(HttpServletRequest.class);
    }

    @Test
    void offReturns404() {
        when(cfg.mcpEnabled()).thenReturn(false);
        assertEquals(404, c.post("Bearer good", "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\"}", req).getStatusCode().value());
        assertEquals(404, c.get().getStatusCode().value());
    }

    @Test
    void missingBearerReturns401WithResourceMetadata() {
        when(cfg.mcpEnabled()).thenReturn(true);
        ResponseEntity<?> r = c.post(null, "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\"}", req);
        assertEquals(401, r.getStatusCode().value());
        assertEquals("Bearer resource_metadata=\"https://kassa.nsb.uz/.well-known/oauth-protected-resource\"",
                r.getHeaders().getFirst("WWW-Authenticate"));
        assertEquals(401, c.post("Bearer bad", "{}", req).getStatusCode().value());
    }

    @Test
    void initializeGivesSessionIdAndNotificationIs202() throws Exception {
        when(cfg.mcpEnabled()).thenReturn(true);
        ResponseEntity<?> r = c.post("Bearer good", "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{}}", req);
        assertEquals(200, r.getStatusCode().value());
        assertNotNull(r.getHeaders().getFirst("Mcp-Session-Id"));
        JsonNode body = new ObjectMapper().readTree(String.valueOf(r.getBody()));
        assertEquals("2025-06-18", body.path("result").path("protocolVersion").asText());
        assertEquals(202, c.post("Bearer good", "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}", req).getStatusCode().value());
        assertEquals(405, c.get().getStatusCode().value());
        assertEquals(400, c.post("Bearer good", "not json", req).getStatusCode().value());
    }
}
