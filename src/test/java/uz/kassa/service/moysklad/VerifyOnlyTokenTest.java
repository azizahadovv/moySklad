package uz.kassa.service.moysklad;

import org.junit.jupiter.api.Test;
import uz.kassa.config.AppProps;
import uz.kassa.service.SettingsService;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Q12: verify_only (test bot) — MoySklad tokeni faqat .env dan, prod'dan ko'chgan settings jadvali e'tiborga olinmaydi. */
class VerifyOnlyTokenTest {

    private MoySkladHttp http(boolean verifyOnly, SettingsService settings) {
        AppProps props = new AppProps();
        props.setVerifyOnly(verifyOnly);
        props.getMoysklad().setToken(" E ");
        return new MoySkladHttp(props, settings);
    }

    private SettingsService settingsWith(String v) {
        SettingsService s = mock(SettingsService.class);
        when(s.get("moysklad.token")).thenReturn(Optional.of(v));
        return s;
    }

    @Test
    void verifyOnlyIgnoresSettingsToken() {
        SettingsService s = settingsWith("S");
        assertEquals("E", http(true, s).currentToken());
        verify(s, never()).get("moysklad.token");
    }

    @Test
    void normalModeStillPrefersSettingsToken() {
        assertEquals("S", http(false, settingsWith("S")).currentToken());
    }

    @Test
    void verifyOnlyRejectsTokenChange() {
        SettingsService s = settingsWith("S");
        MoySkladHttp h = http(true, s);
        IllegalStateException ex = assertThrows(IllegalStateException.class, () -> h.updateToken("x".repeat(30)));
        assertTrue(ex.getMessage().contains("verify_only"));
        verify(s, never()).set(anyString(), anyString());
    }
}
