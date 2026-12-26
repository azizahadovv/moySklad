package uz.kassa.service.adesk;

import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import uz.kassa.domain.AdeskLink;
import uz.kassa.repo.AdeskLinkRepo;
import uz.kassa.service.adesk.AdeskClient.AdCategory;
import uz.kassa.service.adesk.AdeskClient.AdTx;
import uz.kassa.service.adesk.AdeskHttp.AdeskException;
import uz.kassa.service.adesk.AdeskPayFixService.Group;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** 🧰 To'lovlar: oluvchi guruhi bo'yicha belgi yoki statya; ortga qaytarish; qo'lda o'zgartirilganiga tegmaslik. Adesk — xotiradagi soxta. */
class AdeskPayFixServiceTest {

    static final long SETTLE = 90, WAGE = 20, DIV = 21, BUY = 22, OTHER = 23;
    static final LocalDate OCT = LocalDate.of(2026, 10, 10);

    AdeskConfig cfg = mock(AdeskConfig.class);
    AdeskClient ad = mock(AdeskClient.class);
    AdeskLinkRepo repo = mock(AdeskLinkRepo.class);
    AdeskSyncService sync = mock(AdeskSyncService.class);
    AdeskPayFixService svc = new AdeskPayFixService(cfg, ad, repo, sync);
    Map<Long, AdTx> adesk = new LinkedHashMap<>();
    Map<String, AdeskLink> money = new HashMap<>(), fixes = new HashMap<>();
    Map<Long, Group> groups = Map.of(1L, Group.SERVICE);
    List<ObjectNode> sent = new ArrayList<>();
    static final Map<Long, String> NAMES = Map.of(SETTLE, "Xizmat haqi hisob-kitobi *", WAGE, "Заработная плата", DIV, "Дивиденды", BUY, "Закупка товаров", OTHER, "Прочие расходы");

    @BeforeEach
    void setUp() {
        when(cfg.start()).thenReturn(LocalDate.of(2026, 9, 1));
        when(cfg.today()).thenReturn(LocalDate.of(2026, 12, 26));
        when(ad.categories()).thenReturn(List.of(new AdCategory(SETTLE, "Xizmat haqi hisob-kitobi *", 2, false, false), new AdCategory(WAGE, "Заработная плата", 2, false, false),
                new AdCategory(BUY, "Закупка товаров", 2, false, false), new AdCategory(OTHER, "Прочие расходы", 2, false, false)));
        when(ad.transactions(any(), any())).thenAnswer(i -> adesk.values().stream()
                .filter(t -> !t.date().isBefore(i.getArgument(0)) && !t.date().isAfter(i.getArgument(1))).toList());
        when(ad.transaction(anyLong())).thenAnswer(i -> Optional.ofNullable(adesk.get(i.<Long>getArgument(0))));
        doAnswer(i -> { i.<List<ObjectNode>>getArgument(0).forEach(this::update); return null; }).when(ad).updateTransactions(any());
        when(repo.findByKind(AdeskLink.MONEY)).thenAnswer(i -> new ArrayList<>(money.values()));
        when(repo.findByKind(AdeskLink.PAYFIX)).thenAnswer(i -> new ArrayList<>(fixes.values()));
        when(repo.findByKindAndMsKey(eq(AdeskLink.PAYFIX), any())).thenAnswer(i -> Optional.ofNullable(fixes.get(i.<String>getArgument(1))));
        when(repo.save(any())).thenAnswer(i -> {
            AdeskLink l = i.getArgument(0);
            (AdeskLink.PAYFIX.equals(l.getKind()) ? fixes : money).put(l.getMsKey(), l);
            return l;
        });
        when(sync.links(any(), eq(AdeskLink.MONEY))).thenReturn(money);
    }

    void update(ObjectNode n) {
        sent.add(n);
        AdTx t = adesk.get(n.path("id").asLong());
        put(t, n.path("categoryId").asLong(), n.path("isCommitment").asBoolean(), n.has("relatedDate") ? LocalDate.parse(n.path("relatedDate").asText()) : t.accrual());
    }

    void put(AdTx t, long cat, Boolean flag, LocalDate accrual) {
        adesk.put(t.id(), new AdTx(t.id(), t.type(), t.amount(), t.date(), t.accountId(), cat, t.contractorId(), t.description(), false, false, t.importedId(),
                NAMES.get(cat), t.contractorName(), t.projectId(), t.accountName(), null, flag, accrual));
    }

    void pay(long id, LocalDate d, long som, long ctr, long cat, LocalDate accrual) {
        adesk.put(id, new AdTx(id, 2, BigDecimal.valueOf(som), d, 7L, cat, ctr, "izoh " + id, false, false, "imp" + id,
                NAMES.get(cat), "K" + ctr, 77L, "Kassa", null, true, accrual));
        money.put("m" + id, AdeskLink.builder().kind(AdeskLink.MONEY).msKey("m" + id).adeskId(id).name("0" + id).docDate(d).adCat(cat).msType("cashout").status(AdeskLink.OK).build());
    }

