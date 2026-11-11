package uz.kassa.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.ResponseEntity;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.InlineKeyboardMarkup;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.ReplyKeyboard;
import uz.kassa.bot.Sender;
import uz.kassa.domain.*;
import uz.kassa.repo.AppUserRepo;
import uz.kassa.repo.McpOAuthClientRepo;
import uz.kassa.repo.McpOAuthRequestRepo;
import uz.kassa.service.adesk.AdeskConfig;
import uz.kassa.webapp.WebUrlService;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** 🤖 claude.ai ulanishi: OAuth 2.1 + PKCE S256, ruxsat Telegram'dagi ✅ bilan. */
class McpOAuthServiceTest {

    static final ObjectMapper OM = new ObjectMapper();
    static final String CB = "https://claude.ai/api/mcp/auth_callback";
    static final String VERIFIER = "dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk";

    McpOAuthClientRepo clients;
    McpOAuthRequestRepo requests;
    McpTokenService tokens;
    AppUserRepo users;
    Sender sender;
    McpOAuthService svc;
    Map<String, McpOAuthClient> cs = new HashMap<>();
    Map<String, McpOAuthRequest> rs = new HashMap<>();
    AppUser admin = AppUser.builder().id(5L).fullName("Aziz").role(Role.SUPERADMIN).telegramId(77L).build();

    @BeforeEach
    void setUp() {
        clients = mock(McpOAuthClientRepo.class);
        requests = mock(McpOAuthRequestRepo.class);
        tokens = mock(McpTokenService.class);
        users = mock(AppUserRepo.class);
        sender = mock(Sender.class);
        when(clients.save(any())).thenAnswer(i -> { McpOAuthClient c = i.getArgument(0); cs.put(c.getClientId(), c); return c; });
        when(clients.findById(anyString())).thenAnswer(i -> Optional.ofNullable(cs.get(i.<String>getArgument(0))));
        when(requests.save(any())).thenAnswer(i -> { McpOAuthRequest r = i.getArgument(0); rs.put(r.getId(), r); return r; });
        when(requests.findById(anyString())).thenAnswer(i -> Optional.ofNullable(rs.get(i.<String>getArgument(0))));
        when(requests.findByStatus(anyString())).thenAnswer(i -> rs.values().stream().filter(r -> i.getArgument(0).equals(r.getStatus())).toList());
        when(clients.findAll()).thenAnswer(i -> new ArrayList<>(cs.values()));
        when(tokens.usedClientIds()).thenReturn(Set.of());
        when(requests.findByCodeHash(anyString())).thenAnswer(i -> rs.values().stream().filter(r -> i.getArgument(0).equals(r.getCodeHash())).findFirst());
        when(users.findByRoleAndActiveTrue(Role.SUPERADMIN)).thenReturn(List.of(admin));
        when(tokens.issueOAuth(anyLong(), anyString(), anyString())).thenReturn("kno_TOKEN");
        svc = new McpOAuthService(clients, requests, tokens, users, sender, OM);
    }

    static String challenge(String verifier) throws Exception {
        byte[] d = MessageDigest.getInstance("SHA-256").digest(verifier.getBytes(StandardCharsets.US_ASCII));
        return Base64.getUrlEncoder().withoutPadding().encodeToString(d);
    }

    String register() throws Exception {
        JsonNode r = svc.register(OM.readTree("{\"client_name\":\"Claude\",\"redirect_uris\":[\"" + CB + "\"]}"));
        return r.path("client_id").asText();
    }

    @Test
    void registerRejectsNonHttpsRedirect() throws Exception {
        assertThrows(McpOAuthService.OAuthException.class, () -> svc.register(OM.readTree("{\"redirect_uris\":[\"http://evil.example/cb\"]}")));
        assertThrows(McpOAuthService.OAuthException.class, () -> svc.register(OM.readTree("{\"redirect_uris\":[]}")));
        JsonNode ok = svc.register(OM.readTree("{\"client_name\":\"Claude\",\"redirect_uris\":[\"" + CB + "\",\"http://localhost:6274/cb\"]}"));
        assertFalse(ok.path("client_id").asText().isBlank());
        assertEquals("none", ok.path("token_endpoint_auth_method").asText());
    }

