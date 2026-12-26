package uz.kassa.service.adesk;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import uz.kassa.domain.AdeskLink;
import uz.kassa.repo.AdeskLinkRepo;
import uz.kassa.service.adesk.AdeskClient.*;
import uz.kassa.service.adesk.AdeskMsReader.*;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** ⚖️ Balans farqi: qaysi yozuv balansni buzadi, qaysi biri buzmaydi. */
class AdeskBalanceServiceTest {

    static final long SUM = 1_000_000_00L;   // 1 mln so'm, tiyinda
    static final LocalDate OCT = LocalDate.of(2026, 10, 5);

    AdeskConfig cfg = mock(AdeskConfig.class);
    AdeskClient ad = mock(AdeskClient.class);
    AdeskMsReader msr = mock(AdeskMsReader.class);
    AdeskLinkRepo repo = mock(AdeskLinkRepo.class);
    AdeskBalanceService svc = new AdeskBalanceService(cfg, ad, msr, repo);
    List<AdTx> txs = new ArrayList<>();
    List<MsGoodsDoc> supplies = new ArrayList<>();
    List<AdeskLink> commits = new ArrayList<>();

    @BeforeEach
    void setUp() {
        when(cfg.start()).thenReturn(LocalDate.of(2026, 9, 1));
        when(cfg.effectiveEnd()).thenReturn(LocalDate.of(2026, 11, 30));
        when(cfg.needCtrCategories()).thenReturn(Set.of(2L));
        when(ad.categories()).thenReturn(List.of(new AdCategory(1, "Зарплата", 2, false, false), new AdCategory(2, "Закупка товаров", 2, false, false),
                new AdCategory(3, "Перемещение", 2, true, false), new AdCategory(4, "Проценты по кредиту", 2, false, false)));
        when(ad.transactions(any(), any())).thenReturn(txs);
        when(ad.products()).thenReturn(List.of(new AdProduct(50, "Ish haqi", "", 2), new AdProduct(51, "Ustanovka", "", 1)));
        when(msr.goodsDocs(anyString(), any(), any(), any())).thenReturn(List.of());
        when(msr.goodsDocs(eq("supply"), any(), any(), any())).thenReturn(supplies);
        when(repo.findByKind(anyString())).thenReturn(List.of());
        when(repo.findByKind(AdeskLink.PRODUCT)).thenReturn(List.of(link("svc", 50), link("good", 51)));
        when(repo.findByKind(AdeskLink.CONTRACTOR)).thenReturn(List.of(link("a", 11), link("b", 12)));
        when(repo.findByKind(AdeskLink.COMMIT)).thenReturn(commits);
    }

    static AdeskLink link(String key, long id) { return AdeskLink.builder().msKey(key).adeskId(id).name(key).status(AdeskLink.OK).build(); }

    void pay(long ctr, long cat, String name, long mln, Boolean flag, LocalDate accrual) {
        txs.add(new AdTx(txs.size() + 1, 2, BigDecimal.valueOf(mln * 1_000_000), OCT, 1L, cat, ctr, "", false, false, "", name, "c" + ctr, null, "", null, flag, accrual));
    }

    void supply(String id, String agent, long sum, boolean linked, MsPos... pos) {
        supplies.add(new MsGoodsDoc(id, "supply", id, OCT, sum, "o", agent, "counterparty", "", true, List.of(pos), "", "", 1, sum));
        if (linked) commits.add(link(id, 900 + commits.size()));
    }

    AdeskBalanceService.Month oct(AdeskBalanceService.Result r) {
        return r.months().stream().filter(m -> m.month().equals(YearMonth.of(2026, 10))).findFirst().orElseThrow();
    }

    @Test
    void expensePaymentAddsAndServiceReceiptSubtracts() {
        pay(11, 1, "Зарплата", 5, true, null);
        supply("s1", "a", 3 * SUM, true, new MsPos("svc", "service", 1, 3 * SUM));
        var r = svc.compute();
        assertEquals(5 * SUM, oct(r).payments());
        assertEquals(-3 * SUM, oct(r).services());
        assertEquals(2 * SUM, oct(r).net());
        assertEquals(3, r.months().size());   // bo'sh oylar ham ko'rinadi
        assertEquals(2 * SUM, r.payees().get(0).net());
        assertEquals(0, r.paidWithoutService());
    }

