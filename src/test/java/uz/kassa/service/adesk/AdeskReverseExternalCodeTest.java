package uz.kassa.service.adesk;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import uz.kassa.config.AppProps;
import uz.kassa.domain.AdeskLink;
import uz.kassa.repo.AdeskLinkRepo;
import uz.kassa.service.adesk.AdeskClient.AdTx;
import uz.kassa.service.adesk.AdeskMsReader.MsOrg;
import uz.kassa.service.moysklad.MoySkladClient;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * B2.4 (AUDIT 3.9-1): Adesk → MoySklad yaratishda javob yo'qolsa keyingi tickda yana POST ketib, MoySklad'da ikkita hujjat bo'lardi.
 * Endi har hujjatga externalCode=adesk:&lt;N&gt; yoziladi; POST'dan oldin va xatodan keyin shu kod bo'yicha qidiriladi.
 */
class AdeskReverseExternalCodeTest {

    static final LocalDate TODAY = LocalDate.of(2026, 11, 29);
    static final String ORG = "org-1";

    AdeskConfig cfg;
    MoySkladClient ms;
    AdeskLinkRepo repo;
    AdeskReverseService svc;
    AdeskRun r;
    List<AdeskLink> saved;

    @BeforeEach
    void setUp() {
        cfg = mock(AdeskConfig.class);
        ms = mock(MoySkladClient.class);
        repo = mock(AdeskLinkRepo.class);
        AppProps props = mock(AppProps.class, RETURNS_DEEP_STUBS);
        when(props.getMoysklad().getBaseUrl()).thenReturn("https://ms");
        when(cfg.reverse()).thenReturn(true);
        when(cfg.today()).thenReturn(TODAY);
        when(cfg.zone()).thenReturn(java.time.ZoneId.of("Asia/Tashkent"));
        when(cfg.catTransfer()).thenReturn("Перемещение");
        when(ms.toMoscow(any())).thenAnswer(inv -> ((LocalDateTime) inv.getArgument(0)).minusHours(2));
        saved = new ArrayList<>();
        when(repo.save(any())).thenAnswer(inv -> { AdeskLink l = inv.getArgument(0); saved.add(l); return l; });
        when(repo.findByKindAndMsKey(anyString(), anyString())).thenReturn(Optional.empty());
        svc = new AdeskReverseService(cfg, ms, repo, props, mock(AdeskClient.class));
        r = new AdeskRun(false, LocalDateTime.of(2026, 11, 29, 12, 0), new AtomicBoolean(false));
        r.orgs = List.of(new MsOrg(ORG, "001 NSB New Star Bukhara МЧЖ", "", "", "001 NSB"));
        r.expenseItems = Map.of("ei-pr", "Прочие расходы");
        r.accountByAd.put(501L, ORG + ":CASH");
        r.putLinks(AdeskLink.MONEY, new HashMap<>());
    }

    static AdTx income(long id) {
        return new AdTx(id, 1, new BigDecimal("70000"), TODAY, 501L, null, null, "Plastik naqt qilingan", false, false, "", "", "", null, "Касса", null);
    }

    private AdeskLink moneyLinkSaved() {
        return saved.stream().filter(l -> AdeskLink.MONEY.equals(l.getKind())).reduce((a, b) -> b).orElse(null);
    }

    @Test
    void documentCarriesAdeskExternalCode() {
        List<String> bodies = new ArrayList<>();
        when(ms.postEntity(anyString(), anyString())).thenAnswer(inv -> {
            bodies.add(inv.getArgument(1));
            return JsonNodeFactory.instance.objectNode().put("id", "ms-1");
        });
        svc.handle(r, List.of(income(150300001L)));
        assertEquals(1, bodies.size());
        assertTrue(bodies.get(0).contains("\"externalCode\":\"adesk:150300001\""), bodies.get(0));
    }

    @Test
    void existingDocumentIsLinkedInsteadOfPostedAgain() {
        when(ms.findByExternalCode("cashin", "adesk:150300001")).thenReturn("ms-existing");
        svc.handle(r, List.of(income(150300001L)));
        verify(ms, never()).postEntity(anyString(), anyString());
        AdeskLink l = moneyLinkSaved();
        assertNotNull(l);
        assertEquals("ms-existing", l.getMsKey());
        assertEquals(150300001L, l.getAdeskId());
        assertEquals(AdeskLink.FROM_AD, l.getOrigin());
    }