    AdeskPayFixService.Scan scan() { return svc.scan(cfg.start(), cfg.today(), groups); }
    int[] apply() { return svc.fix(run(), cfg.start(), cfg.today(), groups); }
    static AdeskRun run() { return new AdeskRun(true, LocalDateTime.now(), new AtomicBoolean()); }
    void assertState(long id, long cat, boolean flag) {
        assertEquals(cat, adesk.get(id).categoryId());
        assertEquals(flag, adesk.get(id).commitment());
    }

    @Test
    void ruleDependsOnPayeeGroup() {
        pay(1, OCT, 500_000, 1, WAGE, null);              // kontragent
        pay(3, OCT, 500_000, 3, WAGE, OCT);               // xodim
        pay(4, OCT, 500_000, 1, DIV, null);               // kontragentga dividend
        pay(5, OCT, 500_000, 1, BUY, null);               // xarajat emas
        pay(6, OCT, 500_000, 3, WAGE, OCT.minusDays(12)); // boshqa oyga hisoblangan
        pay(7, OCT, 500_000, 3, WAGE, null);
        money.get("m7").setOrigin(AdeskLink.FROM_AD);
        assertArrayEquals(new int[]{3, 0}, apply());
        assertState(1, SETTLE, true);
        assertState(3, WAGE, false);
        assertState(4, DIV, false);
        for (long id : List.of(5L, 6L, 7L)) assertEquals(true, adesk.get(id).commitment());
        var again = scan();
        assertTrue(again.changes().isEmpty());
        assertEquals(1, again.skipped().size());
        assertEquals(List.of(6L), again.shifted().stream().map(x -> x.tx().id()).toList());
        assertEquals(SETTLE, money.get("m1").getAdCat());   // «Adesk'da qo'lda o'zgartirilgan» deb sanalmaydi
        sent.forEach(n -> { assertFalse(n.has("description")); assertFalse(n.has("projectId")); });
        assertArrayEquals(new int[]{2, 1, 0}, svc.counts());
    }

    /** Kontragentga oylik boshqa sanaga hisoblangan: sana to'lov kuniga qaytadi, qarz yopiladi; avval bittasi sinaladi. */
    @Test
    void shiftedPaymentToCounterpartyIsSettledAfterOneProbe() {
        LocalDate was = OCT.minusDays(12);
        pay(1, OCT, 900_000, 1, WAGE, was);
        pay(2, OCT, 300_000, 1, WAGE, was);
        pay(3, OCT, 100_000, 3, WAGE, was);   // xodim — tegilmaydi
        pay(4, OCT, 100_000, 1, DIV, was);    // dividend — tegilmaydi
        assertEquals(2, scan().changes().size());
        assertArrayEquals(new int[]{1, 0}, apply());
        assertState(2, SETTLE, true);
        assertEquals(OCT, adesk.get(2L).accrual());
        assertState(1, WAGE, true);
        assertArrayEquals(new int[]{1, 0}, apply());
        assertState(1, SETTLE, true);
        assertTrue(scan().changes().isEmpty());
        assertEquals(List.of(3L, 4L), scan().shifted().stream().map(x -> x.tx().id()).toList());
        assertArrayEquals(new int[]{2, 0, 0}, svc.removeAll(run()));
        for (long id = 1; id <= 2; id++) { assertState(id, WAGE, true); assertEquals(was, adesk.get(id).accrual()); }
    }

    /** Adesk statyani oldi-yu, sanani qoldirdi: xato ko'rinadi, qolganlariga o'tilmaydi, ortga qaytadi. */
    @Test
    void ignoredAccrualDateStopsTheRest() {
        LocalDate was = OCT.minusDays(12);
        pay(1, OCT, 900_000, 1, WAGE, was);
        pay(2, OCT, 300_000, 1, WAGE, was);
        doAnswer(i -> { i.<List<ObjectNode>>getArgument(0).forEach(n -> { n.remove("relatedDate"); update(n); }); return null; }).when(ad).updateTransactions(any());
        assertArrayEquals(new int[]{0, 1}, apply());
        assertArrayEquals(new int[]{0, 1}, apply());
        assertState(1, WAGE, true);
        assertEquals(1, svc.counts()[2]);
        svc.removeAll(run());
        assertState(2, WAGE, true);
        assertEquals(was, adesk.get(2L).accrual());
    }

    /** Bot tuzatgandan keyin odam sanani yana siljitsa — odam qarori ustun. */
    @Test
    void accrualShiftedAgainByHandIsLeft() {
        pay(1, OCT, 500_000, 1, WAGE, OCT.minusDays(12));
        apply();
        put(adesk.get(1L), SETTLE, true, OCT.minusDays(5));
        assertTrue(scan().changes().isEmpty());
        assertEquals(1, scan().skipped().size());
    }

