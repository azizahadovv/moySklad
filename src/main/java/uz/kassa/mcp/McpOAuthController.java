package uz.kassa.mcp;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.util.MultiValueMap;
import org.springframework.web.bind.annotation.*;
import uz.kassa.domain.McpOAuthRequest;
import uz.kassa.service.adesk.AdeskConfig;
import uz.kassa.webapp.WebUrlService;

/**
 * 🤖 claude.ai uchun OAuth endpoint'lari (spec §5): metadata (RFC 9728, RFC 8414), ro'yxat (RFC 7591), tasdiq sahifasi
 * (Telegram'dagi ✅ ni kutadi), token. adesk.mcp o'chiq — hammasi 404.
 */
@RestController
public class McpOAuthController {

    private final McpOAuthService svc;
    private final AdeskConfig cfg;
    private final WebUrlService web;
    private final ObjectMapper om;

    public McpOAuthController(McpOAuthService svc, AdeskConfig cfg, WebUrlService web, ObjectMapper om) {
        this.svc = svc; this.cfg = cfg; this.web = web; this.om = om;
    }

    @GetMapping({"/.well-known/oauth-protected-resource", "/.well-known/oauth-protected-resource/mcp"})
    public ResponseEntity<?> protectedResource(HttpServletRequest req) {
        if (!cfg.mcpEnabled()) return ResponseEntity.notFound().build();
        String base = base(req);
        ObjectNode r = om.createObjectNode().put("resource", base + "/mcp");
        r.putArray("authorization_servers").add(base);
        r.putArray("bearer_methods_supported").add("header");
        return ResponseEntity.ok(r);
    }

    @GetMapping({"/.well-known/oauth-authorization-server", "/.well-known/oauth-authorization-server/mcp"})
    public ResponseEntity<?> authServer(HttpServletRequest req) {
        if (!cfg.mcpEnabled()) return ResponseEntity.notFound().build();
        String base = base(req);
        ObjectNode r = om.createObjectNode().put("issuer", base)
                .put("authorization_endpoint", base + "/oauth/authorize")
                .put("token_endpoint", base + "/oauth/token")
                .put("registration_endpoint", base + "/oauth/register");
        r.putArray("response_types_supported").add("code");
        r.putArray("grant_types_supported").add("authorization_code");
        r.putArray("code_challenge_methods_supported").add("S256");
        r.putArray("token_endpoint_auth_methods_supported").add("none");
        return ResponseEntity.ok(r);
    }