    @Test
    void lostResponseIsResolvedByLookupNotByResending() {
        when(ms.findByExternalCode("cashin", "adesk:150300001")).thenReturn(null, "ms-late");
        when(ms.postEntity(anyString(), anyString())).thenThrow(new IllegalStateException("MoySklad so'rovida xato: HttpTimeoutException: request timed out"));
        svc.handle(r, List.of(income(150300001L)));
        verify(ms, times(1)).postEntity(anyString(), anyString());
        AdeskLink l = moneyLinkSaved();
        assertNotNull(l, "javob yo'qolgan, lekin hujjat yaratilgan — bog'lanadi");
        assertEquals("ms-late", l.getMsKey());
        assertTrue(saved.stream().noneMatch(x -> AdeskLink.ADESK.equals(x.getKind()) && AdeskLink.ERROR.equals(x.getStatus())), "xato yozilmaydi");
    }

    @Test
    void realFailureIsStillReported() {
        when(ms.findByExternalCode(anyString(), anyString())).thenReturn(null);
        when(ms.postEntity(anyString(), anyString())).thenThrow(new IllegalStateException("MoySklad HTTP 412: validation"));
        svc.handle(r, List.of(income(150300001L)));
        assertTrue(saved.stream().anyMatch(x -> AdeskLink.ADESK.equals(x.getKind()) && AdeskLink.ERROR.equals(x.getStatus())));
    }

    /* ---- 2026-11-29 user qo'shimchasi: externalCode korzinadagi hujjat tufayli band ---- */

    static AdeskLink oldLink(String msKey, long adeskId) {
        return AdeskLink.builder().kind(AdeskLink.MONEY).msKey(msKey).adeskId(adeskId).origin(AdeskLink.FROM_AD)
                .status(AdeskLink.DELETED).msType("cashin").accountKey(ORG + ":CASH").build();
    }

    @Test
    void codeHeldByTrashedDocumentIsNotRecreatedAndAsksForRestore() {
        when(ms.findByExternalCode(anyString(), anyString())).thenReturn(null);
        when(ms.postEntity(anyString(), anyString())).thenThrow(new IllegalStateException("MoySklad HTTP 412: externalCode должен быть уникальным"));
        when(repo.findByKindAndAdeskId(AdeskLink.MONEY, 150300001L)).thenReturn(List.of(oldLink("ms-old", 150300001L)));
        when(ms.fetchJson("entity/cashin/ms-old")).thenReturn(JsonNodeFactory.instance.objectNode()
                .put("id", "ms-old").put("name", "01299").put("externalCode", "adesk:150300001").put("deleted", "2026-11-20 10:00:00.000"));
        svc.handle(r, List.of(income(150300001L)));
        verify(ms, times(1)).postEntity(anyString(), anyString());   // yangisi qayta urinilmaydi
        AdeskLink err = saved.stream().filter(x -> AdeskLink.ADESK.equals(x.getKind()) && AdeskLink.ERROR.equals(x.getStatus()))
                .reduce((a, b) -> b).orElseThrow();
        assertTrue(err.getError().contains("01299") && err.getError().contains("korzina"), err.getError());
    }

    @Test
    void codeHeldByActiveOwnDocumentIsLinked() {
        when(ms.findByExternalCode(anyString(), anyString())).thenReturn(null);
        when(ms.postEntity(anyString(), anyString())).thenThrow(new IllegalStateException("MoySklad HTTP 412: externalCode"));
        when(repo.findByKindAndAdeskId(AdeskLink.MONEY, 150300001L)).thenReturn(List.of(oldLink("ms-old", 150300001L)));
        when(ms.fetchJson("entity/cashin/ms-old")).thenReturn(JsonNodeFactory.instance.objectNode()
                .put("id", "ms-old").put("name", "01299").put("externalCode", "adesk:150300001").put("applicable", true));
        svc.handle(r, List.of(income(150300001L)));
        AdeskLink l = moneyLinkSaved();
        assertNotNull(l);
        assertEquals("ms-old", l.getMsKey());
        assertEquals(AdeskLink.OK, l.getStatus());
    }

