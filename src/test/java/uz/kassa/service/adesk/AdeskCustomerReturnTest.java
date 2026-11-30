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

    @Test
    void onReturnIsANegativeShipment() {
        when(cfg.returnsNegative()).thenReturn(true);
        svc.commitments(run());
        Map<String, String> p = sent();
        assertEquals("out", p.get("type"));
        assertEquals("-500.00", p.get("amount"));
        assertEquals("-2", p.get("product-0-quantity"));
        assertEquals("250.00", p.get("product-0-price"));
        assertEquals("967986", p.get("project"), "Выручка proyektida kamaysin");
    }

    /** Yoqilganda eski «in» yozuv qayta yaratiladi: avval yangisi, keyin eskisi o'chadi (Adesk rad etsa — eskisi qoladi). */
    @Test
    void existingIncomingReturnIsReplaced() {
        when(cfg.returnsNegative()).thenReturn(true);
        db.put("sr-1", AdeskLink.builder().kind(AdeskLink.COMMIT).msKey("sr-1").msType("salesreturn").adeskId(4000L).hash("eski-in")
                .status(AdeskLink.OK).updatedAt(Instant.now().minusSeconds(3600)).build());
        svc.commitments(run());
        assertEquals("out", sent().get("type"));
        verify(ad).removeCommitment(4000L);
    }

    @Test
    void rejectedNegativeKeepsTheOldRecord() {
        when(cfg.returnsNegative()).thenReturn(true);
        db.put("sr-1", AdeskLink.builder().kind(AdeskLink.COMMIT).msKey("sr-1").msType("salesreturn").adeskId(4000L).hash("eski-in")
                .status(AdeskLink.OK).updatedAt(Instant.now().minusSeconds(3600)).build());
        when(ad.createCommitment(anyMap())).thenThrow(new AdeskHttp.AdeskException(400, 0, "amount должен быть больше нуля", false));
        svc.commitments(run());
        verify(ad, never()).removeCommitment(anyLong());
    }

    /** Lost-response qayta urinishda manfiy yozuv bog'lanadi — ikkinchi nusxa yaratilmaydi. */
    @Test
    void negativeReturnIsAdoptedNotDuplicated() {
        when(cfg.returnsNegative()).thenReturn(true);
        when(ad.commitments(any(), any())).thenReturn(List.of(new AdCommit(4200, 2, new BigDecimal("-500.00"), DAY, 900L,
                "MS Возврат покупателя №00007", true, 967986L)));
        svc.commitments(run());
        verify(ad, never()).createCommitment(anyMap());
        assertEquals(4200L, db.get("COMMIT|sr-1").getAdeskId());
    }
}