    @PostMapping(value = "/oauth/register", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> register(@RequestBody(required = false) String body, HttpServletRequest req) {
        if (!cfg.mcpEnabled()) return ResponseEntity.notFound().build();
        try {
            return ResponseEntity.status(201).body(svc.register(om.readTree(body == null ? "{}" : body), clientIp(req)));
        } catch (McpOAuthService.OAuthException e) {
            return error(e.error, e.getMessage());
        } catch (Exception e) {
            return error("invalid_client_metadata", "JSON o'qilmadi");
        }
    }

    @GetMapping(value = "/oauth/authorize", produces = MediaType.TEXT_HTML_VALUE)
    public ResponseEntity<String> authorize(@RequestParam(name = "client_id", required = false) String clientId,
                                            @RequestParam(name = "redirect_uri", required = false) String redirectUri,
                                            @RequestParam(name = "response_type", required = false) String responseType,
                                            @RequestParam(name = "code_challenge", required = false) String challenge,
                                            @RequestParam(name = "code_challenge_method", required = false) String method,
                                            @RequestParam(name = "state", required = false) String state, HttpServletRequest req) {
        if (!cfg.mcpEnabled()) return ResponseEntity.notFound().build();
        try {
            McpOAuthRequest r = svc.authorize(clientId, redirectUri, responseType, challenge, method, state, clientIp(req));
            return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(waitPage(r));
        } catch (McpOAuthService.OAuthException e) {
            return ResponseEntity.badRequest().body(page("Ulanib bo'lmadi", esc(e.getMessage()), ""));
        }
    }

    @GetMapping(value = "/oauth/authorize/status", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> status(@RequestParam(name = "id", required = false) String id) {
        if (!cfg.mcpEnabled()) return ResponseEntity.notFound().build();
        McpOAuthService.PollResult p = svc.poll(id);
        ObjectNode r = om.createObjectNode().put("status", p.status());
        if (p.redirect() != null) r.put("redirect", p.redirect());
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(r);
    }

    @PostMapping(value = "/oauth/token", consumes = MediaType.APPLICATION_FORM_URLENCODED_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> token(@RequestParam MultiValueMap<String, String> form) {
        if (!cfg.mcpEnabled()) return ResponseEntity.notFound().build();
        try {
            return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(svc.token(form.getFirst("grant_type"), form.getFirst("code"),
                    form.getFirst("redirect_uri"), form.getFirst("client_id"), form.getFirst("code_verifier")));
        } catch (McpOAuthService.OAuthException e) {
            return error(e.error, e.getMessage());
        }
    }

    private ResponseEntity<?> error(String code, String desc) {
        return ResponseEntity.badRequest().cacheControl(CacheControl.noStore())
                .body(om.createObjectNode().put("error", code).put("error_description", desc));
    }

    /**
     * B9: mijoz IP. Sarlavhaga faqat ichki proksidan kelganda ishoniladi: Caddy/nginx — X-Real-IP (o'zi qo'yadi), cloudflared
     * tunnel — CF-Connecting-IP. Tashqi manzildan kelgan sarlavha soxta bo'lishi mumkin — ulanish manzili olinadi. Ichki manzil va
     * sarlavha yo'q — null (noma'lum: hamma mijoz bitta proksi bo'lib ko'rinmasin, faqat umumiy chegara qo'llanadi).
     */
    static String clientIp(HttpServletRequest req) {
        String remote = req.getRemoteAddr();
        if (!internal(remote)) return remote;
        for (String h : new String[]{"X-Real-IP", "CF-Connecting-IP"}) {
            String v = req.getHeader(h);
            if (v != null && !v.isBlank()) return v.trim();
        }
        return null;
    }

    static boolean internal(String ip) {
        if (ip == null || ip.isBlank()) return true;
        try {
            java.net.InetAddress a = java.net.InetAddress.getByName(ip.trim());   // faqat raqamli manzil — DNS so'rovi yo'q
            return a.isLoopbackAddress() || a.isSiteLocalAddress() || a.isLinkLocalAddress()
                    || (a instanceof java.net.Inet6Address && (a.getAddress()[0] & 0xfe) == 0xfc);   // fc00::/7
        } catch (Exception e) {
            return false;
        }
    }

    String base(HttpServletRequest req) {
        String u = web.url();
        if (u != null && !u.isBlank()) return u.replaceAll("/+$", "");
        String proto = req.getHeader("X-Forwarded-Proto");
        return (proto == null ? req.getScheme() : proto) + "://" + req.getHeader("Host");
    }

    private static String waitPage(McpOAuthRequest r) {
        String js = "<script>(function(){var id='" + r.getId() + "';function tick(){fetch('/oauth/authorize/status?id='+encodeURIComponent(id),"
                + "{cache:'no-store'}).then(function(x){return x.json()}).then(function(s){if(s.redirect){location.replace(s.redirect);return;}"
                + "if(s.status==='PENDING'){setTimeout(tick,2000);return;}document.getElementById('m').textContent="
                + "s.status==='DENIED'?'Rad etildi.':'So\\u2018rov muddati o\\u2018tdi \\u2014 Claude\\u2019da qayta boshlang.';})"
                + ".catch(function(){setTimeout(tick,4000)});}tick();})();</script>";
        return page("Claude ulanish so'rovi",
                "Telegram'da botdan kelgan xabarda <b>«✅ Ruxsat»</b> tugmasini bosing. Xabardagi kod shu kod bilan bir xil bo'lsin:"
                        + "<span class=\"k\">" + r.getShortCode() + "</span><span id=\"m\">Tasdiq kutilmoqda…</span>", js);
    }

    private static String page(String title, String body, String script) {
        return "<!DOCTYPE html><html lang=\"uz\"><head><meta charset=\"UTF-8\">"
                + "<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">"
                + "<title>Касса Назорати</title><style>"
                + "body{background:#EEF1EE;color:#16211C;font:500 15px/1.5 system-ui,-apple-system,Segoe UI,Roboto,sans-serif;"
                + "display:flex;align-items:center;justify-content:center;min-height:100vh;margin:0;padding:20px}"
                + ".c{background:#fff;border:1px solid #D3DBD5;border-top:3px solid #0B6B5D;border-radius:8px;padding:22px 24px;max-width:420px}"
                + "h1{font-size:19px;margin:0 0 8px}p{margin:0;color:#64746C}.k{display:block;font:700 34px/1.2 ui-monospace,monospace;"
                + "letter-spacing:6px;color:#0B6B5D;margin:14px 0}#m{display:block;margin-top:6px}"
                + "@media(prefers-color-scheme:dark){body{background:#0F1513;color:#E4EBE6}.c{background:#17201C;border-color:#2A3630}p{color:#8C9A93}.k{color:#3FB39F}}"
                + "</style></head><body><div class=\"c\"><h1>" + title + "</h1><p>" + body + "</p></div>" + script + "</body></html>";
    }

    private static String esc(String s) {
        return s == null ? "" : s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }
}
