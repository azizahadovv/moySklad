package uz.kassa.bot.handlers;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import uz.kassa.bot.Sender;
import uz.kassa.domain.AppUser;
import uz.kassa.domain.Role;
import uz.kassa.service.AuditService;
import uz.kassa.service.adesk.*;
import uz.kassa.service.adesk.AdeskDebtService.*;
import uz.kassa.webapp.ExcelReportService;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** 💳 Eski qarzlar ekrani: tartib buzilmaydi — jami teng chiqmasa va sinov bo'lmasa ommaviy yozish boshlanmaydi. */
class AdeskDebtPanelTest {

    Sender sender = mock(Sender.class);
    AdeskConfig cfg = mock(AdeskConfig.class);
    AdeskRunner runner = mock(AdeskRunner.class);
    AdeskDebtService debts = mock(AdeskDebtService.class);
    AdeskBalanceService balance = mock(AdeskBalanceService.class);
    AdeskServiceCostService costs = mock(AdeskServiceCostService.class);
    uz.kassa.service.adesk.AdeskPayFixService pays = mock(uz.kassa.service.adesk.AdeskPayFixService.class);
    final uz.kassa.service.adesk.AdeskStockDocService stock = mock(uz.kassa.service.adesk.AdeskStockDocService.class);
    final uz.kassa.service.adesk.AdeskSyncService sync = mock(uz.kassa.service.adesk.AdeskSyncService.class);
    final uz.kassa.service.adesk.AdeskBatchService batches = mock(uz.kassa.service.adesk.AdeskBatchService.class);
    final AdeskLevelService level = mock(AdeskLevelService.class);
    AdeskDebtPanel p = new AdeskDebtPanel(sender, cfg, runner, debts, balance, costs, pays, sync, stock, batches, level, mock(AuditService.class), mock(ExcelReportService.class));
    AppUser u = AppUser.builder().id(1L).role(Role.SUPERADMIN).build();

    @BeforeEach
    void setUp() {
        when(cfg.start()).thenReturn(LocalDate.of(2026, 9, 1));
        when(cfg.get(anyString())).thenReturn(Optional.empty());
        when(debts.counts()).thenReturn(new int[3]);
        when(pays.counts()).thenReturn(new int[3]);
        when(runner.requestJob(anyString(), any())).thenAnswer(i -> { i.<Consumer<AdeskRun>>getArgument(1).accept(new AdeskRun(true, java.time.LocalDateTime.now(), new java.util.concurrent.atomic.AtomicBoolean())); return true; });
        when(debts.compute()).thenReturn(new Openings(List.of(new Opening("a", "Ali", -123_456_789_012L))));
    }

    @Test
    void nothingIsWrittenBeforeTotalAndTrial() {
        for (String a : List.of("one", "ally", "adjy")) p.callback(u, a, 10L, 5);
        when(cfg.get(AdeskConfig.DEBT_TOTAL)).thenReturn(Optional.of("-100"));
        p.callback(u, "adjy", 10L, 5);   // jami bor, sinov yo'q
        verify(debts, never()).applyOpenings(any(), anyLong(), anyBoolean());
        verify(cfg, never()).setDebtCorrections(true);
        when(debts.counts()).thenReturn(new int[]{1, 0, 0});
        p.callback(u, "adjy", 10L, 5);
        verify(cfg).setDebtCorrections(true);
    }

    @Test
    void balanceReportShowsMonthsAndWritesNothing() {
        when(cfg.today()).thenReturn(LocalDate.of(2026, 12, 25));
        var item = new AdeskBalanceService.Item(true, LocalDate.of(2026, 10, 5), 7L, "Ali", "Зарплата", "x", 1L, 500_000_00L, null);
        when(balance.compute()).thenReturn(new AdeskBalanceService.Result(
                List.of(new AdeskBalanceService.Month(java.time.YearMonth.of(2026, 10), 500_000_00L, -200_000_00L)),
                List.of(new AdeskBalanceService.Payee(7L, "Ali", 500_000_00L, -200_000_00L, 0, false)), List.of(item),
                java.util.Set.of("Зарплата"), java.util.Set.of(), java.util.Set.of("<b>"), 0, 0));
        p.callback(u, "bal", 10L, 5);
        ArgumentCaptor<String> t = ArgumentCaptor.forClass(String.class);
        verify(sender).send(eq(10L), t.capture(), any());
        assertTrue(t.getValue().contains("10.2026: <b>" + uz.kassa.bot.TextUtil.fmtTiyin(300_000_00L) + "</b>"), t.getValue());
        assertTrue(t.getValue().contains("&lt;b&gt;"), t.getValue());
        verify(debts, never()).applyOpenings(any(), anyLong(), anyBoolean());
        verify(cfg, never()).set(anyString(), anyString());
    }

