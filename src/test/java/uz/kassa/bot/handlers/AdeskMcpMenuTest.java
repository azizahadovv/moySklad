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
        panel = new AdeskMcpPanel(sender, cfg, tokens, fixes, web, audit);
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
}
