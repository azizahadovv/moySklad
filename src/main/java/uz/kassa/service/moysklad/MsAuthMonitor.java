package uz.kassa.service.moysklad;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import uz.kassa.config.AppProps;
import uz.kassa.domain.Role;
import uz.kassa.service.NotificationService;
import uz.kassa.service.NotifySwitches;

import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.function.LongSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static uz.kassa.bot.TextUtil.esc;

/**
 * B1 (E1): MoySklad 401/403 — SuperAdmin'ga birinchi javobda darhol, keyin soatiga bir marta (tiklanguncha), tiklanganda
 * bitta «✅». 2026-11-28 09:51 dan token ishlamagan, bot esa hech kimga aytmagan — Adesk'ka 28–29.11 hujjatlari o'tmay qolgan.
 * Ogohlantirishlar oralig'i epizodlar orasida ham saqlanadi: bitta bo'limda 403, boshqalarida 200 almashib tursa — spam yo'q.
 * 🔕 Хабарномалар: «🚨 Texnik ogohlantirishlar» (TEXNIK_OGOH).
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class MsAuthMonitor {

    static final long HOUR = 3_600_000L;
    private static final DateTimeFormatter DT = DateTimeFormatter.ofPattern("dd.MM HH:mm");
    private static final Pattern PATH = Pattern.compile("(entity|report)/[^?#]*");

    private final NotificationService notify;
    private final AppProps props;

    /** Hozirgi vaqt (ms) — testda almashtiriladi. */
    LongSupplier clock = System::currentTimeMillis;

    private long failSince = 0;        // joriy epizod boshlangan payt (0 — hammasi joyida)
    private long lastAlertAt = 0;      // oxirgi ogohlantirish (epizodlar orasida ham)
    private boolean alertedThisEpisode = false;

    @EventListener
    public void on(MsAuthEvent e) {
        if (e.ok()) recovered();
        else failed(e.status(), e.url());
    }

    public synchronized boolean failing() { return failSince != 0; }

    /** Epizod boshlangan payt (ms), 0 — muammo yo'q (panel uchun). */
    public synchronized long failSince() { return failSince; }

    private void failed(int status, String url) {
        String text;
        synchronized (this) {
            long now = clock.getAsLong();
            if (failSince == 0) failSince = now;
            if (lastAlertAt != 0 && now - lastAlertAt < HOUR) return;
            lastAlertAt = now;
            alertedThisEpisode = true;
            text = alertText(status, url, failSince);
        }
        send(text);
    }

    private void recovered() {
        String text;
        synchronized (this) {
            if (failSince == 0) return;
            long now = clock.getAsLong();
            boolean announce = alertedThisEpisode;
            text = announce ? "✅ <b>MoySklad tokeni tiklandi</b> — sinxron davom etadi.\n"
                    + "To'xtagan vaqt: " + fmt(failSince) + " – " + fmt(now) + " (" + Math.max(1, (now - failSince) / 60_000) + " daqiqa). "
                    + "O'tmagan hujjatlar keyingi sinxronda o'qiladi." : null;
            failSince = 0;
            alertedThisEpisode = false;
        }
        if (text != null) send(text);
    }

    private String alertText(int status, String url, long since) {
        if (status == 401)
            return "⚠️ <b>MoySklad tokeni ishlamayapti — sinxron to'xtadi</b>\n\n"
                    + "HTTP 401 · " + fmt(since) + " dan beri\n"
                    + "Yangi hujjatlar botga va Adesk'ka o'tmayapti. Kursorlar joyida: tiklangach o'tmagan hujjatlar o'zi o'qiladi.\n\n"
                    + "<i>Yangi kalit: ⚙️ Настройка → 🔑 MoySklad API. Tiklanguncha har soatda eslatiladi.</i>";
        // 403 — faqat shu bo'lim to'xtaydi (2026-11-29 user qarori), qolganlari ishlaydi
        return "⚠️ <b>MoySklad ruxsat bermadi — «" + esc(path(url)) + "» bo'limi to'xtadi</b>\n\n"
                + "HTTP 403 · " + fmt(since) + " dan beri\n"
                + "Shu bo'lim hujjatlari botga va Adesk'ka o'tmayapti, qolgan bo'limlar ishlayapti. Bo'lim kursori joyida: "
                + "ruxsat tiklangach o'tmagan hujjatlar o'zi o'qiladi.\n\n"
                + "<i>MoySklad'da token egasining shu bo'limga huquqini tekshiring. Tiklanguncha har soatda eslatiladi.</i>";
    }

    /** URL'dan «entity/…» qismi — so'rov parametrlari (filtr, token emas, lekin uzun) ko'rsatilmaydi. */
    static String path(String url) {
        if (url == null) return "";
        Matcher m = PATH.matcher(url);
        return m.find() ? m.group() : url.replaceAll("\\?.*$", "");
    }

    private String fmt(long ms) { return DT.format(Instant.ofEpochMilli(ms).atZone(props.zoneId())); }

    private void send(String text) {
        try { notify.toRole(NotifySwitches.TEXNIK_OGOH, Role.SUPERADMIN, text, null); }
        catch (Exception ex) { log.warn("MoySklad ruxsat xabari yuborilmadi: {}", ex.toString()); }
    }
}
