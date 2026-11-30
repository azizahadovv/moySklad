package uz.kassa.bot.handlers;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.InlineKeyboardMarkup;
import uz.kassa.bot.Sender;
import uz.kassa.bot.Session;
import uz.kassa.domain.AppUser;
import uz.kassa.domain.Role;
import uz.kassa.repo.AdeskLinkRepo;
import uz.kassa.service.AppVersion;
import uz.kassa.service.AuditService;
import uz.kassa.service.adesk.*;
import uz.kassa.service.adesk.AdeskClient.AdCategory;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** B5: «🏷 Statyalar jadvali» ekrani — ro'yxat, statya tanlash, saqlash (faqat SuperAdmin, audit bilan). */
class AdeskCatTableScreenTest {

    static final String ZP = "0b1c2d3e-0000-11ee-0a80-000000000001";

    AdeskConfig cfg;
    Sender sender;
    AuditService audit;
    AdeskCatTableService table;
    AdeskHandler h;
    AppUser admin;

    @BeforeEach
    void setUp() {
        cfg = mock(AdeskConfig.class);
        when(cfg.hasToken()).thenReturn(true);
        sender = mock(Sender.class);
        audit = mock(AuditService.class);
        table = mock(AdeskCatTableService.class);
        when(table.rows()).thenReturn(List.of(new AdeskCatTableService.Row(ZP, "Зарплата", 21L, "Ойлик"),
                new AdeskCatTableService.Row("ei-ar", "Аренда", 77L, null)));
        when(table.choices()).thenReturn(List.of(new AdCategory(21L, "Ойлик", 2, false, false), new AdCategory(99L, "Ойлик (офис)", 2, false, false)));
        h = new AdeskHandler(sender, cfg, mock(AdeskRunner.class), mock(AdeskHttp.class), mock(AdeskMsReader.class), mock(AdeskSyncService.class),
                mock(AdeskLinkRepo.class), audit, mock(AdeskAccountMapper.class), mock(AdeskReverseService.class),
                mock(AppVersion.class), mock(AdeskFixService.class), mock(uz.kassa.mcp.McpOAuthService.class), mock(AdeskMcpPanel.class),
                mock(AdeskOpeningService.class), table);
        admin = AppUser.builder().id(1L).role(Role.SUPERADMIN).build();
    }

    private String text() {
        ArgumentCaptor<String> t = ArgumentCaptor.forClass(String.class);
        verify(sender, atLeastOnce()).edit(eq(10L), eq(5), t.capture(), any());
        return t.getValue();
    }

    private List<String> buttons() {
        ArgumentCaptor<InlineKeyboardMarkup> kb = ArgumentCaptor.forClass(InlineKeyboardMarkup.class);
        verify(sender, atLeastOnce()).edit(eq(10L), eq(5), anyString(), kb.capture());
        return kb.getValue().getKeyboard().stream().flatMap(List::stream).map(b -> b.getCallbackData()).toList();
    }

    @Test
    void tableScreenListsRowsAndMarksMissingCategory() {
        h.adminCallback(admin, new Session(), "adk", "0", 10L, 5);
        String t = text();
        assertTrue(t.contains("Зарплата → Ойлик"), t);
        assertTrue(t.contains("Аренда → ⚠️"), t);
        assertTrue(buttons().contains("a:adke:" + ZP + ".0"), buttons().toString());
        buttons().forEach(d -> assertTrue(d.getBytes(java.nio.charset.StandardCharsets.UTF_8).length <= 64, d));
    }

    @Test
    void choiceScreenOffersAdeskOutcomeCategories() {
        h.adminCallback(admin, new Session(), "adke", ZP + ".0", 10L, 5);
        assertTrue(buttons().contains("a:adks:" + ZP + ".99"), buttons().toString());
        buttons().forEach(d -> assertTrue(d.getBytes(java.nio.charset.StandardCharsets.UTF_8).length <= 64, d));
    }

    @Test
    void pickSavesAndAudits() {
        when(table.set(ZP, 99L)).thenReturn(new AdeskCatTableService.Row(ZP, "Зарплата", 99L, "Ойлик (офис)"));
        h.adminCallback(admin, new Session(), "adks", ZP + ".99", 10L, 5);
        verify(table).set(ZP, 99L);
        verify(audit).log(eq(1L), eq("ADESK_SOZLAMA"), eq("settings"), isNull(), contains("Ойлик (офис)"));
        assertTrue(text().contains("✅ Saqlandi"), text());
    }

    /** B7: ⚙️ → «🛒 Chakana savdo» — adesk.retail yoqiladi/o'chiriladi, audit bilan. */
    @Test
    void retailToggleSwitchesSettingAndAudits() {
        when(cfg.retail()).thenReturn(false, true);
        try { h.adminCallback(admin, new Session(), "adrt", "", 10L, 5); }
        catch (RuntimeException menuNeedsMoreMocks) { /* keyin menyu chiziladi — bu test mavzusi emas */ }
        verify(cfg).setRetail(true);
        verify(audit).log(eq(1L), eq("ADESK_SOZLAMA"), eq("settings"), isNull(), eq("retail=1"));
    }

    /** ⚙️ → «↩️ Возврат → Выручка» — adesk.returnsNegative yoqiladi, audit bilan. */
    @Test
    void returnsToggleSwitchesSettingAndAudits() {
        when(cfg.returnsNegative()).thenReturn(false, true);
        try { h.adminCallback(admin, new Session(), "adrn", "", 10L, 5); }
        catch (RuntimeException menuNeedsMoreMocks) { /* keyin menyu chiziladi — bu test mavzusi emas */ }
        verify(cfg).setReturnsNegative(true);
        verify(audit).log(eq(1L), eq("ADESK_SOZLAMA"), eq("settings"), isNull(), eq("returnsNegative=1"));
    }

    @Test
    void notForOthers() {
        AppUser bux = AppUser.builder().id(2L).role(Role.BUXGALTER).build();
        h.adminCallback(bux, new Session(), "adks", ZP + ".99", 10L, 5);
        verify(table, never()).set(anyString(), anyLong());
    }
}