    /**
     * Eski bog'lanish ko'rsatgan hujjat kodni band qilmagan (kodi bo'shatilgan yoki o'tkazilmagan «❌ Adesk'da o'chirilgan») —
     * bog'lanmaydi, asl POST xatosi ko'rsatiladi (haqiqiy xato yashirilmasin).
     */
    @Test
    void oldDocumentThatDoesNotHoldTheCodeIsNotLinked() {
        when(ms.findByExternalCode(anyString(), anyString())).thenReturn(null);
        when(ms.postEntity(anyString(), anyString())).thenThrow(new IllegalStateException("MoySklad HTTP 412: validation"));
        when(repo.findByKindAndAdeskId(AdeskLink.MONEY, 150300001L)).thenReturn(List.of(oldLink("ms-freed", 150300001L), oldLink("ms-unposted", 150300001L)));
        when(ms.fetchJson("entity/cashin/ms-freed")).thenReturn(JsonNodeFactory.instance.objectNode()
                .put("id", "ms-freed").put("name", "01290").put("externalCode", "adesk:150300001~ms-freed").put("applicable", true));
        when(ms.fetchJson("entity/cashin/ms-unposted")).thenReturn(JsonNodeFactory.instance.objectNode()
                .put("id", "ms-unposted").put("name", "01291").put("externalCode", "adesk:150300001").put("applicable", false));
        svc.handle(r, List.of(income(150300001L)));
        assertNull(moneyLinkSaved());
        AdeskLink err = saved.stream().filter(x -> AdeskLink.ADESK.equals(x.getKind()) && AdeskLink.ERROR.equals(x.getStatus()))
                .reduce((a, b) -> b).orElseThrow();
        assertTrue(err.getError().contains("412"), err.getError());
    }

    /** Tahrirda hujjat turi/firmasi o'zgarsa eski hujjat korzinaga o'tib yangisi yaratiladi — eski hujjat kodni band qilmasin. */
    @Test
    void recreateAfterEditFreesTheCodeBeforeTrashing() {
        r.accountByAd.put(503L, "org-2:acc-2");
        r.orgs = List.of(new MsOrg(ORG, "001 NSB New Star Bukhara МЧЖ", "", "", "001 NSB"), new MsOrg("org-2", "003 ITT", "", "", "003 ITT"));
        AdeskLink l = AdeskLink.builder().kind(AdeskLink.MONEY).msKey("ms-cash").adeskId(150300001L).origin(AdeskLink.FROM_AD)
                .status(AdeskLink.OK).msType("cashin").accountKey(ORG + ":CASH").docDate(TODAY).sumTiyin(7_000_000L).hash("AD:old").build();
        r.links(AdeskLink.MONEY).put("ms-cash", l);
        when(ms.putEntity(anyString(), anyString())).thenReturn(JsonNodeFactory.instance.objectNode());
        AdTx moved = new AdTx(150300001L, 1, new BigDecimal("70000"), TODAY, 503L, null, null, "Plastik naqt qilingan", false, false, "", "", "", null, "р/с", null);
        svc.syncEdits(r, List.of(moved), TODAY.minusDays(7), TODAY);
        org.mockito.InOrder in = inOrder(ms);
        in.verify(ms).putEntity(eq("entity/cashin/ms-cash"), argThat(b -> b.contains("\"externalCode\":\"adesk:150300001~")));
        in.verify(ms).trashEntity("cashin", "ms-cash");
    }

    @Test
    void transferLegsCarryTheirOwnCodes() {
        r.accountByAd.put(502L, ORG + ":acc-1");
        when(ms.fetchJson("entity/organization/" + ORG + "/accounts?limit=100")).thenReturn(JsonNodeFactory.instance.objectNode()
                .set("rows", JsonNodeFactory.instance.arrayNode().add(JsonNodeFactory.instance.objectNode().put("id", "acc-1").put("isDefault", true))));
        r.expenseItems = Map.of("ei-tr", "Перемещение");
        List<String> bodies = new ArrayList<>();
        when(ms.postEntity(anyString(), anyString())).thenAnswer(inv -> {
            bodies.add(inv.getArgument(1));
            return JsonNodeFactory.instance.objectNode().put("id", "ms-" + bodies.size());
        });
        AdTx out = new AdTx(150300010L, 2, new BigDecimal("70000"), TODAY, 502L, null, null, "", true, false, "", "", "", null, "р/с", 150300011L);
        AdTx in = new AdTx(150300011L, 1, new BigDecimal("70000"), TODAY, 501L, null, null, "", true, false, "", "", "", null, "Касса", 150300010L);
        svc.handle(r, List.of(out, in));
        assertEquals(2, bodies.size());
        assertTrue(bodies.stream().anyMatch(b -> b.contains("\"externalCode\":\"adesk:150300010\"")));
        assertTrue(bodies.stream().anyMatch(b -> b.contains("\"externalCode\":\"adesk:150300011\"")));
    }
}
