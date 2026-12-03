package uz.kassa.service.adesk;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import uz.kassa.config.AppProps;
import uz.kassa.domain.AdeskLink;
import uz.kassa.repo.AdeskLinkRepo;
import uz.kassa.service.adesk.AdeskClient.AdTx;
import uz.kassa.service.moysklad.MoySkladClient;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** B4: «🧊 Muzlatish» — 01.09 boshlang'ich qoldiqlarini tekshirib muzlatish va ma'lum korrektirovkani (sana, №) kiritish. */
class AdeskOpeningServiceTest {

    AdeskConfig cfg;
    AdeskLinkRepo repo;
    AdeskOpeningService svc;
    Map<String, String> store;
    List<AdeskLink> links;

    @BeforeEach
    void setUp() {
        cfg = mock(AdeskConfig.class);
        repo = mock(AdeskLinkRepo.class);
        store = new HashMap<>();
        when(cfg.get(anyString())).thenAnswer(inv -> Optional.ofNullable(store.get((String) inv.getArgument(0))).filter(v -> !v.isBlank()));
        doAnswer(inv -> { store.put(inv.getArgument(0), inv.getArgument(1)); return null; }).when(cfg).set(anyString(), anyString());
        links = new ArrayList<>(List.of(
                AdeskLink.builder().kind(AdeskLink.ACCOUNT).msKey("org-1:CASH").adeskId(501L).name("Касса · 001 NSB").hash("26447900").status(AdeskLink.OK).build(),
                AdeskLink.builder().kind(AdeskLink.ACCOUNT).msKey("org-1:acc-1").adeskId(502L).name("NSB р/с").hash("150000000").status(AdeskLink.OK).build(),
                AdeskLink.builder().kind(AdeskLink.ACCOUNT).msKey("org-9:CASH").adeskId(509L).name("Eski").hash("1").status(AdeskLink.DELETED).build()));
        when(repo.findByKind(AdeskLink.ACCOUNT)).thenReturn(links);
        when(repo.save(any())).thenAnswer(inv -> inv.getArgument(0));
        svc = new AdeskOpeningService(cfg, repo);
    }

    @Test
    void rowsAreLinkedAccountsByName() {
        List<AdeskOpeningService.Row> rows = svc.rows();
        assertEquals(2, rows.size(), "faqat bog'langan hisoblar");
        assertEquals("NSB р/с", rows.get(0).name());
        assertEquals("Касса · 001 NSB", rows.get(1).name());
        assertEquals(26447900L, rows.get(1).current());
    }

    @Test
    void openingLinesAreParsedByRowNumber() {
        List<AdeskOpeningService.Row> rows = svc.rows();
        Map<String, Long> m = svc.parseOpenings("2 = 54 845 000\n1 = 1 500 000,50", rows);
        assertEquals(Map.of("org-1:CASH", 54_845_000_00L, "org-1:acc-1", 1_500_000_50L), m);
        assertThrows(IllegalArgumentException.class, () -> svc.parseOpenings("7 = 100", rows), "bunday raqam yo'q");
        assertThrows(IllegalArgumentException.class, () -> svc.parseOpenings("2 = abc", rows));
    }

    @Test
    void knownCorrectionIsParsed() {
        List<AdeskOpeningService.Row> rows = svc.rows();
        AdeskOpeningService.KnownAdj k = svc.parseAdjustment("2 = 31.10.2026 00009 -54 580 521", rows);
        assertEquals("org-1:CASH", k.accountKey());
        assertEquals(LocalDate.of(2026, 10, 31), k.date());
        assertEquals("00009", k.number());
        assertEquals(-54_580_521_00L, k.signedTiyin());
        svc.addKnown(k);
        assertEquals(List.of(k), AdeskOpeningService.parseKnown(store.get(AdeskConfig.KNOWN_ADJ)));
    }

    /** 2026-12-03 (1-band): summa 0 — MoySklad'da o'chirilgan korrektirovka ro'yxatdan chiqadi (sinxron Adesk'dagisini ham oladi). */
    @Test
    void zeroAmountRemovesAKnownCorrection() {
        List<AdeskOpeningService.Row> rows = svc.rows();
        svc.addKnown(svc.parseAdjustment("2 = 31.10.2026 00009 -54 580 521", rows));
        svc.addKnown(svc.parseAdjustment("2 = 31.10.2026 00009 0", rows));
        assertEquals(List.of(), AdeskOpeningService.parseKnown(store.get(AdeskConfig.KNOWN_ADJ)));
    }

    @Test
    void freezeWritesDraftValuesAndFlag() {
        List<AdeskOpeningService.Row> rows = svc.rows();
        svc.saveDraft(svc.parseOpenings("2 = 54 845 000", rows));
        assertEquals(54_845_000_00L, svc.rows().get(1).value(), "qoralama ko'rinadi");
        assertNotEquals("1", store.get(AdeskConfig.OPENING_FROZEN));
        int n = svc.freeze();
        assertEquals(2, n);
        assertEquals("1", store.get(AdeskConfig.OPENING_FROZEN));
        assertEquals("5484500000", links.get(0).getHash(), "Касса · 001 NSB — 54 845 000");
        assertEquals("150000000", links.get(1).getHash(), "o'zgartirilmagan hisob — joriy qiymat");
        assertTrue(store.getOrDefault(AdeskConfig.OPENING_DRAFT, "").isBlank(), "qoralama tozalanadi");
    }

