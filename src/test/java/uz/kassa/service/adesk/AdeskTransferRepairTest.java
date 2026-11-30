package uz.kassa.service.adesk;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import uz.kassa.domain.AdeskLink;
import uz.kassa.repo.AdeskLinkRepo;
import uz.kassa.service.adesk.AdeskClient.AdTx;
import uz.kassa.service.adesk.AdeskMsReader.MsMoneyDoc;
import uz.kassa.service.adesk.AdeskMsReader.MsOrg;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * B6.1 (E5): MoySklad'da kiritilgan perevod (manba — MoySklad) Adesk'da sanasi, summasi yoki hisobi o'zgartirilsa, to'liq sinxron
 * Adesk perevodini MoySklad bo'yicha tiklaydi (Adesk perevod legini tahrirlashga ruxsat bermaydi — o'chirib qayta yaratiladi).
 */
class AdeskTransferRepairTest {

    static final String ORG = "org-1", ORG2 = "org-2";
    static final LocalDate START = LocalDate.of(2026, 9, 1), DAY = LocalDate.of(2026, 10, 6);
    static final long CASH = 501L, BANK2 = 503L;

    AdeskConfig cfg;
    AdeskClient ad;
    AdeskLinkRepo repo;
    AdeskSyncService svc;
    Map<String, AdeskLink> db;
    List<AdTx> adesk;          // Adesk'dagi operatsiyalar (soxta)
    long nextId = 9001;
    List<LocalDate> createdOn;

    @BeforeEach
    void setUp() {
        cfg = mock(AdeskConfig.class);
        ad = mock(AdeskClient.class);
        repo = mock(AdeskLinkRepo.class);
        when(cfg.start()).thenReturn(START);
        when(cfg.effectiveEnd()).thenReturn(LocalDate.of(2026, 11, 29));
        when(cfg.today()).thenReturn(LocalDate.of(2026, 11, 29));
        when(cfg.catTransfer()).thenReturn("Перемещение");
        db = new LinkedHashMap<>();
        when(repo.save(any())).thenAnswer(inv -> { AdeskLink l = inv.getArgument(0); db.put(l.getMsKey(), l); return l; });
        when(repo.findByKind(anyString())).thenAnswer(inv -> db.values().stream().filter(l -> l.getKind().equals(inv.getArgument(0))).toList());
        adesk = new ArrayList<>();
        createdOn = new ArrayList<>();
        when(ad.transactions(any(), any())).thenAnswer(inv -> {
            LocalDate a = inv.getArgument(0), b = inv.getArgument(1);
            return adesk.stream().filter(t -> !t.date().isBefore(a) && !t.date().isAfter(b)).toList();
        });
        when(ad.transaction(anyLong())).thenAnswer(inv -> adesk.stream().filter(t -> t.id() == (long) inv.getArgument(0)).findFirst());
        when(ad.createTransfer(anyLong(), anyLong(), any(), any(), anyString())).thenAnswer(inv -> {
            long o = nextId++, i = nextId++;
            BigDecimal amount = inv.getArgument(2);
            LocalDate date = inv.getArgument(3);
            String desc = inv.getArgument(4);
            adesk.add(leg(o, 2, amount, date, inv.getArgument(0), i, desc));
            adesk.add(leg(i, 1, amount, date, inv.getArgument(1), o, desc));
            createdOn.add(date);
            return o;
        });
        doAnswer(inv -> { List<Long> ids = inv.getArgument(0); adesk.removeIf(t -> ids.contains(t.id())); return null; }).when(ad).removeTransactions(anyList());
        svc = new AdeskSyncService(cfg, ad, mock(AdeskMsReader.class), repo, mock(AdeskReverseService.class));
    }

    static AdTx leg(long id, int type, BigDecimal amount, LocalDate date, long acc, long paired, String desc) {
        return new AdTx(id, type, amount, date, acc, null, null, desc, true, false, "", "", "", null, "acc", paired);
    }

    static final MsMoneyDoc OUT = new MsMoneyDoc("mo", "cashout", "02100", DAY, DAY.atTime(10, 0), 15_000_000_00L, 15_000_000_00L, "", 1,
            ORG, ORG + ":CASH", ORG2, "organization", "ei-tr", "", "", true);
    static final MsMoneyDoc IN = new MsMoneyDoc("mi", "paymentin", "07100", DAY, DAY.atTime(10, 0), 15_000_000_00L, 15_000_000_00L, "", 1,
            ORG2, ORG2 + ":acc-2", ORG, "organization", "", "", "", true);

    AdeskRun run() {
        AdeskRun r = new AdeskRun(true, LocalDateTime.of(2026, 11, 29, 21, 0), new AtomicBoolean(false));
        r.orgs = List.of(new MsOrg(ORG, "001 NSB", "", "", "001 NSB"), new MsOrg(ORG2, "003 ITT", "", "", "003 ITT"));
        r.expenseItems = Map.of("ei-tr", "Перемещение");
        r.account.put(ORG + ":CASH", CASH);
        r.account.put(ORG2 + ":acc-2", BANK2);
        return r;
    }

