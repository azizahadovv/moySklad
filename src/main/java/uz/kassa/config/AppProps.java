package uz.kassa.config;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;
import java.time.ZoneId;

@Component
@ConfigurationProperties(prefix = "app")
@Getter @Setter
public class AppProps {
    private String zone = "Asia/Tashkent";
    private int reminderHour = 21;
    /** Test bot rejimi: barcha rejalashtirilgan ishlar o'chadi (pendingDeleteTick dan tashqari), MoySklad tokeni faqat .env dan. */
    private boolean verifyOnly = false;

    /** verify_only rejimida nazorat/Adesk amali so'ralganda javob (bot — lotin). */
    public static final String VERIFY_ONLY_TEXT = "⚠️ verify_only rejimi — faqat 🔍 solishtirish ishlaydi.";
    /** Xuddi shu, Mini App uchun (atrofidagi matnlar kirill). */
    public static final String VERIFY_ONLY_TEXT_CYR = "⚠️ verify_only режими — фақат 🔍 солиштириш ишлайди.";
    private Bot bot = new Bot();
    private Superadmin superadmin = new Superadmin();
    private Moysklad moysklad = new Moysklad();
    private Adesk adesk = new Adesk();

    /** Telegram Mini App ochiladigan tashqi HTTPS manzil (bo'sh — tugma ko'rsatilmaydi). */
    private String webappUrl = "";

    private Gsheet gsheet = new Gsheet();

    /**
     * Google Sheets integratsiyasi. Ikki rejim:
     *  1) Apps Script web-app (scriptUrl + secret) — Cloud'siz, oson;
     *  2) Service account (credentials JSON) — Cloud orqali.
     */
    @Getter @Setter public static class Gsheet {
        private String id = "";
        private String credentials = "";
        private String scriptUrl = "";
        private String secret = "";
    }

    public ZoneId zoneId() { return ZoneId.of(zone); }

    /** 📒 Adesk integratsiyasi (docs/ADESK.md). Token bot ichidan ham kiritiladi (settings «adesk.token» ustuvor). */
    @Getter @Setter public static class Adesk {
        private String token = "";
        private String baseUrl = "https://api.adesk.ru";
        /** B2.1: Adesk'ni boshqaradigan yagona server nomi (.env ADESK_HOST). Bo'sh yoki boshqa mashina — Adesk ishlamaydi. */
        private String host = "";
        /** Host mashinaning nomi o'qiladigan fayl (docker-compose: /etc/hostname → /etc/host_hostname, faqat o'qish). */
        private String hostFile = "/etc/host_hostname";
    }

    @Getter @Setter public static class Bot {
        private String token;
        private String username;
    }
    @Getter @Setter public static class Superadmin {
        private Long telegramId = 0L;
        private String name = "SuperAdmin";
    }
    @Getter @Setter public static class Moysklad {
        private String token;
        private String baseUrl = "https://api.moysklad.ru/api/remap/1.2";
        private int syncOverlapMinutes = 2;
        /** Reconcile (chuqur solishtiruv) qamrab oladigan kunlar soni. */
        private int reconcileDays = 7;
        /**
         * Ledger boshlanish sanasi (yyyy-MM-dd). Boshlang'ich qoldiqlar shu sanaga
         * kalibrlangan: bundan ESKI hujjatlar sinxronga olinmaydi va bazadagi shu
         * sanadan eski yozuvlarga tegilmaydi (aks holda ikki marta hisoblanadi).
         */
        private String ledgerStartDate = "";
    }
}
