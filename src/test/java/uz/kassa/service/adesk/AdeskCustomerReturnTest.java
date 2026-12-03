package uz.kassa.service.adesk;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import uz.kassa.domain.AdeskLink;
import uz.kassa.repo.AdeskLinkRepo;
import uz.kassa.service.adesk.AdeskClient.*;
import uz.kassa.service.adesk.AdeskMsReader.*;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Deploy'dan keyin (P&L: Adesk Выручка > MS = возврат покупателя). adesk.returnsNegative=1: «Возврат покупателя» (va chakana qaytarish)
 * Adesk'ka «in» emas, manfiy «out» otgruzka bo'lib yoziladi — qaytarish oyida Выручка kamayadi; ombor va kontragent qarziga ta'siri
 * o'sha (tovar qaytadi, qarz kamayadi). Adesk rad etsa — eski «in» yozuv joyida qoladi (avval yangisi yaratiladi). Standart o'chiq.
 */
class AdeskCustomerReturnTest {

    static final String ORG = "org-1";
    static final LocalDate DAY = LocalDate.of(2026, 10, 9);

    AdeskConfig cfg;
    AdeskClient ad;
    AdeskMsReader msr;
    AdeskLinkRepo repo;
    AdeskSyncService svc;
    Map<String, AdeskLink> db;

    @BeforeEach
    void setUp() {
        cfg = mock(AdeskConfig.class);
        ad = mock(AdeskClient.class);
        msr = mock(AdeskMsReader.class);
        repo = mock(AdeskLinkRepo.class);
        when(cfg.start()).thenReturn(LocalDate.of(2026, 9, 1));
        when(cfg.effectiveEnd()).thenReturn(LocalDate.of(2026, 11, 29));
        when(cfg.today()).thenReturn(LocalDate.of(2026, 11, 29));
        when(cfg.currency()).thenReturn("UZS");
        when(cfg.get(anyString())).thenReturn(Optional.empty());
        when(cfg.returnsMode()).thenReturn(AdeskConfig.RET_OFF);
        db = new LinkedHashMap<>();
        db.put("p-1", AdeskLink.builder().kind(AdeskLink.PRODUCT).msKey("p-1").adeskId(31L).status(AdeskLink.OK).build());
        db.put("cp-1", AdeskLink.builder().kind(AdeskLink.CONTRACTOR).msKey("cp-1").adeskId(900L).status(AdeskLink.OK).build());
        when(repo.save(any())).thenAnswer(inv -> { AdeskLink l = inv.getArgument(0); db.put(l.getKind() + "|" + l.getMsKey(), l); return l; });
        when(repo.findByKind(anyString())).thenAnswer(inv -> db.values().stream().filter(l -> l.getKind().equals(inv.getArgument(0))).toList());
        when(msr.goodsDocs(anyString(), any(), any(), any())).thenReturn(List.of());
        when(msr.goodsDocs(eq("salesreturn"), any(), any(), any())).thenReturn(List.of(new MsGoodsDoc("sr-1", "salesreturn", "00007", DAY, 500_00,
                ORG, "cp-1", "counterparty", "", true, List.of(new MsPos("p-1", "product", 2, 250_00)))));
        when(ad.commitments(any(), any())).thenReturn(List.of());
        when(ad.createCommitment(anyMap())).thenReturn(4100L);
        svc = new AdeskSyncService(cfg, ad, msr, repo, mock(AdeskReverseService.class));
    }

    AdeskRun run() {
        AdeskRun r = new AdeskRun(true, LocalDateTime.of(2026, 11, 29, 21, 0), new AtomicBoolean(false));
        r.orgs = List.of(new MsOrg(ORG, "001 NSB", "", "", "001 NSB"));
        r.orgLe.put(ORG, 1L);
        r.projectId = 967986L;
        return r;
    }

    @SuppressWarnings("unchecked")
    Map<String, String> sent() {
        ArgumentCaptor<Map<String, String>> cap = ArgumentCaptor.forClass(Map.class);
        verify(ad).createCommitment(cap.capture());
        return cap.getValue();
    }

