package uz.kassa.service.adesk;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import uz.kassa.domain.AdeskLink;
import uz.kassa.repo.AdeskLinkRepo;
import uz.kassa.service.adesk.AdeskClient.*;
import uz.kassa.service.adesk.AdeskHttp.AdeskException;
import uz.kassa.service.adesk.AdeskMsReader.*;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** 2026-12-26 «🏁 Boshlang'ich son»: faqat soni farq qilgan tovar o'zgaradi, javob tekshiriladi, ortga qaytadi. */
class AdeskBatchServiceTest {

    static final LocalDate DAY = LocalDate.of(2026, 9, 1);
    AdeskConfig cfg = mock(AdeskConfig.class);
    AdeskClient ad = mock(AdeskClient.class);
    AdeskMsReader msr = mock(AdeskMsReader.class);
    AdeskLinkRepo repo = mock(AdeskLinkRepo.class);
    AdeskSyncService sync = mock(AdeskSyncService.class);
    AdeskBatchService svc = new AdeskBatchService(cfg, ad, msr, repo, sync);
    Map<String, AdeskLink> links = new LinkedHashMap<>();
    Map<String, AdeskLink> products = new LinkedHashMap<>();
    /** Adesk holati: tovar id → partiya. */
    Map<Long, AdBatch> adesk = new TreeMap<>();
    List<Map<String, String>> sent = new ArrayList<>();

    @BeforeEach
    void setUp() {
        when(cfg.start()).thenReturn(DAY);
        when(cfg.openingDate()).thenReturn(DAY);
        when(cfg.currency()).thenReturn("UZS");
        when(cfg.stockBatches()).thenReturn(true);
        when(repo.save(any())).thenAnswer(i -> i.getArgument(0));
        when(repo.findByKind(AdeskLink.BATCH)).thenAnswer(i -> new ArrayList<>(links.values()));
        when(sync.links(any(), eq(AdeskLink.BATCH))).thenReturn(links);
        when(sync.links(any(), eq(AdeskLink.PRODUCT))).thenReturn(products);
        when(sync.links(any(), eq(AdeskLink.ORG))).thenReturn(Map.of("o", AdeskLink.builder().msKey("o").adeskId(5L).status(AdeskLink.OK).build()));
        when(msr.orgs()).thenReturn(List.of(new MsOrg("o", "001 Asosiy", "", "", "")));
        when(ad.products()).thenAnswer(i -> products.values().stream().map(l -> new AdProduct(l.getAdeskId(), l.getMsKey(), "", 1, adesk.get(l.getAdeskId()))).toList());
        when(ad.updateBatch(anyLong(), any())).thenAnswer(i -> {
            Map<String, String> p = i.getArgument(1);
            sent.add(p);
            if ("true".equals(p.get("with_initial_batch")) && new BigDecimal(p.get("initial_batch_price")).signum() == 0) throw new AdeskException(400, 1, "__all__: initial_batch_price: Обязательное поле.", false);   // jonli javob, 26.12
            if ("false".equals(p.get("with_initial_batch"))) { adesk.remove(i.<Long>getArgument(0)); return null; }
            AdBatch b = new AdBatch(LocalDate.parse(p.get("initial_batch_date")), new BigDecimal(p.get("initial_batch_quantity")), new BigDecimal(p.get("initial_batch_price")), Long.valueOf(p.get("initial_batch_legal_entity")));
            adesk.put(i.getArgument(0), b);
            return b;
        });
        product("same", 1, 3.0, 100);
        product("more", 2, 5.0, 100);
        product("none", 3, null, 0);
        when(msr.stockAt(DAY, null)).thenReturn(List.of(new MsStock("same", 3, 999_00), new MsStock("more", 1, 120_00), new MsStock("none", 2, 300_00)));
    }

    void product(String id, long adId, Double qty, long price) {
        products.put(id, AdeskLink.builder().msKey(id).adeskId(adId).status(AdeskLink.OK).build());
        if (qty != null) adesk.put(adId, new AdBatch(DAY, BigDecimal.valueOf(qty), BigDecimal.valueOf(price), 7L));
    }

    static AdeskRun run(boolean full) { return new AdeskRun(full, LocalDateTime.now(), new AtomicBoolean()); }

    @Test
    void onlyDifferentQuantitiesAreChangedAndUndoRestoresThem() {
        AdeskRun r = run(true);
        assertEquals(new AdeskBatchService.Outcome(2, 0, 0, 600_00 - 380_00), svc.apply(r));
        assertEquals(0, r.capital(), "Adesk «Вложения учредителей»ni o'zi siljitadi: balans farqi o'zgarmaydi");
        assertEquals(new BigDecimal("3.0"), adesk.get(1L).quantity(), "faqat narxi farq qilganiga tegilmaydi");
        assertEquals("1", adesk.get(2L).quantity().toPlainString());
        assertEquals(7L, adesk.get(2L).legalEntity(), "partiyaning firmasi o'zgarmaydi");
        assertEquals(5L, adesk.get(3L).legalEntity());
        assertTrue(svc.scan(run(true)).diffs().isEmpty());
        AdeskRun back = run(true);
        assertArrayEquals(new int[]{2, 0}, svc.removeAll(back));
        assertEquals("5", adesk.get(2L).quantity().toPlainString());
        assertEquals("0", adesk.get(3L).quantity().toPlainString());
        assertEquals(0, back.capital());
        verify(cfg).setStockBatches(false);
    }