    @Test
    void purchaseTransferAndUnflaggedPaymentsDoNotCount() {
        pay(11, 2, "Закупка товаров", 5, true, null);
        pay(11, 3, "Перемещение", 5, true, null);
        pay(11, 1, "Зарплата", 5, false, null);   // belgi olingan — balans joyida
        assertEquals(0, svc.compute().payments());
        pay(11, 4, "Проценты по кредиту", 2, null, null);   // foiz — xarajat; belgi kelmagan
        var r = svc.compute();
        assertEquals(2 * SUM, r.payments());
        assertEquals(1, r.unknownFlag());
    }

    /** Nomi «xizmat», lekin Adesk'da tovar — ombor orqali o'tadi, balansni buzmaydi. Aralash hujjatda faqat xizmat qatori sanaladi. */
    @Test
    void goodsTypedServiceIsNotCounted() {
        supply("s1", "a", 10 * SUM, true, new MsPos("good", "service", 1, 10 * SUM));
        supply("s2", "b", 7 * SUM, true, new MsPos("good", "product", 2, 3 * SUM), new MsPos("svc", "service", 1, SUM));
        supply("s3", "a", 9 * SUM, false, new MsPos("svc", "service", 1, 9 * SUM));   // Adesk'da yo'q
        assertEquals(-SUM, svc.compute().services());
    }

    @Test
    void flagsHiddenAndDoubleExpense() {
        pay(11, 2, "Закупка товаров", 8, true, null);
        supply("s1", "a", 6 * SUM, true, new MsPos("svc", "service", 1, 6 * SUM));
        pay(12, 1, "Зарплата", 4, true, null);
        pay(12, 1, "Зарплата", 9, true, LocalDate.of(2026, 9, 28));   // qarzi teskari majburiyat bilan yopilgan
        supply("s2", "b", 4 * SUM, true, new MsPos("good", "product", 1, 4 * SUM));
        var r = svc.compute();
        assertEquals(List.of(11L), r.hiddenExpense().stream().map(AdeskBalanceService.Payee::id).toList());
        assertEquals(List.of(12L), r.maybeDouble().stream().map(AdeskBalanceService.Payee::id).toList());
        assertEquals(1, r.shiftedAccrual().size());
        assertEquals(4 * SUM, r.payments());
        verify(ad, never()).updateTransactions(any());
        verify(repo, never()).save(any());
    }

    /** 2026-12-26: dividend ham kapitalni kamaytiradi; belgisiz kredit/NMA to'lovi — minus; xarajati yozilgan xizmat sanalmaydi. */
    @Test
    void dividendsPlainLoansAndWrittenServices() {
        pay(11, 3, "Дивиденды / вывод прибыли", 39, true, null);
        pay(11, 5, "Кредит +%", 15, false, null);
        pay(11, 6, "Покупка НМА", 12, false, null);
        pay(11, 3, "Перемещение", 7, false, null);
        pay(11, 1, "Зарплата", 2, false, null);
        supply("s1", "a", 6 * SUM, true, new MsPos("svc", "service", 1, 6 * SUM));
        supply("s2", "a", 5 * SUM, true, new MsPos("svc", "service", 1, 5 * SUM));
        when(repo.findByKind(AdeskLink.SVCCOST)).thenReturn(List.of(link("s1", 700)));
        var m = oct(svc.compute());
        assertEquals(39 * SUM, m.payments());
        assertEquals(-27 * SUM, m.other());
        assertEquals(-5 * SUM, m.services());
        assertEquals(7 * SUM, m.net());
        supplies.remove(1);
        assertEquals(List.of(11L), svc.compute().maybeDouble().stream().map(AdeskBalanceService.Payee::id).toList());   // endi to'lovi ikkinchi xarajat
    }

    @Test
    void readsFlagAndAccrualFromAdeskAnswer() throws Exception {
        AdeskHttp http = mock(AdeskHttp.class, withSettings().defaultAnswer(CALLS_REAL_METHODS));
        var om = new com.fasterxml.jackson.databind.ObjectMapper();
        doReturn(om.readTree("{\"transaction\":{\"id\":7,\"type\":2,\"amount\":\"10\",\"dateIso\":\"2026-12-02\",\"relatedDate\":\"26.11.2026\",\"isCommitment\":true}}"))
                .when(http).get(anyString(), any());
        AdTx t = new AdeskClient(http).transaction(7).orElseThrow();
        assertEquals(Boolean.TRUE, t.commitment());
        assertEquals(LocalDate.of(2026, 11, 26), t.accrual());
    }
}