    /** 🟰 Sinov o'tib, olib tashlanmaguncha yoqilmaydi. */
    @Test
    void levelNeedsCheckedTrial() {
        when(cfg.levelFrom()).thenReturn(LocalDate.of(2026, 12, 27));
        when(level.counts()).thenReturn(new int[2]);
        for (int s : new int[]{0, 1}) {
            when(level.trialState()).thenReturn(s);
            p.callback(u, "lva", 10L, 5);
            p.callback(u, "lvy", 10L, 5);
        }
        verify(cfg, never()).setLevel(true);
        when(level.trialState()).thenReturn(2);
        p.callback(u, "lvr", 10L, 5);
        verify(cfg, never()).setLevelRound(anyBoolean());   // tiyinlar alohida, tenglikdan keyin
        p.callback(u, "lvy", 10L, 5);
        verify(cfg).setLevel(true);
    }

    /** 🧰 To'lov qismi tayyor bo'lmaguncha ommaviy yozish yopiq — sinovdan keyin ham. */
    @Test
    void bulkServiceCostsAreClosed() {
        when(costs.counts()).thenReturn(new int[]{1, 0});
        when(costs.apply(any(), eq(true))).thenReturn(new AdeskServiceCostService.Outcome(1, 0, 0, 0, 0, "№1", LocalDate.of(2026, 10, 7), 600_000_00L));
        for (String a : List.of("sc1", "sca", "scy")) p.callback(u, a, 10L, 5);
        verify(costs, never()).apply(any(), eq(false));
        verify(cfg, never()).setServiceCosts(true);
        // uchala sinovdan keyin ochiladi: tasdiq oynasi hali yozmaydi, «Ha» yozadi
        when(pays.counts()).thenReturn(new int[]{1, 1, 0});
        when(costs.apply(any(), eq(false))).thenReturn(new AdeskServiceCostService.Outcome(1, 0, 0, 0, 0, "", null, 0));
        p.callback(u, "sca", 10L, 5);
        verify(costs, never()).apply(any(), eq(false));
        p.callback(u, "scy", 10L, 5);
        verify(costs).apply(any(), eq(false));
        verify(cfg).setServiceCosts(true);
    }

    @Test
    void totalIsStoredOnlyWhenEqual() {
        p.onTotal(u, "−1 234 567 890,12", 10L);
        verify(cfg).set(AdeskConfig.DEBT_TOTAL, "-123456789012");
        p.onTotal(u, "-1 240 000 000,12", 10L);
        verify(cfg).set(AdeskConfig.DEBT_TOTAL, "");
    }

    @Test
    void trialMessageNamesTheMonthToCheck() {
        when(cfg.get(AdeskConfig.DEBT_TOTAL)).thenReturn(Optional.of("-123456789012"));
        when(debts.applyOpenings(any(), anyLong(), eq(true))).thenReturn(new Outcome(1, 0, 0, 0, 5, "Ali <x>"));
        p.callback(u, "one", 10L, 5);
        ArgumentCaptor<String> t = ArgumentCaptor.forClass(String.class);
        verify(sender).send(eq(10L), t.capture(), any());
        assertTrue(t.getValue().contains("08.2026") && t.getValue().contains("Ali &lt;x&gt;"), t.getValue());
    }

    /** 👤 Tekshirilmaguncha yoqilmaydi; tekshirilgach tasdiq bilan yoqiladi. */
    @Test
    void payAgentsNeedCheckFirst() {
        when(sync.agentDiffs()).thenReturn(null);
        p.callback(u, "payy", 10L, 5);
        verify(cfg, never()).setPayAgents(true);
        when(sync.agentDiffs()).thenReturn(List.of());
        p.callback(u, "pay", 10L, 5);
        verify(cfg, never()).setPayAgents(true);
        p.callback(u, "payy", 10L, 5);
        verify(cfg).setPayAgents(true);
        verify(runner).requestRun(true, 10L);
    }

