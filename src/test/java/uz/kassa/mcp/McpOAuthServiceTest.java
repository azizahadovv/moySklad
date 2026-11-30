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
    uz.kassa.service.adesk.AdeskConfig cfg;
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
        cfg = mock(uz.kassa.service.adesk.AdeskConfig.class);
        svc = new McpOAuthService(clients, requests, tokens, users, sender, OM, cfg);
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
        for (int i = 0; i < McpOAuthService.MAX_PENDING; i++) svc.authorize(c, CB, "code", challenge(VERIFIER), "S256", "s" + i);
        McpOAuthService.OAuthException e = assertThrows(McpOAuthService.OAuthException.class,
                () -> svc.authorize(c, CB, "code", challenge(VERIFIER), "S256", "s4"));
        assertEquals("temporarily_unavailable", e.error);
        verify(sender, times(McpOAuthService.MAX_PENDING)).send(eq(77L), contains("claude.ai"), any(ReplyKeyboard.class));
        verify(sender, times(McpOAuthService.MAX_PENDING)).send(eq(77L), contains("o'zingiz ulanmayotgan"), any(ReplyKeyboard.class));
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

    /* ---------- B9 (AUDIT 3.10-1): IP cheklovi, kutayotgan so'rovlar, bitta SuperAdmin ---------- */

    McpOAuthRequest ask(String clientId, String ip) throws Exception {
        return svc.authorize(clientId, CB, "code", challenge(VERIFIER), "S256", "st", ip);
    }

    /** Bitta IP — bitta kutayotgan so'rov: qayta urinish eskisini almashtiradi (sahifa yangilansa ega 5 daqiqa kutmaydi). */
    @Test
    void sameIpRetryReplacesItsPendingRequest() throws Exception {
        String c = register();
        McpOAuthRequest first = ask(c, "203.0.113.9");
        McpOAuthRequest second = ask(c, "203.0.113.9");
        assertNotEquals(first.getId(), second.getId());
        assertTrue(first.getExpiresAt().isBefore(java.time.Instant.now().plusSeconds(1)), "eskisi yopildi");
        assertEquals(McpOAuthService.EXPIRED, svc.poll(first.getId()).status());
        long pendingFromIp = rs.values().stream().filter(r -> McpOAuthRequest.PENDING.equals(r.getStatus())
                && r.getExpiresAt().isAfter(java.time.Instant.now())).count();
        assertEquals(1, pendingFromIp);
    }

    /** Begona IP so'rov yuborsa ham egasi (boshqa IP) ulanadi. */
    @Test
    void strangerCannotBlockTheOwner() throws Exception {
        String c = register();
        ask(c, "203.0.113.9");
        ask(c, "203.0.113.9");
        assertNotNull(ask(c, "198.51.100.7"), "egasi bloklanmaydi");
    }

    @Test
    void authorizeAttemptsPerIpAreCapped() throws Exception {
        String c = register();
        for (int i = 0; i < McpOAuthService.AUTH_PER_HOUR; i++) {
            McpOAuthRequest r = ask(c, "203.0.113.9");
            r.setStatus(McpOAuthRequest.DENIED);   // kutayotgan qolmasin — faqat soatlik chegara tekshiriladi
        }
        assertThrows(McpOAuthService.OAuthException.class, () -> ask(c, "203.0.113.9"));
        assertNotNull(ask(c, "198.51.100.7"));
    }

    @Test
    void registrationsPerIpAreCapped() throws Exception {
        String body = "{\"client_name\":\"x\",\"redirect_uris\":[\"" + CB + "\"]}";
        for (int i = 0; i < McpOAuthService.REGISTER_PER_HOUR; i++) svc.register(OM.readTree(body), "203.0.113.9");
        McpOAuthService.OAuthException e = assertThrows(McpOAuthService.OAuthException.class, () -> svc.register(OM.readTree(body), "203.0.113.9"));
        assertEquals("temporarily_unavailable", e.error);
        assertNotNull(svc.register(OM.readTree(body), "198.51.100.7"));
    }

    @Test
    void tooManyRedirectUrisAreRefused() throws Exception {
        StringBuilder u = new StringBuilder();
        for (int i = 0; i <= McpOAuthService.MAX_REDIRECTS; i++) u.append(i == 0 ? "" : ",").append("\"http://localhost:").append(3000 + i).append("/cb\"");
        McpOAuthService.OAuthException e = assertThrows(McpOAuthService.OAuthException.class,
                () -> svc.register(OM.readTree("{\"redirect_uris\":[" + u + "]}"), "198.51.100.7"));
        assertEquals("invalid_redirect_uri", e.error);
    }

    /** Ulanish so'rovi faqat bitta SuperAdmin'ga (birinchisi) — har begona so'rov hammaga spam bo'lmasin. */
    @Test
    void onlyOneSuperAdminIsAsked() throws Exception {
        AppUser second = AppUser.builder().id(9L).fullName("Ikkinchi").role(Role.SUPERADMIN).telegramId(88L).build();
        when(users.findByRoleAndActiveTrue(Role.SUPERADMIN)).thenReturn(List.of(second, admin));
        ask(register(), "198.51.100.7");
        verify(sender).send(eq(77L), anyString(), any());
        verify(sender, never()).send(eq(88L), anyString(), any());
    }

    /* ---------- 2026-11-30 user: so'rov faqat MCP egasiga (mcp.owner), faqat u tasdiqlaydi ---------- */

    AppUser owner9 = AppUser.builder().id(9L).fullName("Ega").role(Role.SUPERADMIN).telegramId(88L).active(true).build();

    @Test
    void ownerSettingDecidesWhoIsAsked() throws Exception {
        when(users.findByRoleAndActiveTrue(Role.SUPERADMIN)).thenReturn(List.of(admin, owner9));
        when(cfg.mcpOwner()).thenReturn(9L);
        when(users.findById(9L)).thenReturn(Optional.of(owner9));
        ask(register(), "198.51.100.7");
        verify(sender).send(eq(88L), anyString(), any());
        verify(sender, never()).send(eq(77L), anyString(), any());
    }

    @Test
    void onlyTheOwnerCanApprove() throws Exception {
        when(users.findByRoleAndActiveTrue(Role.SUPERADMIN)).thenReturn(List.of(admin, owner9));
        when(cfg.mcpOwner()).thenReturn(9L);
        when(users.findById(9L)).thenReturn(Optional.of(owner9));
        McpOAuthRequest r = ask(register(), "198.51.100.7");
        svc.onTelegram(r.getId(), true, admin, 77L);
        assertEquals(McpOAuthRequest.PENDING, rs.get(r.getId()).getStatus(), "boshqa SuperAdmin tasdiqlay olmaydi");
        svc.onTelegram(r.getId(), true, owner9, 88L);
        assertEquals(McpOAuthRequest.APPROVED, rs.get(r.getId()).getStatus());
    }

    @Test
    void withoutSettingTheFirstSuperAdminIsTheOwner() {
        when(users.findByRoleAndActiveTrue(Role.SUPERADMIN)).thenReturn(List.of(owner9, admin));
        assertEquals(5L, svc.owner().orElseThrow().getId());
    }
}
