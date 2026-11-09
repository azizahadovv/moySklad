package uz.kassa.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** MCP JSON-RPC dispetcheri: initialize, tools/list, tools/call, xatolar. */
class McpDispatcherTest {

    static final ObjectMapper OM = new ObjectMapper();
    static final McpPrincipal P = new McpPrincipal(1L, "Aziz", 7L);

    static McpTool tool(String name, JsonNode result, String error) {
        return new McpTool() {
            public String name() { return name; }
            public String description() { return "test " + name; }
            public ObjectNode inputSchema() { return OM.createObjectNode().put("type", "object"); }
            public JsonNode call(JsonNode args, McpPrincipal p) throws McpToolException {
                if (error != null) throw new McpToolException(error);
                return result;
            }
        };
    }

    McpDispatcher d = new McpDispatcher(List.of(
            tool("adesk_ok", OM.createObjectNode().put("summary", "hammasi teng"), null),
            tool("adesk_bad", null, "Adesk javob bermadi")), OM);

    JsonNode call(String json) throws Exception { return d.handle(OM.readTree(json), P); }

    @Test
    void initializeNegotiatesVersion() throws Exception {
        JsonNode r = call("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{\"protocolVersion\":\"2025-03-26\"}}");
        assertEquals(1, r.path("id").asInt());
        assertEquals("2025-03-26", r.path("result").path("protocolVersion").asText());
        assertEquals("kassa-adesk", r.path("result").path("serverInfo").path("name").asText());
        assertTrue(r.path("result").path("capabilities").has("tools"));
        JsonNode old = call("{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"initialize\",\"params\":{\"protocolVersion\":\"1999-01-01\"}}");
        assertEquals("2025-06-18", old.path("result").path("protocolVersion").asText());
    }

    @Test
    void toolsListReturnsRegisteredTools() throws Exception {
        JsonNode r = call("{\"jsonrpc\":\"2.0\",\"id\":\"a\",\"method\":\"tools/list\"}");
        JsonNode tools = r.path("result").path("tools");
        assertEquals(2, tools.size());
        assertEquals("adesk_ok", tools.get(0).path("name").asText());
        assertEquals("object", tools.get(0).path("inputSchema").path("type").asText());
        assertEquals("a", r.path("id").asText());
    }

    @Test
    void toolsCallWrapsResultAsTextContent() throws Exception {
        JsonNode r = call("{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"tools/call\",\"params\":{\"name\":\"adesk_ok\",\"arguments\":{}}}");
        JsonNode res = r.path("result");
        assertFalse(res.path("isError").asBoolean());
        assertEquals("text", res.path("content").get(0).path("type").asText());
        assertTrue(res.path("content").get(0).path("text").asText().contains("hammasi teng"));
        assertEquals("hammasi teng", res.path("structuredContent").path("summary").asText());
    }

    @Test
    void toolErrorBecomesIsErrorTrue() throws Exception {
        JsonNode res = call("{\"jsonrpc\":\"2.0\",\"id\":4,\"method\":\"tools/call\",\"params\":{\"name\":\"adesk_bad\"}}").path("result");
        assertTrue(res.path("isError").asBoolean());
        assertTrue(res.path("content").get(0).path("text").asText().contains("Adesk javob bermadi"));
    }

    @Test
    void unknownToolIsInvalidParams() throws Exception {
        JsonNode r = call("{\"jsonrpc\":\"2.0\",\"id\":5,\"method\":\"tools/call\",\"params\":{\"name\":\"yoq\"}}");
        assertEquals(-32602, r.path("error").path("code").asInt());
    }

    @Test
    void unknownMethodIsMinus32601() throws Exception {
        assertEquals(-32601, call("{\"jsonrpc\":\"2.0\",\"id\":6,\"method\":\"resources/list\"}").path("error").path("code").asInt());
    }

    @Test
    void notificationReturnsNull() throws Exception {
        assertNull(call("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}"));
    }

    @Test
    void notJsonRpcIsInvalidRequest() throws Exception {
        assertEquals(-32600, call("{\"id\":7,\"method\":\"ping\"}").path("error").path("code").asInt());
        assertEquals(-32600, call("[{\"jsonrpc\":\"2.0\",\"id\":8,\"method\":\"ping\"}]").path("error").path("code").asInt());
        assertTrue(call("{\"jsonrpc\":\"2.0\",\"id\":9,\"method\":\"ping\"}").path("result").isObject());
    }
}