    @Test
    void offByDefaultReturnStaysIncoming() {
        svc.commitments(run());
        Map<String, String> p = sent();
        assertEquals("in", p.get("type"));
        assertEquals("500.00", p.get("amount"));
        assertEquals("2", p.get("product-0-quantity"));
    }

    /** Adesk manfiy sonni rad etdi (83 xato) — «price»: son musbat, narx manfiy. */
    @Test
    void priceModeKeepsQuantityPositiveAndPriceNegative() {
        when(cfg.returnsMode()).thenReturn(AdeskConfig.RET_PRICE);
        svc.commitments(run());
        Map<String, String> p = sent();
        assertEquals("out", p.get("type"));
        assertEquals("-500.00", p.get("amount"));
        assertEquals("2", p.get("product-0-quantity"));
        assertEquals("-250.00", p.get("product-0-price"));
        assertEquals("967986", p.get("project"), "Выручка proyektida kamaysin");
    }

    /** «sum»: pozitsiyasiz, faqat manfiy summa. */
    @Test
    void sumModeHasNoPositions() {
        when(cfg.returnsMode()).thenReturn(AdeskConfig.RET_SUM);
        svc.commitments(run());
        Map<String, String> p = sent();
        assertEquals("out", p.get("type"));
        assertEquals("-500.00", p.get("amount"));
        assertTrue(p.keySet().stream().noneMatch(k -> k.startsWith("product-")), p.toString());
    }

    /* ---------- 🧪 Bitta vozvratni sinash: variantlar ketma-ket, sinov yozuvi darhol o'chiriladi, bog'lanishga tegilmaydi ---------- */

    @SuppressWarnings("unchecked")
    @Test
    void returnTestTriesEachVariantAndCleansUp() {
        db.put("sr-1", AdeskLink.builder().kind(AdeskLink.COMMIT).msKey("sr-1").msType("salesreturn").adeskId(4000L).hash("eski-in")
                .status(AdeskLink.OK).build());
        when(msr.goodsDoc("salesreturn", "sr-1")).thenReturn(Optional.of(new MsGoodsDoc("sr-1", "salesreturn", "00007", DAY, 500_00, ORG, "cp-1",
                "counterparty", "", true, List.of(new MsPos("p-1", "product", 2, 250_00)))));
        when(msr.orgs()).thenReturn(List.of(new MsOrg(ORG, "001 NSB", "", "", "001 NSB")));
        db.put("ORG|" + ORG, AdeskLink.builder().kind(AdeskLink.ORG).msKey(ORG).adeskId(1L).status(AdeskLink.OK).build());
        when(ad.createCommitment(anyMap())).thenAnswer(inv -> {
            Map<String, String> p = inv.getArgument(0);
            if (p.containsKey("product-0-price") && p.get("product-0-price").startsWith("-"))
                throw new AdeskHttp.AdeskException(400, 0, "product-0-price: Число должно быть больше нуля", false);
            return 4300L;
        });
        when(ad.commitments(any(), any())).thenReturn(List.of(new AdCommit(4300, 2, new BigDecimal("-500.00"), DAY, 900L, "🧪 SINOV · MS Возврат покупателя №00007", true, 967986L)));
        AdeskRun r = new AdeskRun(false, LocalDateTime.of(2026, 11, 30, 12, 0), new AtomicBoolean(false));
        String text = svc.testReturnVariants(r, "sr-1");
        ArgumentCaptor<Map<String, String>> cap = ArgumentCaptor.forClass(Map.class);
        verify(ad, times(2)).createCommitment(cap.capture());
        assertTrue(cap.getAllValues().stream().allMatch(p -> p.get("description").startsWith("🧪 SINOV · ")), "sinov yozuvi bot bog'lanishiga tushmasin");
        verify(ad).removeCommitment(4300L);
        verify(ad, never()).removeCommitment(4000L);
        assertEquals(4000L, db.get("sr-1").getAdeskId(), "bog'lanish o'zgarmadi");
        assertTrue(text.contains("№00007"), text);
        assertTrue(text.contains("❌") && text.contains("Число должно быть больше нуля"), text);
        assertTrue(text.contains("✅") && text.contains("−500") && text.contains("o'chirildi"), text);
    }