    /** O'z firma yoki xodimga «Закупка» — qarz emas: «Прочие расходы», belgisiz. Egasi MoySklad'da ta'minotchiga almashsa — asliga qaytadi. */
    @Test
    void purchasePaidToOwnFirmOrStaffBecomesExpense() {
        Map<Long, Group> own = new HashMap<>(Map.of(1L, Group.SERVICE, 3L, Group.NONE));
        groups = own;
        pay(1, OCT, 500_000, 1, BUY, null);   // ta'minotchi
        pay(3, OCT, 500_000, 3, BUY, null);   // xodim
        pay(4, OCT, 500_000, 4, BUY, null);   // kimligi noma'lum
        pay(5, OCT, 500_000, 3, BUY, null);
        money.get("m5").setAdCat(WAGE);       // statyasini odam almashtirgan
        assertArrayEquals(new long[]{1, 500_000_00L}, scan().purchases());
        assertArrayEquals(new int[]{1, 0}, apply());
        assertState(3, OTHER, false);
        assertEquals(OTHER, money.get("m3").getAdCat());
        for (long id : List.of(1L, 4L, 5L)) assertState(id, BUY, true);
        assertTrue(scan().changes().isEmpty());
        own.put(3L, Group.SERVICE);
        assertArrayEquals(new int[]{1, 0}, apply());
        assertState(3, BUY, true);
        assertTrue(scan().changes().isEmpty());
        own.put(3L, Group.NONE);
        apply();
        assertArrayEquals(new int[]{1, 0, 0}, svc.removeAll(run()));
        assertState(3, BUY, true);
        assertEquals(BUY, money.get("m3").getAdCat());
    }

    /** «Прочие расходы» topilmasa yoki ikkita bo'lsa — «Закупка»ga tegilmaydi, qolgan to'lovlar tuzatilaveradi. */
    @Test
    void purchaseWaitsWithoutSingleOtherExpenseCategory() {
        groups = Map.of(1L, Group.SERVICE, 3L, Group.NONE);
        when(ad.categories()).thenReturn(List.of(new AdCategory(SETTLE, "Xizmat haqi hisob-kitobi *", 2, false, false), new AdCategory(BUY, "Закупка товаров", 2, false, false)));
        pay(1, OCT, 500_000, 1, WAGE, null);
        pay(3, OCT, 500_000, 3, BUY, null);
        assertArrayEquals(new int[]{1, 0}, apply());
        assertState(3, BUY, true);
        assertEquals(1, scan().skipped().size());
    }

    @Test
    void groupChangeMovesPaymentFromFlagToSettlement() {
        pay(3, OCT, 500_000, 3, WAGE, null);
        apply();
        assertState(3, WAGE, false);
        groups = Map.of(3L, Group.SERVICE);   // avansdan keyin xizmat priyomkasi keldi
        apply();
        assertState(3, SETTLE, true);
        assertArrayEquals(new int[]{1, 0, 0}, svc.removeAll(run()));
        assertState(3, WAGE, true);
        assertEquals(WAGE, money.get("m3").getAdCat());
    }

    @Test
    void manualChangeWins() {
        pay(1, OCT, 500_000, 1, WAGE, null);
        pay(3, OCT, 500_000, 3, WAGE, null);
        pay(9, OCT, 500_000, 3, WAGE, null);
        apply();
        put(adesk.get(3L), WAGE, true, null);   // odam o'zi asl holiga qaytardi
        put(adesk.get(9L), BUY, true, null);    // odam boshqa statyaga o'tkazdi
        assertTrue(scan().changes().isEmpty());
        assertArrayEquals(new int[]{1, 0, 1}, svc.removeAll(run()));
        assertState(1, WAGE, true);
        assertState(9, BUY, true);
        pay(8, OCT, 500_000, 1, WAGE, null);
        money.get("m8").setAdCat(DIV);           // statyasini odam almashtirgan
        assertEquals("statyasi Adesk'da qo'lda o'zgartirilgan", scan().skipped().stream().filter(x -> x.tx().id() == 8).findFirst().orElseThrow().why());
    }

    /** Adesk o'zgartirdi, javob yo'qoldi: eski holat saqlangan — ham davom etadi, ham qaytadi. */
    @Test
    void lostAnswerKeepsOriginalForRollback() {
        pay(1, OCT, 500_000, 1, WAGE, null);
        doAnswer(i -> { i.<List<ObjectNode>>getArgument(0).forEach(this::update); throw new AdeskException(0, 0, "tarmoq xatosi", false); })
                .doAnswer(i -> { i.<List<ObjectNode>>getArgument(0).forEach(this::update); return null; }).when(ad).updateTransactions(any());
        assertArrayEquals(new int[]{0, 1}, apply());
        assertEquals(1, svc.counts()[2]);
        assertArrayEquals(new int[]{1, 0}, apply());
        assertEquals(0, svc.counts()[2]);
        svc.removeAll(run());
        assertState(1, WAGE, true);
    }

