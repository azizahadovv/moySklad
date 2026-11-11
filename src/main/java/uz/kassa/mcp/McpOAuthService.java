package uz.kassa.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import uz.kassa.bot.Sender;
import uz.kassa.domain.AppUser;
import uz.kassa.domain.McpOAuthClient;
import uz.kassa.domain.McpOAuthRequest;
import uz.kassa.domain.Role;
import uz.kassa.repo.AppUserRepo;
import uz.kassa.repo.McpOAuthClientRepo;
import uz.kassa.repo.McpOAuthRequestRepo;

import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.*;

import static uz.kassa.bot.Keyboards.*;
import static uz.kassa.bot.TextUtil.esc;
import static uz.kassa.domain.McpOAuthRequest.*;

/**
 * 🤖 claude.ai ulanishi (spec §5, §12a): OAuth 2.1 — dinamik ro'yxat (RFC 7591), authorization code + PKCE S256.
 * Brauzer kukisi ishlatilmaydi: /oauth/authorize SuperAdmin'larga Telegram'da «✅ Ruxsat» tugmasi bilan so'rov yuboradi,
 * sahifa ruxsatni kutadi (telefonda Claude ilovasining oynasi va Telegram brauzeri kuki bo'lishmaydi). Ruxsat bergan
 * SuperAdmin — kalit egasi. So'rov va kod 5 daqiqa, kod bir martalik.
 */
@Service
@Slf4j
public class McpOAuthService {

    /** OAuth xatosi: error — RFC 6749 kodi (invalid_request, invalid_grant, …). */
    public static class OAuthException extends RuntimeException {
        public final String error;
        public OAuthException(String error, String description) { super(description); this.error = error; }
    }

    public record PollResult(String status, String redirect) {}

    static final Duration REQUEST_TTL = Duration.ofMinutes(5);
    /** Bir vaqtda kutayotgan ulanish so'rovlari: har biri hamma SuperAdmin'ga Telegram xabari — spam bo'lmasin. */
    static final int MAX_PENDING = 3;
    /** Ro'yxatdagi mijozlar chegarasi; oshsa kalitsiz eskilari o'chiriladi. */
    static final int MAX_CLIENTS = 20;
    /** Claude ilovalarining OAuth qaytish manzillari (boshqa https sayt qabul qilinmaydi). */
    static final Set<String> CLAUDE_CALLBACKS = Set.of("https://claude.ai/api/mcp/auth_callback", "https://claude.com/api/mcp/auth_callback");
    static final String EXPIRED = "EXPIRED";
    private static final SecureRandom RND = new SecureRandom();

    private final McpOAuthClientRepo clients;
    private final McpOAuthRequestRepo requests;
    private final McpTokenService tokens;
    private final AppUserRepo users;
    private final Sender sender;
    private final ObjectMapper om;

    public McpOAuthService(McpOAuthClientRepo clients, McpOAuthRequestRepo requests, McpTokenService tokens, AppUserRepo users,
                           Sender sender, ObjectMapper om) {
        this.clients = clients; this.requests = requests; this.tokens = tokens; this.users = users; this.sender = sender; this.om = om;
    }

    /* ==================== ro'yxat ==================== */

    public JsonNode register(JsonNode body) {
        List<String> uris = new ArrayList<>();
        body.path("redirect_uris").forEach(n -> uris.add(n.asText("")));
        if (uris.isEmpty()) throw new OAuthException("invalid_redirect_uri", "redirect_uris bo'sh");
        for (String u : uris) if (!redirectAllowed(u)) throw new OAuthException("invalid_redirect_uri", "Ruxsat etilmagan redirect_uri: " + u);
        String name = body.path("client_name").asText("Claude").trim();
        purgeClients();
        McpOAuthClient c = McpOAuthClient.builder().clientId("mcp-" + random(18)).name(name.isEmpty() ? "Claude" : cut(name, 200))
                .redirectUris(om.valueToTree(uris).toString()).build();
        clients.save(c);
        ObjectNode r = om.createObjectNode();
        r.put("client_id", c.getClientId());
        r.put("client_name", c.getName());
        ArrayNode ru = r.putArray("redirect_uris");
        uris.forEach(ru::add);
        r.putArray("grant_types").add("authorization_code");
        r.putArray("response_types").add("code");
        r.put("token_endpoint_auth_method", "none");
        r.put("client_id_issued_at", Instant.now().getEpochSecond());
        return r;
    }

    /** Faqat Claude'ning qaytish manzillari yoki shu kompyuterdagi (localhost) mijoz. */
    static boolean redirectAllowed(String u) {
        if (CLAUDE_CALLBACKS.contains(u)) return true;
        try {
            URI x = URI.create(u);
            return "http".equalsIgnoreCase(x.getScheme()) && ("localhost".equals(x.getHost()) || "127.0.0.1".equals(x.getHost()));
        } catch (Exception e) {
            return false;
        }
    }

