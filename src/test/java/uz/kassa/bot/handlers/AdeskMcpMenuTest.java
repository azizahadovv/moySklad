package uz.kassa.bot.handlers;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.InlineKeyboardMarkup;
import uz.kassa.bot.Sender;
import uz.kassa.domain.AppUser;
import uz.kassa.domain.McpToken;
import uz.kassa.domain.Role;
import uz.kassa.mcp.McpTokenService;
import uz.kassa.service.AuditService;
import uz.kassa.service.adesk.AdeskConfig;
import uz.kassa.service.adesk.AdeskFixService;
import uz.kassa.webapp.WebUrlService;

import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** 📒 Adesk → 🤖 MCP paneli: yoqish, kalit, bekor qilish. */
class AdeskMcpMenuTest {

    Sender sender;
    AdeskConfig cfg;
    McpTokenService tokens;
    AdeskFixService fixes;
    WebUrlService web;
    AuditService audit;
    AdeskMcpPanel panel;
    uz.kassa.mcp.McpOAuthService oauth;
    uz.kassa.repo.AppUserRepo users;
    AppUser admin = AppUser.builder().id(5L).fullName("Aziz").role(Role.SUPERADMIN).telegramId(77L).build();

    @BeforeEach
    void setUp() {
        sender = mock(Sender.class);
        cfg = mock(AdeskConfig.class);
        tokens = mock(McpTokenService.class);
        fixes = mock(AdeskFixService.class);
        web = mock(WebUrlService.class);
        audit = mock(AuditService.class);
        when(web.url()).thenReturn("https://kassa.nsb.uz");
        when(tokens.active()).thenReturn(List.of());
        when(fixes.recent()).thenReturn(List.of());
        oauth = mock(uz.kassa.mcp.McpOAuthService.class);
        users = mock(uz.kassa.repo.AppUserRepo.class);
        when(oauth.owner()).thenReturn(java.util.Optional.of(admin));
        panel = new AdeskMcpPanel(sender, cfg, tokens, fixes, web, audit, oauth, users);
    }

    @Test
    void newKeyShownOnceWithClaudeCodeCommand() {
        when(tokens.issueKey(eq(5L), anyString())).thenReturn("kn_ABCDEF");
        assertTrue(panel.callback(admin, "adqk", "", 77L, 10));
        ArgumentCaptor<String> text = ArgumentCaptor.forClass(String.class);
        verify(sender).send(eq(77L), text.capture());
        assertTrue(text.getValue().contains("claude mcp add --transport http adesk https://kassa.nsb.uz/mcp --header \"Authorization: Bearer kn_ABCDEF\""), text.getValue());
        verify(audit).log(eq(5L), eq("ADESK_MCP_KALIT"), anyString(), isNull(), argThat(p -> !p.contains("kn_ABCDEF")));
    }

    @Test
    void revokeMarksTokenRevoked() {
        assertTrue(panel.callback(admin, "adqr", "12", 77L, 10));
        verify(tokens).revoke(12L);
        verify(audit).log(eq(5L), eq("ADESK_MCP_BEKOR"), anyString(), isNull(), contains("12"));
    }

    @Test
    void toggleWritesSettingAndAudit() {
        when(cfg.mcpEnabled()).thenReturn(false);
        assertTrue(panel.callback(admin, "adqt", "", 77L, 10));
        verify(cfg).setMcpEnabled(true);
        verify(audit).log(eq(5L), eq("ADESK_SOZLAMA"), anyString(), isNull(), eq("mcp=1"));
    }

    @Test
    void menuShowsWarningWhenWebUrlMissing() {
        when(web.url()).thenReturn("");
        panel.callback(admin, "adq", "", 77L, 10);
        ArgumentCaptor<String> text = ArgumentCaptor.forClass(String.class);
        verify(sender).edit(eq(77L), eq(10), text.capture(), any(InlineKeyboardMarkup.class));
        assertTrue(text.getValue().contains("/weburl https://kassa.nsb.uz"), text.getValue());
    }

    @Test
    void menuListsConnectedClaudesWithRevokeButtons() {
        when(cfg.mcpEnabled()).thenReturn(true);
        when(tokens.active()).thenReturn(List.of(McpToken.builder().id(3L).kind(McpToken.OAUTH).name("Claude").userId(5L)
                .expiresAt(Instant.now().plusSeconds(1000)).build()));
        panel.callback(admin, "adq", "", 77L, 10);
        ArgumentCaptor<InlineKeyboardMarkup> kb = ArgumentCaptor.forClass(InlineKeyboardMarkup.class);
        ArgumentCaptor<String> text = ArgumentCaptor.forClass(String.class);
        verify(sender).edit(eq(77L), eq(10), text.capture(), kb.capture());
        assertTrue(text.getValue().contains("https://kassa.nsb.uz/mcp"));
        assertTrue(kb.getValue().getKeyboard().stream().flatMap(List::stream).anyMatch(b -> "a:adqr:3".equals(b.getCallbackData())));
    }

    @Test
    void unknownCommandIsNotHandled() {
        assertFalse(panel.callback(admin, "adqzz", "", 77L, 10));
    }

    /* ---------- MCP egasi (mcp.owner): panelda almashtiriladi, faqat amaldagi ega ---------- */

    AppUser other = AppUser.builder().id(9L).fullName("Ikkinchi").role(Role.SUPERADMIN).telegramId(88L).active(true).build();

    @Test
    void ownerCanHandOverOwnership() {
        when(users.findByRoleAndActiveTrue(Role.SUPERADMIN)).thenReturn(List.of(admin, other));
        when(users.findById(9L)).thenReturn(java.util.Optional.of(other));
        panel.callback(admin, "adqw", "", 77L, 10);
        ArgumentCaptor<InlineKeyboardMarkup> kb = ArgumentCaptor.forClass(InlineKeyboardMarkup.class);
        verify(sender).edit(eq(77L), eq(10), anyString(), kb.capture());
        assertTrue(kb.getValue().getKeyboard().stream().flatMap(List::stream).anyMatch(b -> "a:adqw:9".equals(b.getCallbackData())));
        panel.callback(admin, "adqw", "9", 77L, 10);
        verify(cfg).setMcpOwner(9L);
        verify(audit).log(eq(5L), eq("ADESK_SOZLAMA"), anyString(), isNull(), contains("mcp.owner"));
    }

    @Test
    void onlyTheOwnerCanHandOver() {
        when(users.findById(9L)).thenReturn(java.util.Optional.of(other));
        panel.callback(other, "adqw", "9", 88L, 10);
        verify(cfg, never()).setMcpOwner(anyLong());
    }

    @Test
    void menuShowsTheOwner() {
        panel.callback(admin, "adq", "", 77L, 10);
        ArgumentCaptor<String> t = ArgumentCaptor.forClass(String.class);
        verify(sender).edit(eq(77L), eq(10), t.capture(), any());
        assertTrue(t.getValue().contains("Egasi") && t.getValue().contains("Aziz"), t.getValue());
    }
}
