package uz.kassa.bot.handlers;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import uz.kassa.bot.Sender;
import uz.kassa.bot.Session;
import uz.kassa.domain.AppUser;
import uz.kassa.domain.Role;
import uz.kassa.repo.AdeskLinkRepo;
import uz.kassa.service.AppVersion;
import uz.kassa.service.AuditService;
import uz.kassa.service.adesk.*;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** B4: «🧊 Muzlatish» ekrani — qiymatlarni ko'rsatish, kiritish, ma'lum korrektirovka, muzlatish va bekor qilish. */
class AdeskFreezeScreenTest {

    AdeskConfig cfg;
    Sender sender;
    AdeskOpeningService opening;
    AuditService audit;
    AdeskHandler h;
    AppUser admin;
    List<AdeskOpeningService.Row> rows;

    @BeforeEach
    void setUp() {
        cfg = mock(AdeskConfig.class);
        sender = mock(Sender.class);
        opening = mock(AdeskOpeningService.class);
        audit = mock(AuditService.class);
        when(cfg.start()).thenReturn(LocalDate.of(2026, 9, 1));
        when(cfg.catAdjust()).thenReturn("Корректировка остатков");
        rows = List.of(new AdeskOpeningService.Row(1, "org-1:acc-1", "NSB р/с", 150_000_000L, null),
                new AdeskOpeningService.Row(2, "org-1:CASH", "Касса · 001 NSB", 26_447_900L, 5_484_500_000L));
        when(opening.rows()).thenReturn(rows);
        when(opening.known()).thenReturn(List.of(new AdeskOpeningService.KnownAdj("org-1:CASH", LocalDate.of(2026, 10, 31), "00009", -5_458_052_100L)));
        h = new AdeskHandler(sender, cfg, mock(AdeskRunner.class), mock(AdeskHttp.class), mock(AdeskMsReader.class), mock(AdeskSyncService.class),
                mock(AdeskLinkRepo.class), audit, mock(AdeskAccountMapper.class), mock(AdeskReverseService.class),
                mock(AppVersion.class), mock(AdeskFixService.class), mock(uz.kassa.mcp.McpOAuthService.class), mock(AdeskMcpPanel.class), opening,
                mock(AdeskCatTableService.class));
        admin = AppUser.builder().id(1L).role(Role.SUPERADMIN).build();
    }

    private String lastEdit() {
        ArgumentCaptor<String> t = ArgumentCaptor.forClass(String.class);
        verify(sender, atLeastOnce()).edit(eq(10L), eq(5), t.capture(), any());
        return t.getValue();
    }

    @Test
    void screenShowsCurrentDraftAndKnownCorrection() {
        h.adminCallback(admin, new Session(), "adz", "", 10L, 5);
        String t = lastEdit();
        assertTrue(t.contains("1. NSB р/с — 1 500 000"), t);
        assertTrue(t.contains("2. Касса · 001 NSB — 264 479 → <b>54 845 000</b>"), t);
        assertTrue(t.contains("31.10.2026") && t.contains("№00009") && t.contains("54 580 521"), t);
        assertTrue(t.contains("muzlatilmagan"), t);
    }

    /** Muzlatilgan holatda yangi qiymat kiritilsa — qo'llash tugmasi ham bo'ladi (aks holda kiritilgan qiymat qo'llab bo'lmasdi). */
    @Test
    void draftWhileFrozenCanBeApplied() {
        when(cfg.openingFrozen()).thenReturn(true);
        h.adminCallback(admin, new Session(), "adz", "", 10L, 5);
        ArgumentCaptor<org.telegram.telegrambots.meta.api.objects.replykeyboard.InlineKeyboardMarkup> kb =
                ArgumentCaptor.forClass(org.telegram.telegrambots.meta.api.objects.replykeyboard.InlineKeyboardMarkup.class);
        verify(sender).edit(eq(10L), eq(5), anyString(), kb.capture());
        List<String> data = kb.getValue().getKeyboard().stream().flatMap(List::stream).map(b -> b.getCallbackData()).toList();
        assertTrue(data.contains("a:adzy"), data.toString());
        assertTrue(data.contains("a:adzx"), data.toString());
    }

    @Test
    void typedValuesGoToDraft() {
        Session s = new Session();
        h.adminCallback(admin, s, "adv", "zop", 10L, 5);
        when(opening.parseOpenings(anyString(), anyList())).thenReturn(Map.of("org-1:CASH", 5_484_500_000L));
        h.onText(admin, s, "2 = 54 845 000", 10L);
        verify(opening).saveDraft(Map.of("org-1:CASH", 5_484_500_000L));
    }

    @Test
    void knownCorrectionIsStored() {
        Session s = new Session();
        h.adminCallback(admin, s, "adv", "zadj", 10L, 5);
        AdeskOpeningService.KnownAdj k = new AdeskOpeningService.KnownAdj("org-1:CASH", LocalDate.of(2026, 10, 31), "00009", -5_458_052_100L);
        when(opening.parseAdjustment(anyString(), anyList())).thenReturn(k);
        h.onText(admin, s, "2 = 31.10.2026 00009 -54 580 521", 10L);
        verify(opening).addKnown(k);
    }