    /** 2026-11-29 user qo'shimchasi: muzlatishdan oldin MoySklad 01.09 «Начальный остаток» jami bilan solishtiriladi. */
    @Test
    void totalCheckComparesWithMoySkladOpening() {
        svc.saveDraft(svc.parseOpenings("2 = 54 845 000", svc.rows()));
        AdeskOpeningService.TotalCheck ok = svc.checkTotal(54_845_000_00L + 150_000_000L);
        assertTrue(ok.ok());
        AdeskOpeningService.TotalCheck bad = svc.checkTotal(13_761_939_146L);
        assertFalse(bad.ok());
        assertEquals(13_761_939_146L - (54_845_000_00L + 150_000_000L), bad.diff());
        assertEquals(13_761_939_146L, AdeskOpeningService.parseSum("137 619 391,46"));
    }

    @Test
    void unfreezeReturnsToRecalculation() {
        store.put(AdeskConfig.OPENING_FROZEN, "1");
        svc.unfreeze();
        assertEquals("0", store.get(AdeskConfig.OPENING_FROZEN));
    }

    /** B4.3: «Корректировка остатков» statyali Adesk operatsiyasi MoySklad'ga yozilmaydi (aylana bo'lmasin). */
    @Test
    void reverseDoesNotWriteCorrectionsToMoySklad() {
        AdeskConfig c = mock(AdeskConfig.class);
        MoySkladClient ms = mock(MoySkladClient.class);
        AppProps props = mock(AppProps.class, RETURNS_DEEP_STUBS);
        when(props.getMoysklad().getBaseUrl()).thenReturn("https://ms");
        when(c.reverse()).thenReturn(true);
        when(c.catTransfer()).thenReturn("Перемещение");
        when(c.catAdjust()).thenReturn("Корректировка остатков");
        when(c.today()).thenReturn(LocalDate.of(2026, 11, 29));
        when(c.zone()).thenReturn(java.time.ZoneId.of("Asia/Tashkent"));
        when(ms.postEntity(anyString(), anyString())).thenReturn(JsonNodeFactory.instance.objectNode().put("id", "x"));
        AdeskLinkRepo rp = mock(AdeskLinkRepo.class);
        when(rp.findByKindAndMsKey(anyString(), anyString())).thenReturn(Optional.empty());
        AdeskReverseService rev = new AdeskReverseService(c, ms, rp, props, mock(AdeskClient.class));
        AdeskRun r = new AdeskRun(false, LocalDateTime.of(2026, 11, 29, 12, 0), new AtomicBoolean(false));
        r.orgs = List.of();
        r.expenseItems = Map.of();
        r.accountByAd.put(501L, "org-1:CASH");
        AdTx corr = new AdTx(9100L, 2, new BigDecimal("100.00"), LocalDate.of(2026, 11, 29), 501L, 32L, null, "", false, false, "",
                "Корректировка остатков", "", null, "Касса", null);
        rev.handle(r, List.of(corr));
        verify(ms, never()).postEntity(anyString(), anyString());
    }

    /**
     * P&L'dan chiqarish (user: Adesk veb API statyasida pnlSection = exclude/default): Adesk ro'yxatda maydonni bersa — tekshiriladi,
     * P&L'ga kirsa kunlik hisobotda ⚠️; bermasa — jim (noma'lum, Adesk'da qo'lda belgilanadi).
     */
    @Test
    void pnlSectionIsReadAndReported() {
        AdeskHttp http = mock(AdeskHttp.class);
        com.fasterxml.jackson.databind.node.ObjectNode root = JsonNodeFactory.instance.objectNode();
        var arr = root.putArray("categories");
        arr.addObject().put("id", 31).put("name", "Корректировка остатков").put("type", 2).put("pnlSection", "default");
        arr.addObject().put("id", 32).put("name", "Перемещение").put("type", 2).put("pnlSection", "exclude");
        arr.addObject().put("id", 33).put("name", "Зарплата").put("type", 2);
        when(http.get(eq("transactions/categories"), anyMap())).thenReturn(root);
        List<AdeskClient.AdCategory> cats = new AdeskClient(http).categories();
        assertEquals("default", cats.get(0).pnlSection());
        assertEquals("", cats.get(2).pnlSection());
        List<String> w = AdeskCheckService.pnlWarnings(cats, Set.of("Корректировка остатков", "Перемещение"));
        assertEquals(1, w.size(), w.toString());
        assertTrue(w.get(0).contains("Корректировка остатков"), w.get(0));
    }

    /** Kunlik solishtirish: korrektirovka operatsiyalari «Adesk'da qo'lda kiritilgan» emas, MoySklad tomonida ham sanaladi. */
    @Test
    void checkCountsCorrectionsOnBothSides() {
        AdeskLink adj = AdeskLink.builder().kind(AdeskLink.ADJUST).msKey("msadj:org-1:CASH:2026-10-31").adeskId(9100L)
                .status(AdeskLink.OK).sumTiyin(-54_580_521_00L).docDate(LocalDate.of(2026, 10, 31)).build();
        AdeskLink mon = AdeskLink.builder().kind(AdeskLink.MONEY).msKey("d1").adeskId(7001L).status(AdeskLink.OK).build();
        assertEquals(Set.of(9100L, 7001L), AdeskCheckService.botWrittenIds(List.of(mon), List.of(adj)));
        Map<String, long[]> byCat = new TreeMap<>();
        AdeskCheckService.addCorrections(byCat, List.of(adj), LocalDate.of(2026, 11, 29), "Корректировка остатков");
        assertEquals(54_580_521_00L, byCat.get("Чиқим · Корректировка остатков")[0]);
    }
}
