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
 * B7 (E8): chakana savdo Adesk majburiyatlariga — retaildemand → «out», retailsalesreturn → «in», kontragent bitta umumiy
 * «Розничный покупатель». Sozlama adesk.retail, standart o'chiq (o'chiq bo'lsa hech narsa o'zgarmaydi).
 */
class AdeskRetailTest {

    static final String ORG = "org-1";
    static final LocalDate START = LocalDate.of(2026, 9, 1), DAY = LocalDate.of(2026, 11, 20);

    AdeskConfig cfg;
    AdeskClient ad;
    AdeskMsReader msr;
    AdeskLinkRepo repo;
    AdeskSyncService svc;
    Map<String, AdeskLink> db;
    Map<String, List<MsGoodsDoc>> goods;
    Map<String, String> settings;

    @BeforeEach
    void setUp() {
        cfg = mock(AdeskConfig.class);
        ad = mock(AdeskClient.class);
        msr = mock(AdeskMsReader.class);
        repo = mock(AdeskLinkRepo.class);
        when(cfg.start()).thenReturn(START);
        when(cfg.effectiveEnd()).thenReturn(LocalDate.of(2026, 11, 29));
        when(cfg.today()).thenReturn(LocalDate.of(2026, 11, 29));
        when(cfg.currency()).thenReturn("UZS");
        settings = new HashMap<>();
        when(cfg.get(anyString())).thenAnswer(inv -> Optional.ofNullable(settings.get((String) inv.getArgument(0))).filter(v -> !v.isBlank()));
        doAnswer(inv -> { settings.put(inv.getArgument(0), inv.getArgument(1)); return null; }).when(cfg).set(anyString(), anyString());
        db = new LinkedHashMap<>();
        db.put("p-1", AdeskLink.builder().kind(AdeskLink.PRODUCT).msKey("p-1").adeskId(31L).status(AdeskLink.OK).build());
        db.put("cp-x", AdeskLink.builder().kind(AdeskLink.CONTRACTOR).msKey("cp-x").adeskId(950L).name("Алишер").status(AdeskLink.OK).build());
        when(repo.save(any())).thenAnswer(inv -> { AdeskLink l = inv.getArgument(0); db.put(l.getKind() + "|" + l.getMsKey(), l); return l; });
        when(repo.findByKind(anyString())).thenAnswer(inv -> db.values().stream().filter(l -> l.getKind().equals(inv.getArgument(0))).toList());
        goods = new HashMap<>();
        when(msr.goodsDocs(anyString(), any(), any(), any())).thenAnswer(inv -> goods.getOrDefault(inv.<String>getArgument(0), List.of()));
        when(ad.commitments(any(), any())).thenReturn(List.of());
        when(ad.contractors()).thenReturn(List.of());
        when(ad.createContractor(anyString(), anyString(), anyString(), anyString())).thenReturn(new AdContractor(990L, "Розничный покупатель", ""));
        when(ad.createCommitment(anyMap())).thenReturn(4001L, 4002L, 4003L);
        svc = new AdeskSyncService(cfg, ad, msr, repo, mock(AdeskReverseService.class));
    }

    AdeskRun run() {
        AdeskRun r = new AdeskRun(true, LocalDateTime.of(2026, 11, 29, 21, 0), new AtomicBoolean(false));
        r.orgs = List.of(new MsOrg(ORG, "001 NSB", "", "", "001 NSB"));
        r.orgLe.put(ORG, 1L);
        return r;
    }

    static MsGoodsDoc retail(String id, String entity, String number, long tiyin, String agentId) {
        return new MsGoodsDoc(id, entity, number, DAY, tiyin, ORG, agentId, "counterparty", "", true,
                List.of(new MsPos("p-1", "product", 1, tiyin)));
    }

    @SuppressWarnings("unchecked")
    List<Map<String, String>> sent() {
        ArgumentCaptor<Map<String, String>> cap = ArgumentCaptor.forClass(Map.class);
        verify(ad, atLeastOnce()).createCommitment(cap.capture());
        return cap.getAllValues();
    }

