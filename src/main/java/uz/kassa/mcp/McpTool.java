package uz.kassa.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

/** 🤖 MCP vositasi (tool): Spring bean sifatida ro'yxatdan o'tadi, {@link McpDispatcher} hammasini to'playdi. */
public interface McpTool {

    String name();

    /** Model uchun tavsif (inglizcha). */
    String description();

    /** JSON Schema (type=object). */
    ObjectNode inputSchema();

    /** MCP tool annotations (readOnlyHint, destructiveHint …); null — yo'q. */
    default ObjectNode annotations() { return null; }

    /** Natija — JSON obyekt (ichida qisqa {@code summary}). Kutilgan xato — {@link McpToolException}. */
    JsonNode call(JsonNode args, McpPrincipal p) throws McpToolException;
}