    /** Sinov uchun bitta xaridor qaytarishi (sr-1, 500 so'm) va 001 firma bog'lanishi. */
    void returnDocFixture() {
        db.put("sr-1", AdeskLink.builder().kind(AdeskLink.COMMIT).msKey("sr-1").msType("salesreturn").adeskId(4000L).hash("eski-in")
                .status(AdeskLink.OK).build());
        when(msr.goodsDoc("salesreturn", "sr-1")).thenReturn(Optional.of(new MsGoodsDoc("sr-1", "salesreturn", "00007", DAY, 500_00, ORG, "cp-1",
                "counterparty", "", true, List.of(new MsPos("p-1", "product", 2, 250_00)))));
        when(msr.orgs()).thenReturn(List.of(new MsOrg(ORG, "001 NSB", "", "", "001 NSB")));
        db.put("ORG|" + ORG, AdeskLink.builder().kind(AdeskLink.ORG).msKey(ORG).adeskId(1L).status(AdeskLink.OK).build());
    }

    /** 2026-12-03: qayta o'qish boshqa turdagi xato bersa ham («ro'yxat to'liq o'qilmadi») sinov yozuvi o'chiriladi — Adesk'da qolmaydi. */
    @Test
    void returnTestRemovesRecordEvenWhenReadBackFails() {
        returnDocFixture();
        when(ad.createCommitment(anyMap())).thenReturn(4300L, 4301L);
        when(ad.commitments(any(), any())).thenThrow(new IllegalStateException("Adesk ro'yxati (commitments) to'liq o'qilmadi: 1 / 9"));
        AdeskRun r = new AdeskRun(false, LocalDateTime.of(2026, 12, 3, 10, 0), new AtomicBoolean(false));

        String text = svc.testReturnVariants(r, "sr-1");

        verify(ad).removeCommitment(4300L);
        verify(ad).removeCommitment(4301L);
        assertTrue(text.contains("o'chirildi"), text);
        assertEquals(4000L, db.get("sr-1").getAdeskId(), "bog'lanish o'zgarmadi");
    }

    /** Fatal xato (⏹ / token) qayta o'qishda — avval o'chirishga urinadi; o'chmasa xabarda yozuv raqami bo'ladi (qo'lda o'chirish uchun). */
    @Test
    void returnTestTriesRemovalAndNamesLeftoverOnFatalError() {
        returnDocFixture();
        when(ad.createCommitment(anyMap())).thenReturn(4300L);
        when(ad.commitments(any(), any())).thenThrow(new AdeskHttp.AdeskException(0, 0, "to'xtatildi", true));
        doThrow(new AdeskHttp.AdeskException(0, 0, "to'xtatildi", true)).when(ad).removeCommitment(4300L);
        AdeskRun r = new AdeskRun(false, LocalDateTime.of(2026, 12, 3, 10, 0), new AtomicBoolean(false));

        AdeskHttp.AdeskException e = assertThrows(AdeskHttp.AdeskException.class, () -> svc.testReturnVariants(r, "sr-1"));

        verify(ad).removeCommitment(4300L);
        assertTrue(e.fatal);
        assertTrue(e.getMessage().contains("#4300"), e.getMessage());
        verify(ad, times(1)).createCommitment(anyMap());
    }

    /** 2026-12-03: proyektlar ro'yxati o'qilmasa — sinov yozuvi umuman yaratilmaydi (proyektsiz «out» Выручка'ni buzmasin). */
    @Test
    void returnTestStopsWhenProjectListFails() {
        returnDocFixture();
        when(cfg.project()).thenReturn("Asosiy");
        when(ad.projects()).thenThrow(new AdeskHttp.AdeskException(503, 0, "HTTP 503", false));
        AdeskRun r = new AdeskRun(false, LocalDateTime.of(2026, 12, 3, 10, 0), new AtomicBoolean(false));

        assertThrows(AdeskHttp.AdeskException.class, () -> svc.testReturnVariants(r, "sr-1"));

        verify(ad, never()).createCommitment(anyMap());
    }

