package uz.kassa.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 🤖 MCP JSON-RPC 2.0 dispetcheri (spec §5, «Streamable HTTP», faqat oddiy JSON javob): initialize, ping, tools/list,
 * tools/call; xabarnomalar (id'siz) — javobsiz. Paketli (massiv) so'rov qabul qilinmaydi (2025-06-18 da olib tashlangan).
 */
@Component
@Slf4j
public class McpDispatcher {

    public static final String LATEST = "2025-06-18";
    static final Set<String> VERSIONS = Set.of("2025-06-18", "2025-03-26");
    static final String INSTRUCTIONS = "Adesk <-> MoySklad reconciliation for the kassa-nazorati bot. Start with adesk_status, "
            + "then adesk_find_differences; explain each difference's cause to the user in Uzbek. To fix: adesk_fix_preview, show the "
            + "preview, then adesk_fix_apply - the change happens only after the SuperAdmin taps the approve button in Telegram; "
            + "poll adesk_fix_status.";

    private final Map<String, McpTool> tools = new LinkedHashMap<>();
    private final ObjectMapper om;

    public McpDispatcher(List<McpTool> tools, ObjectMapper om) {
        tools.forEach(t -> this.tools.put(t.name(), t));
        this.om = om;
    }

    /** JSON-RPC javobi; xabarnoma uchun null. */
    public JsonNode handle(JsonNode req, McpPrincipal p) {
        if (req == null || !req.isObject() || !"2.0".equals(req.path("jsonrpc").asText()) || !req.path("method").isTextual())
            return error(req != null && req.isObject() ? req.get("id") : null, -32600, "Invalid Request");
        JsonNode id = req.get("id");
        String method = req.path("method").asText();
        if (id == null || id.isNull()) return null;   // notifications/initialized va boshqa xabarnomalar
        JsonNode params = req.path("params");
        return switch (method) {
            case "initialize" -> ok(id, initialize(params));
            case "ping" -> ok(id, om.createObjectNode());
            case "tools/list" -> ok(id, toolsList());
            case "tools/call" -> toolsCall(id, params, p);
            default -> error(id, -32601, "Method not found: " + method);
        };
    }

    private ObjectNode initialize(JsonNode params) {
        String asked = params.path("protocolVersion").asText("");
        ObjectNode r = om.createObjectNode();
        r.put("protocolVersion", VERSIONS.contains(asked) ? asked : LATEST);
        r.putObject("capabilities").putObject("tools").put("listChanged", false);
        r.putObject("serverInfo").put("name", "kassa-adesk").put("version", "1.0");
        r.put("instructions", INSTRUCTIONS);
        return r;
    }

    private ObjectNode toolsList() {
        ObjectNode r = om.createObjectNode();
        ArrayNode arr = r.putArray("tools");
        for (McpTool t : tools.values()) {
            ObjectNode o = arr.addObject();
            o.put("name", t.name());
            o.put("description", t.description());
            o.set("inputSchema", t.inputSchema());
            if (t.annotations() != null) o.set("annotations", t.annotations());
        }
        return r;
    }

    private JsonNode toolsCall(JsonNode id, JsonNode params, McpPrincipal p) {
        McpTool t = tools.get(params.path("name").asText(""));
        if (t == null) return error(id, -32602, "Unknown tool: " + params.path("name").asText(""));
        JsonNode args = params.path("arguments").isObject() ? params.path("arguments") : om.createObjectNode();
        long t0 = System.currentTimeMillis();
        try {
            JsonNode res = t.call(args, p);
            log.info("MCP {} ({} ms, {})", t.name(), System.currentTimeMillis() - t0, p.userName());
            return ok(id, content(res, false));
        } catch (McpToolException e) {
            return ok(id, content(om.createObjectNode().put("error", e.getMessage()), true));
        } catch (Exception e) {
            log.warn("MCP {} yiqildi: {}", t.name(), e.toString());
            return ok(id, content(om.createObjectNode().put("error", "Ichki xato: " + e.getMessage()), true));
        }
    }

    private ObjectNode content(JsonNode res, boolean isError) {
        ObjectNode r = om.createObjectNode();
        String text;
        try { text = om.writerWithDefaultPrettyPrinter().writeValueAsString(res); }
        catch (Exception e) { text = String.valueOf(res); }
        r.putArray("content").addObject().put("type", "text").put("text", text);
        if (!isError && res != null && res.isObject()) r.set("structuredContent", res);
        r.put("isError", isError);
        return r;
    }

    private ObjectNode ok(JsonNode id, JsonNode result) {
        ObjectNode r = om.createObjectNode().put("jsonrpc", "2.0");
        r.set("id", id);
        r.set("result", result);
        return r;
    }

    private ObjectNode error(JsonNode id, int code, String msg) {
        ObjectNode r = om.createObjectNode().put("jsonrpc", "2.0");
        r.set("id", id == null ? om.nullNode() : id);
        r.putObject("error").put("code", code).put("message", msg);
        return r;
    }
}