    /**
     * 2026-12-04 (3-qism): 🤖 avtomat 📝 — bitta tugma holatni almashtiradi: o'chiq → sinov → yoqiq → o'chiq. Ekranda hozirgi holat
     * va bir jumlada nima qilishi yoziladi (bola ham tushunsin).
     */
    /** 2026-12-24: ⏸ — ta'mir davrida korrektirovka yozish to'xtatiladi; ekranda holat ko'rinadi, tugma qaytaradi. */
    @Test
    void pauseButtonTogglesCorrectionWriting() {
        when(cfg.openingFrozen()).thenReturn(true);
        when(cfg.autoAdj()).thenReturn("off");
        when(cfg.adjPaused()).thenReturn(false);
        h.adminCallback(admin, new Session(), "adzp", "", 10L, 5);
        verify(cfg).setAdjPaused(true);
        when(cfg.adjPaused()).thenReturn(true);
        h.adminCallback(admin, new Session(), "adz", "", 10L, 5);
        assertTrue(lastEdit().contains("to'xtatilgan"), lastEdit());
        h.adminCallback(admin, new Session(), "adzp", "", 10L, 5);
        verify(cfg).setAdjPaused(false);
    }

    @Test
    void autoCorrectionButtonCyclesOffPreviewOn() {
        when(cfg.openingFrozen()).thenReturn(true);
        when(cfg.autoAdj()).thenReturn("off");
        h.adminCallback(admin, new Session(), "adz", "", 10L, 5);
        String t = lastEdit();
        assertTrue(t.contains("🤖") && t.contains("o'chiq"), t);
        ArgumentCaptor<org.telegram.telegrambots.meta.api.objects.replykeyboard.InlineKeyboardMarkup> kb =
                ArgumentCaptor.forClass(org.telegram.telegrambots.meta.api.objects.replykeyboard.InlineKeyboardMarkup.class);
        verify(sender).edit(eq(10L), eq(5), anyString(), kb.capture());
        List<String> data = kb.getValue().getKeyboard().stream().flatMap(List::stream).map(b -> b.getCallbackData()).toList();
        assertTrue(data.contains("a:adza"), data.toString());
        h.adminCallback(admin, new Session(), "adza", "", 10L, 5);
        verify(cfg).setAutoAdj("preview");
        when(cfg.autoAdj()).thenReturn("preview");
        h.adminCallback(admin, new Session(), "adza", "", 10L, 5);
        verify(cfg).setAutoAdj("on");
        assertTrue(lastEdit().contains("sinov"), lastEdit());
        when(cfg.autoAdj()).thenReturn("on");
        h.adminCallback(admin, new Session(), "adza", "", 10L, 5);
        verify(cfg).setAutoAdj("off");
        verify(audit, times(3)).log(eq(1L), eq("ADESK_SOZLAMA"), eq("settings"), isNull(), startsWith("autoAdj="));
    }

    /** 2026-12-04: kech kiritilgan qator ham ishlaydi — bot avval aniqlagan kuni bilan yozganini o'zi to'g'ri sanaga ko'chiradi. */
    @Test
    void correctionPromptSaysLateEntryIsMovedAutomatically() {
        h.adminCallback(admin, new Session(), "adv", "zadj", 10L, 5);
        verify(sender).edit(eq(10L), eq(5), contains("o'zi shu sanaga ko'chiradi"), any());
    }

    @Test
    void badInputIsExplained() {
        Session s = new Session();
        h.adminCallback(admin, s, "adv", "zop", 10L, 5);
        when(opening.parseOpenings(anyString(), anyList())).thenThrow(new IllegalArgumentException("7-raqamli hisob yo'q (1–2)"));
        h.onText(admin, s, "7 = 100", 10L);
        verify(opening, never()).saveDraft(anyMap());
        verify(sender).send(eq(10L), contains("7-raqamli hisob yo'q"));
    }

    /** ✅ — avval MoySklad 01.09 «Начальный остаток» jami so'raladi; teng bo'lsagina muzlatiladi. */
    @Test
    void freezeAsksForMoySkladTotalAndFreezesWhenEqual() {
        Session s = new Session();
        h.adminCallback(admin, s, "adzy", "", 10L, 5);
        verify(opening, never()).freeze();
        assertTrue(lastEdit().contains("Начальный остаток"), lastEdit());
        when(opening.checkTotal(13_761_939_146L)).thenReturn(new AdeskOpeningService.TotalCheck(13_761_939_146L, 13_761_939_146L, 0));
        when(opening.freeze()).thenReturn(2);
        h.onText(admin, s, "137 619 391,46", 10L);
        verify(opening).freeze();
        verify(audit).log(eq(1L), eq("ADESK_MUZLATISH"), anyString(), any(), contains("2"));
        verify(sender).send(eq(10L), contains("Muzlatildi"), any());
    }

    @Test
    void freezeIsRefusedWhenTotalDiffers() {
        Session s = new Session();
        h.adminCallback(admin, s, "adzy", "", 10L, 5);
        when(opening.checkTotal(anyLong())).thenReturn(new AdeskOpeningService.TotalCheck(8_303_887_046L, 13_761_939_146L, 0));
        h.onText(admin, s, "137 619 391,46", 10L);
        verify(opening, never()).freeze();
        verify(sender).send(eq(10L), argThat(t -> t.contains("Muzlatilmadi") && t.contains("54 580 521")));
    }

    @Test
    void unfreezeIsAudited() {
        h.adminCallback(admin, new Session(), "adzx", "", 10L, 5);
        verify(opening).unfreeze();
        verify(audit).log(eq(1L), eq("ADESK_MUZLATISH"), anyString(), any(), contains("bekor"));
    }
}