    @Test
    void retailIsOffByDefault() {
        goods.put("retaildemand", List.of(retail("rd-1", "retaildemand", "00001", 50_000_00, "cp-x")));
        svc.commitments(run());
        verify(msr, never()).goodsDocs(eq("retaildemand"), any(), any(), any());
        verify(msr, never()).goodsDocs(eq("retailsalesreturn"), any(), any(), any());
        verify(ad, never()).createCommitment(anyMap());
    }

    @Test
    void retailSaleIsOutAndReturnIsInWithCommonRetailBuyer() {
        when(cfg.retail()).thenReturn(true);
        goods.put("retaildemand", List.of(retail("rd-1", "retaildemand", "00001", 50_000_00, "cp-x")));
        goods.put("retailsalesreturn", List.of(retail("rr-1", "retailsalesreturn", "00002", 10_000_00, "cp-x")));
        svc.commitments(run());
        List<Map<String, String>> p = sent();
        assertEquals(2, p.size());
        Map<String, String> sale = p.stream().filter(m -> m.get("description").startsWith("MS Розничная продажа №00001")).findFirst().orElseThrow();
        Map<String, String> ret = p.stream().filter(m -> m.get("description").startsWith("MS Розничный возврат №00002")).findFirst().orElseThrow();
        assertEquals("out", sale.get("type"));
        assertEquals("in", ret.get("type"));
        assertEquals("990", sale.get("contractor"), "MoySklad agenti (Алишер) emas — bitta umumiy «Розничный покупатель»");
        assertEquals("990", ret.get("contractor"));
        verify(ad, times(1)).createContractor(eq("Розничный покупатель"), anyString(), anyString(), anyString());
        assertEquals("990", settings.get(AdeskConfig.RETAIL_BUYER), "sozlamada eslab qolinadi");
        assertTrue(db.values().stream().noneMatch(l -> l.getMsKey().startsWith("~")),
                "soxta CONTRACTOR bog'lanishi yo'q — Adesk → MoySklad uni MoySklad kontragenti deb olmasin");
    }

    /** Keyingi yurish — sozlamadagi kontragent; Adesk ro'yxati qayta o'qilmaydi, yangisi yaratilmaydi. */
    @Test
    void rememberedRetailBuyerIsUsedNextTime() {
        when(cfg.retail()).thenReturn(true);
        settings.put(AdeskConfig.RETAIL_BUYER, "991");
        goods.put("retaildemand", List.of(retail("rd-1", "retaildemand", "00001", 50_000_00, "cp-x")));
        svc.commitments(run());
        assertEquals("991", sent().get(0).get("contractor"));
        verify(ad, never()).contractors();
        verify(ad, never()).createContractor(anyString(), anyString(), anyString(), anyString());
    }

    /** MoySklad'dagi «Розничный покупатель» kontragenti allaqachon Adesk'ka o'tgan bo'lsa — o'sha ishlatiladi, yangisi yaratilmaydi. */
    @Test
    void existingRetailBuyerIsReused() {
        when(cfg.retail()).thenReturn(true);
        db.put("cp-rb", AdeskLink.builder().kind(AdeskLink.CONTRACTOR).msKey("cp-rb").adeskId(777L).name("Розничный покупатель").status(AdeskLink.OK).build());
        goods.put("retaildemand", List.of(retail("rd-1", "retaildemand", "00001", 50_000_00, "cp-x")));
        svc.commitments(run());
        assertEquals("777", sent().get(0).get("contractor"));
        verify(ad, never()).createContractor(anyString(), anyString(), anyString(), anyString());
    }

    /** Sozlama o'chirilsa — avval o'tgan chakana majburiyatlar Adesk'dan o'chirilmaydi. */
    @Test
    void turningRetailOffKeepsWhatWasSent() {
        db.put("rd-1", AdeskLink.builder().kind(AdeskLink.COMMIT).msKey("rd-1").msType("retaildemand").adeskId(4001L).status(AdeskLink.OK)
                .updatedAt(Instant.now().minusSeconds(3600)).build());
        when(ad.commitments(any(), any())).thenReturn(List.of(new AdCommit(4001, 2, new BigDecimal("50000.00"), DAY, 990L, "MS Розничная продажа №00001")));
        svc.commitments(run());
        verify(ad, never()).removeCommitment(anyLong());
        assertEquals(AdeskLink.OK, db.get("rd-1").getStatus());
    }
}
