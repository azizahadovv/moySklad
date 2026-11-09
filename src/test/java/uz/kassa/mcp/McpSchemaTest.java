package uz.kassa.mcp;

import org.junit.jupiter.api.Test;
import uz.kassa.config.AppProps;
import uz.kassa.service.NotifySwitches;
import uz.kassa.service.SettingsService;
import uz.kassa.service.adesk.AdeskConfig;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/** 🤖 Adesk MCP: jadvallar, sozlama va xabarnoma kaliti. */
class McpSchemaTest {

    @Test
    void migrationDeclaresAllTables() throws Exception {
        String sql;
        try (InputStream in = getClass().getResourceAsStream("/db/migration/V47__adesk_mcp.sql")) {
            assertNotNull(in, "V47__adesk_mcp.sql yo'q");
            sql = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        for (String t : new String[]{"mcp_token", "mcp_oauth_client", "mcp_oauth_request", "mcp_fix"})
            assertTrue(sql.contains("CREATE TABLE IF NOT EXISTS " + t + " "), t);
        assertTrue(sql.contains("token_hash VARCHAR(64) NOT NULL UNIQUE"), "token faqat xesh bilan");
    }

    @Test
    void configDefaultsOff() {
        SettingsService settings = mock(SettingsService.class);
        when(settings.get(anyString())).thenReturn(Optional.empty());
        AdeskConfig cfg = new AdeskConfig(settings, mock(AppProps.class));
        assertFalse(cfg.mcpEnabled());
        cfg.setMcpEnabled(true);
        verify(settings).set(AdeskConfig.MCP, "1");
        assertEquals("adesk.mcp", AdeskConfig.MCP);
    }

    @Test
    void notifySwitchExists() {
        NotifySwitches.Sw s = NotifySwitches.find(NotifySwitches.ADESK_MCP);
        assertNotNull(s);
        assertEquals(NotifySwitches.G_TEXNIK, s.group());
    }
}