    /** Chegaradan oshsa — kaliti yo'q eng eski mijozlar o'chiriladi (ochiq ro'yxat cheksiz o'smasin). */
    private void purgeClients() {
        List<McpOAuthClient> all = new ArrayList<>(clients.findAll());
        if (all.size() < MAX_CLIENTS) return;
        Set<String> used = tokens.usedClientIds();
        all.sort(Comparator.comparing(McpOAuthClient::getCreatedAt));
        List<McpOAuthClient> drop = new ArrayList<>();
        for (McpOAuthClient c : all) {
            if (all.size() - drop.size() <= MAX_CLIENTS / 2) break;
            if (!used.contains(c.getClientId())) drop.add(c);
        }
        if (!drop.isEmpty()) clients.deleteAll(drop);
    }

    /** Muddati o'tgan so'rovlar o'chiriladi; hali kutayotganlari soni qaytadi. */
    private int purgeRequests() {
        Instant now = Instant.now();
        List<McpOAuthRequest> old = new ArrayList<>();
        int live = 0;
        for (String st : List.of(PENDING, APPROVED, DENIED, USED))
            for (McpOAuthRequest r : requests.findByStatus(st)) {
                if (r.getExpiresAt().isBefore(now)) old.add(r);
                else if (PENDING.equals(st)) live++;
            }
        if (!old.isEmpty()) requests.deleteAll(old);
        return live;
    }

    /* ==================== avtorizatsiya ==================== */

    public McpOAuthRequest authorize(String clientId, String redirectUri, String responseType, String codeChallenge, String method, String state) {
        McpOAuthClient c = clients.findById(clientId == null ? "" : clientId)
                .orElseThrow(() -> new OAuthException("invalid_client", "Noma'lum client_id"));
        if (!registeredUris(c).contains(redirectUri)) throw new OAuthException("invalid_request", "redirect_uri ro'yxatdan o'tmagan");
        if (!"code".equals(responseType)) throw new OAuthException("unsupported_response_type", "Faqat response_type=code");
        if (!"S256".equals(method) || codeChallenge == null || codeChallenge.isBlank())
            throw new OAuthException("invalid_request", "PKCE S256 majburiy (code_challenge, code_challenge_method=S256)");
        if (purgeRequests() >= MAX_PENDING)
            throw new OAuthException("temporarily_unavailable", "Kutayotgan ulanish so'rovlari ko'p — 5 daqiqadan keyin qayta urining");
        McpOAuthRequest r = McpOAuthRequest.builder().id(random(18)).clientId(clientId).redirectUri(redirectUri).state(state)
                .codeChallenge(codeChallenge).shortCode(shortCode()).expiresAt(Instant.now().plus(REQUEST_TTL)).build();
        requests.save(r);
        String text = "🤖 <b>Claude ulanish so'rovi</b>\n«" + esc(c.getName()) + "» Adesk MCP'ga ulanmoqchi.\nKod: <b>" + r.getShortCode()
                + "</b> — brauzerdagi kod bilan bir xil bo'lsin.\nQaytish manzili: " + esc(hostOf(redirectUri))
                + "\n\n⚠️ Agar hozir o'zingiz ulanmayotgan bo'lsangiz yoki kod boshqa bo'lsa — ❌ Rad bosing.\nRuxsat berasizmi?";
        for (AppUser a : users.findByRoleAndActiveTrue(Role.SUPERADMIN))
            if (a.getTelegramId() != null)
                sender.send(a.getTelegramId(), text, inline(List.of(irow(btn("✅ Ruxsat", "a:adqo:" + r.getId()), btn("❌ Rad", "a:adqx:" + r.getId())))));
        return r;
    }

    /** Telegram tugmasi (a:adqo / a:adqx). */
    public void onTelegram(String reqId, boolean approve, AppUser u, long chatId) {
        if (u == null || u.getRole() != Role.SUPERADMIN) { sender.send(chatId, "⚠️ Faqat SuperAdmin ruxsat beradi."); return; }
        Optional<McpOAuthRequest> o = requests.findById(reqId);
        if (o.isEmpty()) { sender.send(chatId, "⚠️ So'rov topilmadi."); return; }
        McpOAuthRequest r = o.get();
        if (expired(r)) { sender.send(chatId, "⌛ So'rov muddati o'tgan — Claude'da ulanishni qayta boshlang."); return; }
        if (!PENDING.equals(r.getStatus())) { sender.send(chatId, "ℹ️ So'rov allaqachon ko'rib chiqilgan: " + r.getStatus()); return; }
        r.setStatus(approve ? APPROVED : DENIED);
        r.setUserId(u.getId());
        requests.save(r);
        sender.send(chatId, approve ? "✅ Ruxsat berildi (kod " + r.getShortCode() + "). Brauzerda ulanish davom etadi." : "❌ Rad etildi.");
        log.info("MCP OAuth {} — {} ({})", reqId, approve ? "ruxsat" : "rad", u.getFullName());
    }

