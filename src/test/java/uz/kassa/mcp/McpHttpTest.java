package uz.kassa.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import uz.kassa.service.adesk.AdeskConfig;
import uz.kassa.webapp.WebUrlService;

import java.util.List;
import java.util.Optional;

import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** /mcp haqiqiy HTTP xaritasi orqali: Claude mijozi yuboradigan ketma-ketlik (initialize → tools/list → tools/call). */
class McpHttpTest {

    static final ObjectMapper OM = new ObjectMapper();
    MockMvc mvc;
    AdeskConfig cfg = mock(AdeskConfig.class);

    @BeforeEach
    void setUp() {
        McpTokenService tokens = mock(McpTokenService.class);
        when(tokens.authenticate(anyString())).thenReturn(Optional.empty());
        when(tokens.authenticate("kn_good")).thenReturn(Optional.of(new McpPrincipal(1L, "Aziz", 2L)));
        WebUrlService web = mock(WebUrlService.class);
        when(web.url()).thenReturn("https://kassa.nsb.uz");
        when(cfg.mcpEnabled()).thenReturn(true);
        McpTool echo = new McpTool() {
            public String name() { return "adesk_status"; }
            public String description() { return "status"; }
            public ObjectNode inputSchema() { return OM.createObjectNode().put("type", "object"); }
            public JsonNode call(JsonNode args, McpPrincipal p) { return OM.createObjectNode().put("summary", "Sinxron yoqiq · " + p.userName()); }
        };
        mvc = MockMvcBuilders.standaloneSetup(new McpController(new McpDispatcher(List.of(echo), OM), tokens, cfg, web, OM)).build();
    }

    @Test
    void claudeClientHandshakeAndToolCall() throws Exception {
        mvc.perform(post("/mcp").contentType("application/json").accept("application/json", "text/event-stream")
                        .content("{\"jsonrpc\":\"2.0\",\"id\":0,\"method\":\"initialize\",\"params\":{\"protocolVersion\":\"2025-06-18\",\"capabilities\":{},\"clientInfo\":{\"name\":\"claude-code\",\"version\":\"2\"}}}"))
                .andExpect(status().isUnauthorized())
                .andExpect(header().string("WWW-Authenticate", "Bearer resource_metadata=\"https://kassa.nsb.uz/.well-known/oauth-protected-resource\""));
        mvc.perform(post("/mcp").header("Authorization", "Bearer kn_good").contentType("application/json").accept("application/json", "text/event-stream")
                        .content("{\"jsonrpc\":\"2.0\",\"id\":0,\"method\":\"initialize\",\"params\":{\"protocolVersion\":\"2025-06-18\"}}"))
                .andExpect(status().isOk()).andExpect(header().exists("Mcp-Session-Id"))
                .andExpect(jsonPath("$.result.serverInfo.name").value("kassa-adesk"));
        mvc.perform(post("/mcp").header("Authorization", "Bearer kn_good").contentType("application/json")
                        .content("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}"))
                .andExpect(status().isAccepted());
        mvc.perform(post("/mcp").header("Authorization", "Bearer kn_good").contentType("application/json")
                        .content("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}"))
                .andExpect(jsonPath("$.result.tools[0].name").value("adesk_status"));
        mvc.perform(post("/mcp").header("Authorization", "Bearer kn_good").contentType("application/json")
                        .content("{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/call\",\"params\":{\"name\":\"adesk_status\",\"arguments\":{}}}"))
                .andExpect(jsonPath("$.result.isError").value(false))
                .andExpect(jsonPath("$.result.structuredContent.summary").value("Sinxron yoqiq · Aziz"));
        mvc.perform(get("/mcp")).andExpect(status().isMethodNotAllowed());
        when(cfg.mcpEnabled()).thenReturn(false);
        mvc.perform(post("/mcp").header("Authorization", "Bearer kn_good").contentType("application/json").content("{}")).andExpect(status().isNotFound());
    }
}
