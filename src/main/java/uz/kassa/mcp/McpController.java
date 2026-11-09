package uz.kassa.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import uz.kassa.service.adesk.AdeskConfig;
import uz.kassa.webapp.WebUrlService;

import java.util.UUID;

/**
 * 🤖 MCP endpoint (spec §5): POST /mcp — JSON-RPC, javob oddiy application/json; GET — 405 (SSE oqimi yo'q); DELETE — 200.
 * adesk.mcp o'chiq — 404. Kalitsiz/yaroqsiz — 401 + WWW-Authenticate (claude.ai shundan OAuth'ni boshlaydi).
 */
@RestController
public class McpController {

    private final McpDispatcher dispatcher;
    private final McpTokenService tokens;
    private final AdeskConfig cfg;
    private final WebUrlService web;
    private final ObjectMapper om;

    public McpController(McpDispatcher dispatcher, McpTokenService tokens, AdeskConfig cfg, WebUrlService web, ObjectMapper om) {
        this.dispatcher = dispatcher;
        this.tokens = tokens;
        this.cfg = cfg;
        this.web = web;
        this.om = om;
    }

    @PostMapping(value = "/mcp", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> post(@RequestHeader(name = "Authorization", required = false) String auth,
                                  @RequestBody(required = false) String body, HttpServletRequest req) {
        if (!cfg.mcpEnabled()) return ResponseEntity.notFound().build();
        var p = tokens.authenticate(bearer(auth));
        if (p.isEmpty())
            return ResponseEntity.status(401)
                    .header(HttpHeaders.WWW_AUTHENTICATE, "Bearer resource_metadata=\"" + base(req) + "/.well-known/oauth-protected-resource\"")
                    .build();
        JsonNode in;
        try { in = om.readTree(body == null ? "" : body); }
        catch (Exception e) { in = null; }
        if (in == null || in.isMissingNode())
            return ResponseEntity.badRequest().contentType(MediaType.APPLICATION_JSON)
                    .body("{\"jsonrpc\":\"2.0\",\"id\":null,\"error\":{\"code\":-32700,\"message\":\"Parse error\"}}");
        JsonNode out = dispatcher.handle(in, p.get());
        if (out == null) return ResponseEntity.accepted().build();
        var r = ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON);
        if (in.isObject() && "initialize".equals(in.path("method").asText())) r = r.header("Mcp-Session-Id", UUID.randomUUID().toString());
        return r.body(out.toString());
    }

    @GetMapping("/mcp")
    public ResponseEntity<?> get() {
        return cfg.mcpEnabled() ? ResponseEntity.status(405).header(HttpHeaders.ALLOW, "POST, DELETE").build() : ResponseEntity.notFound().build();
    }

    @DeleteMapping("/mcp")
    public ResponseEntity<?> delete() {
        return cfg.mcpEnabled() ? ResponseEntity.ok().build() : ResponseEntity.notFound().build();
    }

    static String bearer(String auth) {
        if (auth == null) return null;
        String a = auth.trim();
        return a.regionMatches(true, 0, "Bearer ", 0, 7) ? a.substring(7).trim() : null;
    }

    /** Tashqi manzil: WebUrlService (masalan https://kassa.nsb.uz), bo'lmasa so'rovning o'zidan. */
    String base(HttpServletRequest req) {
        String u = web.url();
        if (u != null && !u.isBlank()) return u.replaceAll("/+$", "");
        String proto = req.getHeader("X-Forwarded-Proto");
        return (proto == null ? req.getScheme() : proto) + "://" + req.getHeader("Host");
    }
}