    /** Sahifa so'rovi: PENDING / APPROVED (redirect — kod bilan, bir marta) / DENIED / EXPIRED (redirect — xato bilan). */
    public PollResult poll(String reqId) {
        McpOAuthRequest r = requests.findById(reqId == null ? "" : reqId).orElse(null);
        if (r == null) return new PollResult(EXPIRED, null);
        if (expired(r) && PENDING.equals(r.getStatus())) return new PollResult(EXPIRED, errorRedirect(r));
        switch (r.getStatus()) {
            case PENDING -> { return new PollResult(PENDING, null); }
            case DENIED -> { return new PollResult(DENIED, errorRedirect(r)); }
            case APPROVED -> {
                if (r.getCodeHash() != null) return new PollResult(APPROVED, null);   // kod allaqachon berilgan
                String code = random(32);
                r.setCodeHash(McpTokenService.sha256(code));
                r.setExpiresAt(Instant.now().plus(REQUEST_TTL));
                requests.save(r);
                return new PollResult(APPROVED, r.getRedirectUri() + (r.getRedirectUri().contains("?") ? "&" : "?") + "code=" + code + stateParam(r));
            }
            default -> { return new PollResult(r.getStatus(), null); }
        }
    }

    /* ==================== token ==================== */

    public JsonNode token(String grantType, String code, String redirectUri, String clientId, String verifier) {
        if (!"authorization_code".equals(grantType)) throw new OAuthException("unsupported_grant_type", "Faqat authorization_code");
        if (code == null || code.isBlank()) throw new OAuthException("invalid_request", "code yo'q");
        McpOAuthRequest r = requests.findByCodeHash(McpTokenService.sha256(code))
                .orElseThrow(() -> new OAuthException("invalid_grant", "Kod noto'g'ri"));
        if (!APPROVED.equals(r.getStatus()) || expired(r)) throw new OAuthException("invalid_grant", "Kod ishlatilgan yoki muddati o'tgan");
        if (!Objects.equals(r.getClientId(), clientId) || !Objects.equals(r.getRedirectUri(), redirectUri))
            throw new OAuthException("invalid_grant", "client_id yoki redirect_uri mos emas");
        if (verifier == null || !r.getCodeChallenge().equals(s256(verifier))) throw new OAuthException("invalid_grant", "PKCE tekshiruvi o'tmadi");
        r.setStatus(USED);
        requests.save(r);
        String name = clients.findById(clientId).map(McpOAuthClient::getName).orElse("Claude");
        String token = tokens.issueOAuth(r.getUserId(), clientId, name);
        ObjectNode out = om.createObjectNode();
        out.put("access_token", token);
        out.put("token_type", "Bearer");
        out.put("expires_in", McpTokenService.TTL.toSeconds());
        return out;
    }

    /* ==================== yordamchilar ==================== */

    private List<String> registeredUris(McpOAuthClient c) {
        List<String> out = new ArrayList<>();
        try { om.readTree(c.getRedirectUris()).forEach(n -> out.add(n.asText())); }
        catch (Exception ignored) {}
        return out;
    }

    private static String hostOf(String uri) {
        try { return URI.create(uri).getHost(); }
        catch (Exception e) { return uri; }
    }

    private static boolean expired(McpOAuthRequest r) { return r.getExpiresAt().isBefore(Instant.now()); }

    private static String errorRedirect(McpOAuthRequest r) {
        return r.getRedirectUri() + (r.getRedirectUri().contains("?") ? "&" : "?") + "error=access_denied" + stateParam(r);
    }

    private static String stateParam(McpOAuthRequest r) {
        return r.getState() == null || r.getState().isEmpty() ? "" : "&state=" + URLEncoder.encode(r.getState(), StandardCharsets.UTF_8);
    }

    static String s256(String verifier) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(verifier.getBytes(StandardCharsets.US_ASCII));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(d);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static String random(int bytes) {
        byte[] b = new byte[bytes];
        RND.nextBytes(b);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(b);
    }

    private static String shortCode() {
        String abc = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";
        StringBuilder s = new StringBuilder();
        for (int i = 0; i < 4; i++) s.append(abc.charAt(RND.nextInt(abc.length())));
        return s.toString();
    }

    private static String cut(String s, int n) { return s.length() > n ? s.substring(0, n) : s; }
}
