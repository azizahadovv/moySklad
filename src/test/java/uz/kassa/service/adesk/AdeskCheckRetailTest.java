package uz.kassa.service.adesk;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import uz.kassa.repo.AdeskLinkRepo;
import uz.kassa.service.moysklad.MsAuthException;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * B7: kunlik solishtiruvda tovar hujjatlari soni — chakana savdo faqat adesk.retail yoqiq bo'lsa sanaladi. «Розница» huquqi yo'q (403)
 * bo'lsa hisobot yiqilmaydi: shu tur «ўқилмади» deb ko'rsatiladi (aks holda REPORT_SENT yozilmay, har 30 daqiqada to'liq sinxron).
 */
class AdeskCheckRetailTest {

    AdeskConfig cfg;
    AdeskClient ad;
    AdeskMsReader msr;
    AdeskLinkRepo repo;
    AdeskCheckService svc;

    @BeforeEach
    void setUp() {
        cfg = mock(AdeskConfig.class);
        ad = mock(AdeskClient.class);
        msr = mock(AdeskMsReader.class);
        repo = mock(AdeskLinkRepo.class);
        when(cfg.start()).thenReturn(LocalDate.of(2026, 9, 1));
        when(cfg.effectiveEnd()).thenReturn(LocalDate.of(2026, 11, 29));
        when(cfg.today()).thenReturn(LocalDate.of(2026, 11, 29));
        when(cfg.zone()).thenReturn(ZoneId.of("Asia/Tashkent"));
        when(cfg.catIncome()).thenReturn("Выручка");
        when(cfg.catTransfer()).thenReturn("Перемещение");
        when(cfg.catAdjust()).thenReturn("Корректировка остатков");
        when(msr.moneySnapshot(any(), any(), any())).thenReturn(new AdeskMsReader.MoneySnap(Map.of(), List.of(), true));
        when(msr.countTransferable(anyString(), any(), any())).thenAnswer(inv -> switch (inv.<String>getArgument(0)) {
            case "demand" -> 10;
            case "retaildemand" -> 7;
            case "retailsalesreturn" -> 2;
            default -> 0;
        });
        svc = new AdeskCheckService(cfg, ad, msr, repo);
    }

    @Test
    void retailIsCountedOnlyWhenOn() {
        String off = svc.check().html();
        assertTrue(off.contains("Отгрузка + возврат поставщику"), off);
        verify(msr, never()).countTransferable(eq("retaildemand"), any(), any());
        when(cfg.retail()).thenReturn(true);
        String on = svc.check().html();
        assertTrue(on.contains("Отгрузка + розница + возврат поставщику: MoySklad 17"), on);
    }

    /** 2026-12-25: 💳 qarz korrektirovkasi «out» bo'lsa ham kunlik hisobotda otgruzka, tushum yoki ortiqcha yozuv emas. */
    @Test
    void debtCorrectionDoesNotChangeTheReport() {
        String before = svc.check().html();
        when(ad.commitments(any(), any())).thenReturn(List.of(new AdeskClient.AdCommit(900L, 2, new java.math.BigDecimal("5000000"),
                LocalDate.of(2026, 10, 5), 11L, "MS Корректировка взаиморасчетов №00497", true, null)));
        assertEquals(before, svc.check().html());
    }

    @Test
    void forbiddenRetailDoesNotBreakTheReport() {
        when(cfg.retail()).thenReturn(true);
        when(msr.countTransferable(eq("retaildemand"), any(), any())).thenThrow(new MsAuthException(403, "https://ms/entity/retaildemand"));
        AdeskCheckService.Result res = svc.check();
        assertTrue(res.html().contains("Розничная продажа") && res.html().contains("ўқилмади"), res.html());
        assertFalse(res.equal());
    }

    @Test
    void unauthorizedStillStopsTheReport() {
        when(cfg.retail()).thenReturn(true);
        when(msr.countTransferable(eq("retaildemand"), any(), any())).thenThrow(new MsAuthException(401, "https://ms/entity/retaildemand"));
        assertThrows(MsAuthException.class, () -> svc.check());
    }
}