    private Set<String> transfers() {
        AdeskRun r = run();
        last = r;
        return svc.transfers(r, svc.links(r, AdeskLink.MONEY), List.of(OUT, IN));
    }

    AdeskRun last;

    /** Birinchi yurish: perevod yaratilib bog'lanadi; Adesk'dagi leglar qaytariladi. */
    private List<AdTx> converted() {
        assertEquals(Set.of("mo", "mi"), transfers());
        assertEquals(2, adesk.size());
        return new ArrayList<>(adesk);
    }

    private void editInAdesk(LocalDate date, BigDecimal amount) {
        List<AdTx> legs = new ArrayList<>(adesk);
        adesk.clear();
        for (AdTx t : legs) adesk.add(leg(t.id(), t.type(), amount, date, t.accountId(), t.pairedId(), t.description()));
    }

    @Test
    void unchangedTransferIsLeftAlone() {
        converted();
        assertEquals(Set.of("mo", "mi"), transfers());
        verify(ad, times(1)).createTransfer(anyLong(), anyLong(), any(), any(), anyString());
        verify(ad, never()).removeTransactions(anyList());
    }

    @Test
    void dateChangedInAdeskIsRestoredFromMoySklad() {
        List<AdTx> old = converted();
        editInAdesk(DAY.plusDays(1), new BigDecimal("15000000.00"));   // E5: Adesk'da 07.10 ga surilgan
        assertEquals(Set.of("mo", "mi"), transfers());
        verify(ad).removeTransactions(List.of(old.get(0).id(), old.get(1).id()));
        assertEquals(List.of(DAY, DAY), createdOn, "qayta MoySklad sanasi bilan");
        assertTrue(adesk.stream().allMatch(t -> t.date().equals(DAY)), adesk.toString());
        assertEquals(adesk.get(0).id(), db.get("mo").getAdeskId());
        assertEquals(adesk.get(1).id(), db.get("mi").getAdeskId());
        assertEquals(1, last.get("tr.fixed"));
    }

    @Test
    void amountChangedInAdeskIsRestoredFromMoySklad() {
        converted();
        editInAdesk(DAY, new BigDecimal("14000000.00"));
        transfers();
        assertEquals(2, createdOn.size());
        assertTrue(adesk.stream().allMatch(t -> t.amount().compareTo(new BigDecimal("15000000.00")) == 0), adesk.toString());
    }

    /** Davrdan tashqariga surilgan perevod ro'yxatda ko'rinmaydi — id bo'yicha topiladi; ikkinchi nusxa yaratilmaydi. */
    @Test
    void transferMovedOutOfPeriodIsNotDuplicated() {
        converted();
        editInAdesk(LocalDate.of(2027, 2, 1), new BigDecimal("15000000.00"));
        transfers();
        assertEquals(2, adesk.size(), "eski perevod o'chirildi, bittasi qoldi: " + adesk);
        assertTrue(adesk.stream().allMatch(t -> t.date().equals(DAY)));
    }

    /** Adesk'da o'chirilgan perevod — avvalgidek qayta yaratiladi. */
    @Test
    void deletedInAdeskIsRecreated() {
        converted();
        adesk.clear();
        transfers();
        assertEquals(2, createdOn.size());
        verify(ad, never()).removeTransactions(anyList());
    }

    @Test
    void accountChangedInAdeskIsRestoredFromMoySklad() {
        converted();
        List<AdTx> legs = new ArrayList<>(adesk);
        adesk.clear();
        AdTx o = legs.get(0);
        adesk.add(leg(o.id(), 2, o.amount(), o.date(), 502L, o.pairedId(), o.description()));   // Adesk'da boshqa hisobdan
        adesk.add(legs.get(1));
        transfers();
        verify(ad).removeTransactions(List.of(legs.get(0).id(), legs.get(1).id()));
        assertEquals(2, createdOn.size());
        assertTrue(adesk.stream().anyMatch(t -> !t.income() && t.accountId() == CASH), adesk.toString());
    }

    /** Adesk javobi kutilmagan (operatsiya yo'q, boshqa xato) — pul bosqichi to'xtamaydi, perevodga tegilmaydi. */
    @Test
    void unexpectedLookupAnswerDoesNotStopTheRun() {
        converted();
        editInAdesk(LocalDate.of(2027, 2, 1), new BigDecimal("15000000.00"));
        when(ad.transaction(anyLong())).thenThrow(new IllegalStateException("Adesk javobida operatsiya #9001 yo'q"));
        assertEquals(Set.of("mo", "mi"), transfers());
        assertEquals(1, createdOn.size());
        verify(ad, never()).removeTransactions(anyList());
    }

    /** Adesk id bo'yicha javob bermadi — o'chirilgan deb hisoblanmaydi (dublikat bo'lmasin), keyingi to'liq sinxronda qayta. */
    @Test
    void lookupErrorDoesNotCreateDuplicate() {
        converted();
        editInAdesk(LocalDate.of(2027, 2, 1), new BigDecimal("15000000.00"));
        when(ad.transaction(anyLong())).thenThrow(new AdeskHttp.AdeskException(500, 0, "Internal error", false));
        transfers();
        assertEquals(1, createdOn.size());
        verify(ad, never()).removeTransactions(anyList());
    }
}
