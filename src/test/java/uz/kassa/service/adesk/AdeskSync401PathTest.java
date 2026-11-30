package uz.kassa.service.adesk;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import uz.kassa.config.AppProps;
import uz.kassa.domain.AdeskLink;
import uz.kassa.repo.AdeskLinkRepo;
import uz.kassa.service.SettingsService;
import uz.kassa.service.adesk.AdeskMsReader.MsOrg;
import uz.kassa.service.moysklad.MoySkladClient;
import uz.kassa.service.moysklad.MoySkladHttp;

import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * B1 testi («401 → kursor o'zgarmaydi; link o'chmaydi») haqiqiy o'qish yo'li bilan: AdeskMsReader → MoySkladClient → MoySkladHttp,
 * MoySklad har so'rovga 401 beradi. B1 gacha bu yo'l «bo'sh ro'yxat» berardi va to'liq yurish bog'langan HAMMA operatsiya va
 * majburiyatlarni Adesk'dan o'chirib, kursorlarni surardi (AUDIT 3.9-8).
 */
class AdeskSync401PathTest {

    static final String ORG = "org-1";
    static final LocalDate START = LocalDate.of(2026, 9, 1);

    AdeskConfig cfg;
    AdeskClient ad;
    AdeskLinkRepo repo;
    AdeskSyncService svc;
    List<AdeskLink> saved;
    AdeskLink old, oldC;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() throws Exception {
        SettingsService settings = mock(SettingsService.class);
        when(settings.get("moysklad.token")).thenReturn(Optional.of("expired"));
        AppProps props = new AppProps();
        props.getMoysklad().setBaseUrl("https://ms.test");
        MoySkladHttp http = new MoySkladHttp(props, settings);
        HttpClient client = mock(HttpClient.class);
        HttpResponse<byte[]> r401 = mock(HttpResponse.class);
        when(r401.statusCode()).thenReturn(401);
        when(r401.body()).thenReturn("{\"errors\":[{\"error\":\"Ошибка аутентификации\"}]}".getBytes(StandardCharsets.UTF_8));
        when(r401.headers()).thenReturn(HttpHeaders.of(Map.of(), (a, b) -> true));
        when(client.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class))).thenReturn(r401);
        ReflectionTestUtils.setField(http, "http", client);
        AdeskMsReader msr = new AdeskMsReader(new MoySkladClient(props, http));

        cfg = mock(AdeskConfig.class);
        ad = mock(AdeskClient.class);
        repo = mock(AdeskLinkRepo.class);
        when(cfg.start()).thenReturn(START);
        when(cfg.effectiveEnd()).thenReturn(LocalDate.of(2026, 11, 29));
        when(cfg.today()).thenReturn(LocalDate.of(2026, 11, 29));
        when(cfg.catIncome()).thenReturn("Выручка");
        when(cfg.catTransfer()).thenReturn("Перемещение");
        when(cfg.currency()).thenReturn("UZS");
        when(cfg.get(anyString())).thenReturn(Optional.empty());
        saved = new ArrayList<>();
        when(repo.save(any())).thenAnswer(inv -> { AdeskLink l = inv.getArgument(0); saved.add(l); return l; });
        when(repo.findByKind(anyString())).thenReturn(List.of());
        old = AdeskLink.builder().kind(AdeskLink.MONEY).msKey("ms-1306").adeskId(150253542L).status(AdeskLink.OK)
                .updatedAt(Instant.now().minusSeconds(3600)).build();
        oldC = AdeskLink.builder().kind(AdeskLink.COMMIT).msKey("ms-demand-1").adeskId(9001L).status(AdeskLink.OK)
                .updatedAt(Instant.now().minusSeconds(3600)).build();
        when(repo.findByKind(AdeskLink.MONEY)).thenReturn(List.of(old));
        when(repo.findByKind(AdeskLink.COMMIT)).thenReturn(List.of(oldC));
        when(ad.transactions(any(), any())).thenReturn(List.of());
        when(ad.commitments(any(), any())).thenReturn(List.of());
        svc = new AdeskSyncService(cfg, ad, msr, repo, mock(AdeskReverseService.class));
    }

    AdeskRun fullRun() {
        AdeskRun r = new AdeskRun(true, LocalDateTime.of(2026, 11, 29, 21, 0), new AtomicBoolean(false));
        r.orgs = List.of(new MsOrg(ORG, "001 NSB New Star Bukhara МЧЖ 302037932", "", "302037932", "001 NSB"));
        r.expenseItems = Map.of();
        r.account.put(ORG + ":CASH", 501L);
        return r;
    }

    private void assertSurvived() {
        verify(ad, never()).removeTransactions(any());
        verify(ad, never()).removeCommitment(anyLong());
        assertTrue(saved.stream().noneMatch(l -> AdeskLink.DELETED.equals(l.getStatus())), "bog'lanish o'chirilmaydi");
        assertEquals(AdeskLink.OK, old.getStatus());
        assertEquals(AdeskLink.OK, oldC.getStatus());
        verify(cfg, never()).set(startsWith(AdeskConfig.CURSOR), anyString());
    }

    @Test
    void fullMoneyRunOnExpiredTokenKeepsEveryLinkAndCursor() {
        try { svc.money(fullRun()); } catch (IllegalStateException expected) { /* B1: yurish to'xtaydi */ }
        assertSurvived();
    }

    @Test
    void fullCommitmentRunOnExpiredTokenKeepsEveryLinkAndCursor() {
        try { svc.commitments(fullRun()); } catch (IllegalStateException expected) { /* B1: yurish to'xtaydi */ }
        assertSurvived();
    }
}