    @Test
    void authorizeRequiresS256() throws Exception {
        String c = register();
        assertThrows(McpOAuthService.OAuthException.class, () -> svc.authorize(c, CB, "code", "abc", "plain", "s"));
        assertThrows(McpOAuthService.OAuthException.class, () -> svc.authorize(c, CB, "code", "", "S256", "s"));
        assertThrows(McpOAuthService.OAuthException.class, () -> svc.authorize(c, "https://other/cb", "code", challenge(VERIFIER), "S256", "s"));
        assertThrows(McpOAuthService.OAuthException.class, () -> svc.authorize("unknown", CB, "code", challenge(VERIFIER), "S256", "s"));
    }

    @Test
    void approvedRequestYieldsCodeOnce() throws Exception {
        String c = register();
        McpOAuthRequest req = svc.authorize(c, CB, "code", challenge(VERIFIER), "S256", "st-1");
        ArgumentCaptor<ReplyKeyboard> kb = ArgumentCaptor.forClass(ReplyKeyboard.class);
        verify(sender).send(eq(77L), contains(req.getShortCode()), kb.capture());
        String yes = ((InlineKeyboardMarkup) kb.getValue()).getKeyboard().get(0).get(0).getCallbackData();
        assertEquals("a:adqo:" + req.getId(), yes);
        assertTrue(yes.getBytes().length <= 64);
        assertEquals("PENDING", svc.poll(req.getId()).status());

        svc.onTelegram(req.getId(), true, admin, 77L);
        McpOAuthService.PollResult p = svc.poll(req.getId());
        assertEquals("APPROVED", p.status());
        assertTrue(p.redirect().startsWith(CB + "?code=") && p.redirect().endsWith("&state=st-1"), p.redirect());
        String code = p.redirect().substring((CB + "?code=").length(), p.redirect().indexOf("&state="));
        assertNull(svc.poll(req.getId()).redirect(), "kod faqat bir marta ko'rsatiladi");

        JsonNode t = svc.token("authorization_code", code, CB, c, VERIFIER);
        assertEquals("kno_TOKEN", t.path("access_token").asText());
        assertEquals("Bearer", t.path("token_type").asText());
        assertEquals(7776000, t.path("expires_in").asInt());
        assertThrows(McpOAuthService.OAuthException.class, () -> svc.token("authorization_code", code, CB, c, VERIFIER), "bir martalik");
    }

    @Test
    void pkceMismatchRejected() throws Exception {
        String c = register();
        McpOAuthRequest req = svc.authorize(c, CB, "code", challenge(VERIFIER), "S256", "s");
        svc.onTelegram(req.getId(), true, admin, 77L);
        String r = svc.poll(req.getId()).redirect();
        String code = r.substring((CB + "?code=").length(), r.indexOf("&state="));
        McpOAuthService.OAuthException e = assertThrows(McpOAuthService.OAuthException.class,
                () -> svc.token("authorization_code", code, CB, c, "boshqa-verifier-boshqa-verifier-boshqa-verifier"));
        assertEquals("invalid_grant", e.error);
        verify(tokens, never()).issueOAuth(anyLong(), anyString(), anyString());
    }

    @Test
    void deniedRequestRedirectsAccessDenied() throws Exception {
        String c = register();
        McpOAuthRequest req = svc.authorize(c, CB, "code", challenge(VERIFIER), "S256", "s");
        svc.onTelegram(req.getId(), false, admin, 77L);
        McpOAuthService.PollResult p = svc.poll(req.getId());
        assertEquals("DENIED", p.status());
        assertEquals(CB + "?error=access_denied&state=s", p.redirect());
    }

    @Test
    void expiredRequestRejected() throws Exception {
        String c = register();
        McpOAuthRequest req = svc.authorize(c, CB, "code", challenge(VERIFIER), "S256", "s");
        rs.get(req.getId()).setExpiresAt(Instant.now().minusSeconds(1));
        svc.onTelegram(req.getId(), true, admin, 77L);
        assertEquals("EXPIRED", svc.poll(req.getId()).status());
        verify(sender).send(eq(77L), contains("muddati"));
    }