    @Test
    void zeroThatAdeskRejectsRemovesTheBatch() {
        product("gone", 4, 1.0, 50);
        doThrow(new AdeskException(400, 1, "quantity", false)).when(ad).updateBatch(eq(4L), argThat(p -> p != null && "0".equals(p.get("initial_batch_quantity"))));
        assertEquals(3, svc.apply(run(true)).done());
        assertFalse(adesk.containsKey(4L));
    }

    /** Adesk narxi 0 partiyani rad etadi: eng kichik narx bilan yoziladi, qolgan tovarlar to'xtab qolmaydi. */
    @Test
    void zeroCostGoodsAreWrittenWithTheSmallestPrice() {
        List<MsStock> ms = new ArrayList<>(msr.stockAt(DAY, null));
        for (int i = 0; i < 4; i++) { product("free" + i, 10 + i, null, 0); ms.add(new MsStock("free" + i, 2, 0)); }
        when(msr.stockAt(DAY, null)).thenReturn(ms);
        assertEquals(new AdeskBatchService.Outcome(6, 0, 0, 220_00), svc.apply(run(true)));
        assertEquals("2", adesk.get(10L).quantity().toPlainString());
        assertEquals(new BigDecimal("0.01"), adesk.get(10L).price());
        assertTrue(svc.scan(run(true)).diffs().isEmpty(), "keyingi sinxronda qayta yozilmaydi");
    }

    @Test
    void archivedProductIsNotZeroed() {
        product("arch", 4, 1.0, 50);
        when(msr.archivedProducts()).thenReturn(Set.of("arch"));
        var s = svc.scan(run(true));
        assertEquals(1, s.skipped());
        assertTrue(s.diffs().stream().noneMatch(d -> d.msId().equals("arch")));
    }

    /** Adesk maydonni e'tiborsiz qoldirsa — «tuzatildi» deyilmaydi, sinov to'xtaydi. */
    @Test
    void ignoredChangeIsAnError() {
        AdBatch old = adesk.get(2L);
        doReturn(old).when(ad).updateBatch(anyLong(), any());
        AdeskRun r = run(true);
        assertThrows(IllegalStateException.class, () -> svc.trial(r));
        assertEquals(0, r.capital());
        assertArrayEquals(new int[]{0, 1}, svc.counts());
    }

    /** Yozildi, lekin javob yo'qoldi: qayta o'qib biladi, eski son saqlangan. */
    @Test
    void lostAnswerIsCheckedAndOldValueIsKept() {
        doAnswer(i -> {
            assertEquals("5|10000", links.get("more").getMsCat(), "eski son so'rovdan oldin saqlanadi");
            adesk.put(2L, new AdBatch(DAY, BigDecimal.ONE, BigDecimal.valueOf(120), 7L));
            throw new AdeskException(0, 0, "tarmoq xatosi", false);
        }).when(ad).updateBatch(eq(2L), any());
        assertEquals(1, svc.trial(run(true)).size());
        assertEquals("5|10000", links.get("more").getMsCat());
        assertEquals(AdeskLink.OK, links.get("more").getStatus());
    }

    @Test
    void trialChangesTheCheapestOnly() {
        assertEquals(List.of("more"), svc.trial(run(true)).stream().map(AdeskBatchService.Diff::msId).toList());
        assertEquals(1, sent.size());
    }

    @Test
    void emptyListsAndLargeDifferencesWriteNothing() {
        for (int i = 0; i < 60; i++) product("p" + i, 100 + i, 1.0, 10);
        AdeskRun r = run(true);
        svc.afterSync(r);
        assertTrue(r.notes.stream().anyMatch(n -> n.contains("avtomatik tuzatilmadi")));
        when(msr.stockAt(DAY, null)).thenReturn(List.of());
        svc.afterSync(run(true));
        when(cfg.stockBatches()).thenReturn(false);
        svc.afterSync(run(true));
        assertTrue(sent.isEmpty());
    }

    @Test
    void batchIsReadFromAdeskAnswer() throws Exception {
        AdeskHttp http = mock(AdeskHttp.class);
        ObjectMapper om = new ObjectMapper();
        when(http.postForm(eq("warehouse/product/9"), anyMap())).thenReturn(om.readTree("{\"product\":{\"id\":9,\"initialBatch\":{\"date\":\"2026-09-01\",\"quantity\":\"2.000\",\"price\":\"10.50\",\"legalEntity\":{\"id\":7}}}}"))
                .thenReturn(om.readTree("{\"product\":{\"id\":9,\"initialBatch\":null}}")).thenReturn(om.readTree("{}"));
        AdeskClient c = new AdeskClient(http);
        assertEquals(new AdBatch(DAY, new BigDecimal("2.000"), new BigDecimal("10.50"), 7L), c.updateBatch(9, Map.of()));
        assertNull(c.updateBatch(9, Map.of()));
        assertThrows(IllegalStateException.class, () -> c.updateBatch(9, Map.of()));
    }
}