    /** Eski xatti-harakat saqlanadi: ro'yxat o'qildi, lekin bunday nomli proyekt yo'q — eslatma va proyektsiz. */
    @SuppressWarnings("unchecked")
    @Test
    void missingProjectNameStillWritesWithoutProject() {
        returnDocFixture();
        when(cfg.project()).thenReturn("Asosiy");
        when(ad.projects()).thenReturn(List.of(new AdProject(5L, "Boshqa")));
        when(ad.createCommitment(anyMap())).thenReturn(4300L, 4301L);
        AdeskRun r = new AdeskRun(false, LocalDateTime.of(2026, 12, 3, 10, 0), new AtomicBoolean(false));

        svc.testReturnVariants(r, "sr-1");

        assertNull(r.projectId);
        assertTrue(r.notes.stream().anyMatch(n -> n.contains("proyekti topilmadi")), r.notes.toString());
        ArgumentCaptor<Map<String, String>> cap = ArgumentCaptor.forClass(Map.class);
        verify(ad, times(2)).createCommitment(cap.capture());
        assertTrue(cap.getAllValues().stream().noneMatch(p -> p.containsKey("project")));
    }

    @Test
    void returnTestRefusesOtherDocuments() {
        when(msr.goodsDoc("demand", "d-1")).thenReturn(Optional.of(new MsGoodsDoc("d-1", "demand", "1", DAY, 100, ORG, "cp-1", "counterparty", "",
                true, List.of())));
        db.put("d-1", AdeskLink.builder().kind(AdeskLink.COMMIT).msKey("d-1").msType("demand").adeskId(1L).status(AdeskLink.OK).build());
        AdeskRun r = new AdeskRun(false, LocalDateTime.now(), new AtomicBoolean(false));
        assertThrows(IllegalArgumentException.class, () -> svc.testReturnVariants(r, "d-1"));
        verify(ad, never()).createCommitment(anyMap());
    }

    /** Yoqilganda eski «in» yozuv qayta yaratiladi: avval yangisi, keyin eskisi o'chadi (Adesk rad etsa — eskisi qoladi). */
    @Test
    void existingIncomingReturnIsReplaced() {
        when(cfg.returnsMode()).thenReturn(AdeskConfig.RET_PRICE);
        db.put("sr-1", AdeskLink.builder().kind(AdeskLink.COMMIT).msKey("sr-1").msType("salesreturn").adeskId(4000L).hash("eski-in")
                .status(AdeskLink.OK).updatedAt(Instant.now().minusSeconds(3600)).build());
        svc.commitments(run());
        assertEquals("out", sent().get("type"));
        verify(ad).removeCommitment(4000L);
    }

    @Test
    void rejectedNegativeKeepsTheOldRecord() {
        when(cfg.returnsMode()).thenReturn(AdeskConfig.RET_PRICE);
        db.put("sr-1", AdeskLink.builder().kind(AdeskLink.COMMIT).msKey("sr-1").msType("salesreturn").adeskId(4000L).hash("eski-in")
                .status(AdeskLink.OK).updatedAt(Instant.now().minusSeconds(3600)).build());
        when(ad.createCommitment(anyMap())).thenThrow(new AdeskHttp.AdeskException(400, 0, "amount должен быть больше нуля", false));
        svc.commitments(run());
        verify(ad, never()).removeCommitment(anyLong());
    }

    /** Lost-response qayta urinishda manfiy yozuv bog'lanadi — ikkinchi nusxa yaratilmaydi. */
    @Test
    void negativeReturnIsAdoptedNotDuplicated() {
        when(cfg.returnsMode()).thenReturn(AdeskConfig.RET_PRICE);
        when(ad.commitments(any(), any())).thenReturn(List.of(new AdCommit(4200, 2, new BigDecimal("-500.00"), DAY, 900L,
                "MS Возврат покупателя №00007", true, 967986L)));
        svc.commitments(run());
        verify(ad, never()).createCommitment(anyMap());
        assertEquals(4200L, db.get("COMMIT|sr-1").getAdeskId());
    }
}