    @Test
    void approverBecomesTokenOwner() throws Exception {
        String c = register();
        McpOAuthRequest req = svc.authorize(c, CB, "code", challenge(VERIFIER), "S256", "s");
        AppUser bux = AppUser.builder().id(9L).fullName("Bux").role(Role.BUXGALTER).telegramId(9L).build();
        svc.onTelegram(req.getId(), true, bux, 9L);
        assertEquals("PENDING", svc.poll(req.getId()).status(), "SuperAdmin emas — ruxsat bera olmaydi");
        svc.onTelegram(req.getId(), true, admin, 77L);
        String r = svc.poll(req.getId()).redirect();
        String code = r.substring((CB + "?code=").length(), r.indexOf("&state="));
        svc.token("authorization_code", code, CB, c, VERIFIER);
        verify(tokens).issueOAuth(5L, c, "Claude");
    }

    @Test
    void metadataUsesWebUrl() {
        AdeskConfig cfg = mock(AdeskConfig.class);
        when(cfg.mcpEnabled()).thenReturn(true);
        WebUrlService web = mock(WebUrlService.class);
        when(web.url()).thenReturn("https://kassa.nsb.uz");
        McpOAuthController ctl = new McpOAuthController(svc, cfg, web, OM);
        HttpServletRequest req = mock(HttpServletRequest.class);
        ResponseEntity<?> pr = ctl.protectedResource(req);
        JsonNode prj = (JsonNode) pr.getBody();
        assertEquals("https://kassa.nsb.uz/mcp", prj.path("resource").asText());
        assertEquals("https://kassa.nsb.uz", prj.path("authorization_servers").get(0).asText());
        JsonNode as = (JsonNode) ctl.authServer(req).getBody();
        assertEquals("https://kassa.nsb.uz/oauth/authorize", as.path("authorization_endpoint").asText());
        assertEquals("https://kassa.nsb.uz/oauth/token", as.path("token_endpoint").asText());
        assertEquals("https://kassa.nsb.uz/oauth/register", as.path("registration_endpoint").asText());
        assertEquals("S256", as.path("code_challenge_methods_supported").get(0).asText());
        when(cfg.mcpEnabled()).thenReturn(false);
        assertEquals(404, ctl.protectedResource(req).getStatusCode().value());
    }

    /** C1: redirect faqat Claude manzillari va localhost; begona https sayt ro'yxatdan o'tmaydi. */
    @Test
    void registerAcceptsOnlyClaudeCallbacks() throws Exception {
        assertThrows(McpOAuthService.OAuthException.class, () -> svc.register(OM.readTree("{\"redirect_uris\":[\"https://evil.example/cb\"]}")));
        assertThrows(McpOAuthService.OAuthException.class, () -> svc.register(OM.readTree("{\"redirect_uris\":[\"https://claude.ai.evil.example/api/mcp/auth_callback\"]}")));
        svc.register(OM.readTree("{\"redirect_uris\":[\"https://claude.com/api/mcp/auth_callback\"]}"));
        svc.register(OM.readTree("{\"redirect_uris\":[\"http://127.0.0.1:33418/callback\"]}"));
    }

    /** C1: kutayotgan so'rovlar soni cheklangan — SuperAdmin'larni Telegram orqali spam qilib bo'lmaydi. */
    @Test
    void pendingRequestsAreCappedAndMessageShowsWhereItGoes() throws Exception {
        String c = register();
        for (int i = 0; i < 3; i++) svc.authorize(c, CB, "code", challenge(VERIFIER), "S256", "s" + i);
        McpOAuthService.OAuthException e = assertThrows(McpOAuthService.OAuthException.class,
                () -> svc.authorize(c, CB, "code", challenge(VERIFIER), "S256", "s4"));
        assertEquals("temporarily_unavailable", e.error);
        verify(sender, times(3)).send(eq(77L), contains("claude.ai"), any(ReplyKeyboard.class));
        verify(sender, times(3)).send(eq(77L), contains("o'zingiz ulanmayotgan"), any(ReplyKeyboard.class));
        // muddati o'tganlar tozalanadi va joy bo'shaydi
        rs.values().forEach(r -> r.setExpiresAt(Instant.now().minusSeconds(1)));
        svc.authorize(c, CB, "code", challenge(VERIFIER), "S256", "s5");
        verify(requests, atLeastOnce()).deleteAll(anyList());
    }

    /** C1: ro'yxat cheksiz o'smaydi — kalitsiz eski mijozlar o'chiriladi. */
    @Test
    void unusedClientsArePurgedOverTheCap() throws Exception {
        for (int i = 0; i < 25; i++) register();
        verify(clients, atLeastOnce()).deleteAll(anyList());
    }
}
