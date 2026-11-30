package uz.kassa.service.adesk;

import org.junit.jupiter.api.Test;
import uz.kassa.config.AppProps;
import uz.kassa.service.SettingsService;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/** B6.3 (E7): MoySklad perevodlari Adesk'da bitta «Перевод» — standart yoqiq; sozlamada «0» bo'lsa o'chiq qoladi. */
class AdeskConfigDefaultsTest {

    static AdeskConfig cfg(String trConvert) {
        SettingsService s = mock(SettingsService.class);
        when(s.get(anyString())).thenReturn(Optional.empty());
        if (trConvert != null) when(s.get(AdeskConfig.TR_CONVERT)).thenReturn(Optional.of(trConvert));
        return new AdeskConfig(s, mock(AppProps.class));
    }

    @Test
    void transferConversionIsOnByDefault() {
        assertTrue(cfg(null).trConvert());
        assertTrue(cfg("1").trConvert());
        assertFalse(cfg("0").trConvert(), "foydalanuvchi o'chirgan bo'lsa — o'chiq");
    }

    /** MCP standart holatda o'chiq (faqat HTTPS'dan keyin qo'lda yoqiladi). */
    @Test
    void mcpIsOffByDefault() {
        assertFalse(cfg(null).mcpEnabled());
    }

    /** Eski «1» (manfiy son) — Adesk rad etdi: o'chiq hisoblanadi (83 xato har yurishda takrorlanmasin). */
    @Test
    void returnsModeLegacyValueIsOff() {
        SettingsService s = mock(SettingsService.class);
        when(s.get(anyString())).thenReturn(Optional.empty());
        AdeskConfig c = new AdeskConfig(s, mock(AppProps.class));
        assertEquals(AdeskConfig.RET_OFF, c.returnsMode());
        for (String v : new String[]{"price", "sum", "1", "0"}) {
            when(s.get(AdeskConfig.RETURNS_NEGATIVE)).thenReturn(Optional.of(v));
            assertEquals(v.equals("price") || v.equals("sum") ? v : AdeskConfig.RET_OFF, c.returnsMode(), v);
        }
    }
}