    /** Adesk «ok» deydi, lekin belgini qoldiradi — muvaffaqiyat deb ko'rsatilmaydi, qayta uriniladi. */
    @Test
    void silentlyIgnoredChangeIsAnError() {
        pay(3, OCT, 500_000, 3, WAGE, null);
        doNothing().when(ad).updateTransactions(any());
        assertArrayEquals(new int[]{0, 1}, apply());
        assertEquals(1, svc.counts()[2]);
        assertEquals(1, scan().changes().size());
        assertArrayEquals(new int[]{0, 0, 0}, svc.removeAll(run()));   // hech narsa o'zgarmagan — qaytaradigan ham yo'q
        assertState(3, WAGE, true);
    }

    /** Tuzatilgan to'lovning keyingi o'tishi rad etildi: avvalgi tuzatish yo'qolmaydi va ortga qaytadi. */
    @Test
    void rejectedTransitionStaysReversible() {
        pay(3, OCT, 500_000, 3, WAGE, null);
        apply();
        groups = Map.of(3L, Group.SERVICE);
        doThrow(new AdeskException(200, 1, "rad", false)).doAnswer(i -> { i.<List<ObjectNode>>getArgument(0).forEach(this::update); return null; }).when(ad).updateTransactions(any());
        assertArrayEquals(new int[]{0, 1}, apply());
        assertEquals(1, scan().changes().size());
        assertArrayEquals(new int[]{1, 0, 0}, svc.removeAll(run()));
        assertState(3, WAGE, true);
    }

    @Test
    void oneBadPaymentDoesNotBlockTheRest() {
        for (long id = 1; id <= 3; id++) pay(id, OCT, 500_000, 3, WAGE, null);
        doAnswer(i -> {
            List<ObjectNode> l = i.getArgument(0);
            if (l.stream().anyMatch(n -> n.path("id").asLong() == 2)) throw new AdeskException(200, 1, "rad", false);
            l.forEach(this::update);
            return null;
        }).when(ad).updateTransactions(any());
        assertArrayEquals(new int[]{2, 1}, apply());
        assertState(2, WAGE, true);
    }

    @Test
    void trialTakesSmallestOfEachGroupInClosedMonths() {
        pay(1, OCT, 900_000, 1, WAGE, null);
        pay(2, OCT, 300_000, 1, WAGE, null);
        pay(3, OCT, 400_000, 3, WAGE, null);
        pay(4, LocalDate.of(2026, 9, 5), 200_000, 3, WAGE, null);
        pay(5, LocalDate.of(2026, 12, 5), 200_000, 3, WAGE, null);
        var l = svc.trial(run(), groups);
        assertEquals(List.of("03", "02"), l.stream().map(AdeskPayFixService.Trial::number).toList());
        assertEquals(2, fixes.size());
    }

    @Test
    void trialPrefersCategoryAdeskMayRefuse() {
        pay(3, OCT, 400_000, 3, WAGE, null);
        pay(4, OCT, 900_000, 3, DIV, null);
        when(cfg.needCtrCategories()).thenReturn(Set.of(DIV));
        assertEquals(Set.of("Дивиденды"), svc.forced(scan()));
        assertEquals("04", svc.trial(run(), groups).get(0).number());
    }

    @Test
    void trialRevertsWhenAdeskTouchedAnotherField() {
        pay(3, OCT, 400_000, 3, WAGE, null);
        doAnswer(i -> {
            i.<List<ObjectNode>>getArgument(0).forEach(this::update);
            AdTx t = adesk.get(3L);
            adesk.put(3L, new AdTx(3, 2, t.amount(), t.date(), t.accountId(), t.categoryId(), t.contractorId(), "", false, false, t.importedId(),
                    t.categoryName(), t.contractorName(), t.projectId(), t.accountName(), null, t.commitment(), null));
            return null;
        }).when(ad).updateTransactions(any());
        assertThrows(IllegalStateException.class, () -> svc.trial(run(), groups));
        assertState(3, WAGE, true);
    }

    @Test
    void settlementCategoryMustBeSingle() {
        when(ad.categories()).thenReturn(List.of());
        assertThrows(IllegalStateException.class, () -> svc.settleCategory());
        when(ad.categories()).thenReturn(List.of(new AdCategory(1, "Xizmat haqi hisob-kitobi", 2, false, false), new AdCategory(2, "Xizmat haqi hisob-kitobi *", 2, false, false)));
        assertThrows(IllegalStateException.class, () -> svc.settleCategory());
    }
}