    /** 📦 Ikkala tur sinalmaguncha ommaviy yozish yopiq. */
    @Test
    void bulkStockDocsNeedBothTrials() {
        when(stock.counts()).thenReturn(new int[]{1, 0, 0});
        p.callback(u, "sta", 10L, 5);
        p.callback(u, "sty", 10L, 5);
        verify(stock, never()).apply(any());
        when(stock.counts()).thenReturn(new int[]{1, 1, 0});
        when(stock.apply(any())).thenReturn(new uz.kassa.service.adesk.AdeskStockDocService.Outcome(5, 0, 0, 0, 0));
        p.callback(u, "sta", 10L, 5);
        verify(stock, never()).apply(any());
        p.callback(u, "sty", 10L, 5);
        verify(stock).apply(any());
        verify(cfg).setStockDocs(true);
    }

    @Test
    void returnedGoodsAndOpeningQuantitiesNeedATrialFirst() {
        when(cfg.stockDocs()).thenReturn(true);
        when(batches.counts()).thenReturn(new int[2]);
        for (String a : List.of("sra", "sry", "sba", "sby")) p.callback(u, a, 10L, 5);
        verify(cfg, never()).setStockReturns(anyBoolean());
        verify(batches, never()).apply(any());
        when(stock.returnsCount()).thenReturn(1);
        when(batches.counts()).thenReturn(new int[]{1, 0});
        when(stock.apply(any())).thenReturn(new uz.kassa.service.adesk.AdeskStockDocService.Outcome(2, 0, 0, 0, 0));
        p.callback(u, "sry", 10L, 5);
        verify(cfg).setStockReturns(true);
        when(batches.apply(any())).thenAnswer(i -> { i.<AdeskRun>getArgument(0).capital("Monoblok", 500_00L); return new uz.kassa.service.adesk.AdeskBatchService.Outcome(1, 1, 1, 500_00L); });
        p.callback(u, "sby", 10L, 5);
        verify(cfg, never()).setStockBatches(true);   // qolgani bor — avtomatik yoqilmaydi
        verify(sender).send(eq(10L), contains("Собрать заново"));
        for (String a : List.of("sro", "sbo")) p.callback(u, a, 10L, 5);
        verify(stock, never()).removeReturns(any());
        verify(batches, never()).removeAll(any());
    }

    @Test
    void minusFixIsConfirmedAndNeedsStockDocsOn() {
        when(stock.minusPlan(any())).thenReturn(new uz.kassa.service.adesk.AdeskStockDocService.MinusPlan(1, 1_200_00L, 0, 0, 1, List.of("Kabel"),
                List.of(new uz.kassa.service.adesk.AdeskStockDocService.MinusItem("Monoblok", "12", 1_200_00L)),
                List.of(new uz.kassa.service.adesk.AdeskStockDocService.FreeDoc("D7", LocalDate.of(2026, 9, 15), "Televizor 5"))));
        p.callback(u, "stm", 10L, 5);
        verify(sender).send(eq(10L), argThat((String s) -> s != null && s.contains("№D7") && s.contains("Televizor 5") && s.contains("• Kabel")), any(org.telegram.telegrambots.meta.api.objects.replykeyboard.InlineKeyboardMarkup.class));
        verify(cfg, never()).setStockMinus(anyBoolean());
        p.callback(u, "stmy", 10L, 5);
        verify(cfg, never()).setStockMinus(anyBoolean());
        when(cfg.stockDocs()).thenReturn(true);
        when(stock.apply(any())).thenReturn(new uz.kassa.service.adesk.AdeskStockDocService.Outcome(0, 1, 0, 0, 0));
        p.callback(u, "stmy", 10L, 5);
        verify(cfg).setStockMinus(true);
        verify(stock).apply(any());
        p.callback(u, "stmo", 10L, 5);
        verify(cfg, never()).setStockMinus(false);
    }
}
