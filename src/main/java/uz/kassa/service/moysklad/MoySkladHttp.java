package uz.kassa.service.moysklad;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import uz.kassa.config.AppProps;
import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.zip.GZIPInputStream;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import static uz.kassa.service.moysklad.MoySkladClient.*;

/**
 * MoySklad API transporti: token (baza/.env), HTTP so'rov, sahifalab o'qish (rows/rowsFiltered/rowsAll), gzip, 403 kuzatuvi.
 * (MoySkladClient dan ajratilgan — xatti-harakat o'zgarmagan.)
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class MoySkladHttp {

    private final AppProps props;
    private final uz.kassa.service.SettingsService settings;
    final ObjectMapper om = new ObjectMapper();
    /** 2026-12-03: timeout'siz edi — bitta osilgan so'rov 🤖 solishtirish fon ishini va darvozadagi joyni abadiy band qilardi. */
    final HttpClient http = HttpClient.newBuilder().connectTimeout(java.time.Duration.ofSeconds(20)).build();
    /** Bitta so'rov javobini kutish chegarasi (katta hisobotlar ham shunga sig'adi). */
    static final java.time.Duration REQUEST_TIMEOUT = java.time.Duration.ofSeconds(120);

    /** Joriy token keshi (settings o'zgarganda null qilinadi). */
    private volatile String cachedToken = null;

    /** 401/403 va undan keyingi tiklanish hodisalari ({@link MsAuthMonitor}). Konstruktorda emas — eski testlar o'zgarmasin. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.springframework.context.ApplicationEventPublisher events;
    /**
     * Hozir yiqilib turgan joylar: 401 — butun token ({@link #TOKEN_KEY}, istalgan 200 tiklaydi); 403 — bo'lim («entity/retaildemand»,
     * faqat shu bo'limning 200 javobi tiklaydi). To'plam bo'shaganda bitta «tiklandi» hodisasi — boshqa bo'limning 200 javobi
     * yiqilgan bo'lim turganda soxta «✅» bermasin.
     */
    private final java.util.Set<String> failing = java.util.concurrent.ConcurrentHashMap.newKeySet();
    static final String TOKEN_KEY = "*token*";
    private static final java.util.regex.Pattern ENDPOINT = java.util.regex.Pattern.compile("(entity|report)/[^/?#]+");

    /** «https://…/entity/retaildemand?limit=100» → «entity/retaildemand». */
    static String endpoint(String url) {
        java.util.regex.Matcher m = ENDPOINT.matcher(url == null ? "" : url);
        return m.find() ? m.group() : String.valueOf(url);
    }

    private void publish(MsAuthEvent e) {
        if (events == null) return;
        try { events.publishEvent(e); }
        catch (Exception ex) { log.warn("MoySklad ruxsat hodisasi yuborilmadi: {}", ex.toString()); }   // xabar xatosi so'rovni buzmasin
    }

    /** Oxirgi 401/403 (huquq yetmagan) javob vaqti va URL — sinxron ogohlantirishi uchun (M4). */
    private volatile long last403At = 0;
    private volatile String last403Url = "";


    public long last403At() { return last403At; }

    public String last403Url() { return last403Url; }


    /**
     * Amaldagi token: avval settings jadvalidagi «moysklad.token» (SuperAdmin
     * botdan o'zgartirgan bo'lsa), bo'lmasa .env dagi MOYSKLAD_TOKEN.
     */
    public String currentToken() {
        if (props.isVerifyOnly()) {   // verify_only: settings (prod'dan ko'chgan) hech qachon o'qilmaydi
            String env = props.getMoysklad().getToken();
            return env == null ? "" : env.trim();
        }
        String t = cachedToken;
        if (t == null) {
            t = settings.get("moysklad.token").orElse("").trim();
            if (t.isBlank()) {
                String env = props.getMoysklad().getToken();
                t = env == null ? "" : env.trim();
            }
            cachedToken = t;
        }
        return t;
    }


    /** SuperAdmin yangi kalit kiritdi — saqlash va keshni yangilash. */
    public void updateToken(String token) {
        if (props.isVerifyOnly()) throw new IllegalStateException("verify_only: token o'zgartirilmaydi");
        settings.set("moysklad.token", token == null ? "" : token.trim());
        cachedToken = null;
    }


    /** Kalitni tekshirish: API oddiy so'rovga 200 qaytarsa — yaroqli. */
    public boolean testToken(String token) {
        try {
            HttpRequest req = HttpRequest.newBuilder(
                            URI.create(props.getMoysklad().getBaseUrl() + "/entity/currency?limit=1"))
                    .header("Authorization", "Bearer " + token)
                    .header("Accept", "application/json;charset=utf-8")
                    .header("Accept-Encoding", "gzip")
                    .timeout(REQUEST_TIMEOUT)
                    .GET().build();
            HttpResponse<byte[]> resp = exchange(req, true, "entity/currency");   // 2026-12-03: darvoza orqali
            return resp.statusCode() == 200;
        } catch (Exception e) {
            return false;
        }
    }


    /* -------------------- umumiy sahifalangan GET -------------------- */

    /** MoySklad API vaqt zonasi: Moskva (UTC+3) — javobdagi va filtrdagi barcha vaqtlar shunda. */
    public static final java.time.ZoneId MS_ZONE = java.time.ZoneId.of("Europe/Moscow");

    /** Bot (Toshkent) vaqtini MoySklad (Moskva) vaqtiga o'giradi — filtrlar uchun. */
    public LocalDateTime toMs(LocalDateTime local) {
        return local.atZone(props.zoneId()).withZoneSameInstant(MS_ZONE).toLocalDateTime();
    }

    /** MoySklad (Moskva) vaqtini bot (Toshkent) vaqtiga o'giradi — javoblar uchun. */
    public LocalDateTime fromMs(LocalDateTime ms) {
        return ms.atZone(MS_ZONE).withZoneSameInstant(props.zoneId()).toLocalDateTime();
    }

    /**
     * updated>=… bo'yicha sahifalab o'qish. updatedFrom — BOT (Toshkent) vaqti; MoySklad filtri
     * Moskva vaqtida ishlaydi, shuning uchun 2 soat orqaga o'giriladi (aks holda yangi hujjatlar
     * 2 soat ko'rinmaydi — 2026-09-08 gacha shunday edi, reconcile 10 daqiqada yopib turardi).
     */
    List<JsonNode> rows(String entity, String extraQuery, LocalDateTime updatedFrom) {
        String filter = URLEncoder.encode(
                "updated>=" + toMs(updatedFrom).format(FILTER_FMT), StandardCharsets.UTF_8);
        return rowsFiltered(entity, extraQuery, filter);
    }


    List<JsonNode> rowsFiltered(String entity, String extraQuery, String filter) {
        List<JsonNode> out = new ArrayList<>();
        for (int page = 0; ; page++) {
            // Himoya: 30 000+ hujjat bir siklda — exception, watermark surilmaydi,
            // keyingi siklda davom etadi (hujjat YO'QOLMAYDI, avvalgi 1000-lik limit yo'qotardi).
            if (page >= 300)
                throw new IllegalStateException("MoySklad: " + entity
                        + " bo'yicha 30000+ hujjat bir siklda — keyingi siklda davom etadi");
            String url = props.getMoysklad().getBaseUrl()
                    + "/entity/" + entity
                    + "?limit=100&offset=" + (page * 100)
                    + "&order=updated,asc&filter=" + filter + extraQuery;
            JsonNode root = getJson(url);
            if (root == null) throw new IllegalStateException("MoySklad javobi bo'sh: " + entity);   // «bo'sh ro'yxat» emas (B1)
            JsonNode rws = root.path("rows");
            for (JsonNode r : rws) out.add(r);
            if (rws.size() < 100) break;
        }
        return out;
    }


    /**
     * Sana/updated filtrisiz TO'LIQ ro'yxat (hisob yaratilgandan buyon) — faqat
     * kamdan-kam ishlaydigan Click balans auditida ishlatiladi. Sahifalar orasida
     * kichik pauza — MoySklad rate-limit (~45 so'rov/3 soniya)ga tegmaslik uchun.
     */
    List<JsonNode> rowsAll(String entity, String extraQuery) {
        List<JsonNode> out = new ArrayList<>();
        for (int page = 0; page < 400; page++) {
            String url = props.getMoysklad().getBaseUrl()
                    + "/entity/" + entity
                    + "?limit=100&offset=" + (page * 100) + extraQuery;
            JsonNode root = getJson(url);
            if (root == null) throw new IllegalStateException("MoySklad javobi bo'sh: " + entity);   // «bo'sh ro'yxat» emas (B1)
            JsonNode rws = root.path("rows");
            for (JsonNode r : rws) out.add(r);
            if (rws.size() < 100) break;
            try { Thread.sleep(150); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); break; }
        }
        return out;
    }


    /**
     * Bitta GET so'rov. 401/403 -> {@link MsAuthException} (B1: oldin null qaytib, ro'yxat «bo'sh» ko'rinardi va kursorlar
     * surilardi). Boshqa xatolar (429/5xx/tarmoq) -> exception: sync watermark'ni surmasligi kerak,
     * aks holda o'qilmagan hujjatlar butunlay yo'qoladi.
     */
    JsonNode getJson(String url) {
        return request(url, null, false);
    }


    /** GET; 404 (obyekt o'chirilgan) -> null. 401/403 -> MsAuthException (last403 belgilanadi). Boshqa xato -> exception. */
    JsonNode getJsonOr404(String url) {
        return request(url, null, true);
    }


    /** POST JSON (masalan /report/counterparty ro'yxati). Xatoda exception. */
    JsonNode postJson(String url, String jsonBody) {
        return request(url, jsonBody, false);
    }


    /** PUT JSON — mavjud obyektni o'zgartirish (📒 Adesk'da tahrirlangan operatsiya). Xatoda exception. */
    JsonNode putJson(String url, String jsonBody) {
        return request("PUT", url, jsonBody, false);
    }


    /* ==================== TEZLIK CHEGARASI (2026-09-18) ====================
     * MoySklad limiti: 45 so'rov / 3 soniya, 5 parallel. Bot bir necha jadval ishi (nazorat, sinxron, ombor,
     * Click hisobot) bir vaqtda so'rov yuborib 429 «bo'roni»ga tushardi — bitta 429 dan keyin qolgan hamma
     * ish ham 429 olar, ombor sinxroni to'xtab qolardi. Endi BARCHA so'rovlar shu darvozadan o'tadi:
     * oynada 36 tadan ko'p emas, 4 paralleldan ko'p emas; 429 kelsa X-Lognex-Retry-After qadar hamma
     * kutadi va so'rov qaytariladi.
     * 2026-12-03: 429 uchun alohida hisoblagich (5 marta) — avval 5xx/tarmoq urinishlari bilan bitta edi va 429 butunlay
     * chaqiruvchiga (🤖 adesk_document) chiqib ketardi. */
    private static final int WINDOW_MS = 3000, WINDOW_MAX = 36, PARALLEL = 4, RETRY_429 = 5, RETRY_5XX = 3;
    private final java.util.ArrayDeque<Long> stamps = new java.util.ArrayDeque<>();
    private final java.util.concurrent.Semaphore parallel = new java.util.concurrent.Semaphore(PARALLEL, true);
    /** 429 dan keyin shu vaqtgacha (epoch ms) hech kim so'ramaydi. */
    private volatile long pauseUntil = 0;

    private void acquireSlot() throws InterruptedException {
        while (true) {
            long wait;
            synchronized (stamps) {
                long now = System.currentTimeMillis();
                while (!stamps.isEmpty() && now - stamps.peekFirst() >= WINDOW_MS) stamps.pollFirst();
                long pause = pauseUntil - now;
                if (pause > 0) wait = pause;
                else if (stamps.size() < WINDOW_MAX) { stamps.addLast(now); return; }
                else wait = WINDOW_MS - (now - stamps.peekFirst()) + 5;
            }
            Thread.sleep(Math.max(5, Math.min(wait, 5000)));
        }
    }

    /**
     * 429 javobidan kutish vaqti (ms): X-Lognex-Retry-After (ms), bo'lmasa standart Retry-After (soniya), bo'lmasa 1500;
     * 500…10 000 oralig'ida.
     */
    static long retryAfterMs(HttpResponse<?> resp) {
        long v = 1500;
        try {
            var lognex = resp.headers().firstValue("X-Lognex-Retry-After");
            var std = resp.headers().firstValue("Retry-After");
            if (lognex.isPresent()) v = Long.parseLong(lognex.get().trim());
            else if (std.isPresent()) v = Long.parseLong(std.get().trim()) * 1000;
        } catch (NumberFormatException ignored) { }
        return Math.max(500, Math.min(v, 10_000));
    }

    /** GET so'rovi (joriy token, gzip, timeout) — darvoza va qayta urinishlar orqali; javob xom holda (holati chaqiruvchida). */
    HttpResponse<byte[]> exchangeGet(String url) throws java.io.IOException, InterruptedException {
        HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                .header("Authorization", "Bearer " + currentToken())
                .header("Accept", "application/json;charset=utf-8")
                .header("Accept-Encoding", "gzip")
                .timeout(REQUEST_TIMEOUT)
                .GET().build();
        return exchange(req, true, url);
    }

    /**
     * Darvoza (oyna + parallel) va qayta urinishlar: tarmoq xatosi (faqat GET, 2 marta), 502/503/504 (faqat GET, 3 marta),
     * 429 (hamma usul — so'rov bajarilmagan, 5 marta, hamma kutadi). Har turning hisoblagichi alohida.
     */
    HttpResponse<byte[]> exchange(HttpRequest req, boolean get, String url) throws java.io.IOException, InterruptedException {
        HttpResponse<byte[]> resp;
        int netTry = 0, srvTry = 0, limTry = 0;
        while (true) {
            acquireSlot();
            parallel.acquire();
            try { resp = http.send(req, HttpResponse.BodyHandlers.ofByteArray()); }
            catch (java.io.IOException io) {
                // 2026-10-06: «Connection reset» bir soatlik Adesk yuklashini butunlay to'xtatardi. GET o'qish — takrorlash xavfsiz:
                // 2 martagacha qayta. POST qaytarilmaydi (yaratish so'rovi serverga yetgan bo'lsa dublikat bo'ladi).
                if (!get || netTry >= 2) throw io;
                netTry++;
                log.info("MoySklad tarmoq xatosi ({}) — qayta {}/2: {}", io.getMessage(), netTry, url);
                Thread.sleep(1000L * netTry * netTry);
                continue;
            }
            finally { parallel.release(); }
            // 2026-11-04: MoySklad'ning qisqa 502/503/504 uzilishi butun sinxronni yiqitardi. O'qish qaytariladi; POST/PUT — yo'q (dublikat xavfi)
            int code = resp.statusCode();
            if (get && (code == 502 || code == 503 || code == 504) && srvTry < RETRY_5XX) {
                srvTry++;
                log.info("MoySklad HTTP {} — qayta {}/{}: {}", code, srvTry, RETRY_5XX, url);
                Thread.sleep(1500L * srvTry);
                continue;
            }
            if (code != 429) return resp;
            long ms = retryAfterMs(resp);
            synchronized (stamps) { pauseUntil = Math.max(pauseUntil, System.currentTimeMillis() + ms); }
            if (limTry >= RETRY_429) return resp;
            limTry++;
            log.info("MoySklad 429 (limit) — {} ms kutib qayta ({}/{}): {}", ms, limTry, RETRY_429, url);
        }
    }

    private JsonNode request(String url, String postBody, boolean nullOn404) {
        return request(postBody == null ? "GET" : "POST", url, postBody, nullOn404);
    }

    private JsonNode request(String method, String url, String reqBody, boolean nullOn404) {
        return request(method, url, reqBody, nullOn404, false);
    }

    /**
     * 2026-12-04: tekshiruv o'qishi (hujjatlanmagan korrektirovka hujjati, audit) — 401/403 xato bo'lib qaytadi, lekin «token
     * ishlamayapti» ogohlantirishi, last403 va «to'xtagan bo'lim» belgisi qo'yilmaydi: u endpoint hech qachon tiklanmasligi mumkin.
     */
    JsonNode getJsonQuiet(String url) {
        return request("GET", url, null, false, true);
    }

    private JsonNode request(String method, String url, String reqBody, boolean nullOn404, boolean quiet) {
        boolean get = "GET".equals(method);
        try {
            // MoySklad API Accept-Encoding: gzip bo'lmasa 415 qaytaradi
            HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url))
                    .header("Authorization", "Bearer " + currentToken())
                    .header("Accept", "application/json;charset=utf-8")
                    .header("Accept-Encoding", "gzip")
                    .timeout(REQUEST_TIMEOUT);
            if (get) b.GET();
            else b.header("Content-Type", "application/json")
                  .method(method, HttpRequest.BodyPublishers.ofString(reqBody == null ? "" : reqBody, StandardCharsets.UTF_8));
            HttpResponse<byte[]> resp = exchange(b.build(), get, url);
            String body = decodeBody(resp);
            if ((resp.statusCode() == 401 || resp.statusCode() == 403) && quiet) throw new MsAuthException(resp.statusCode(), url);
            if (resp.statusCode() == 401 || resp.statusCode() == 403) {
                // B1 (E1): null emas — «bo'sh ro'yxat» kursorlarni surib hujjatlarni yo'qotardi (28.11 09:51 dan)
                if (uz.kassa.service.LogThrottle.allow("ms.auth." + resp.statusCode(), 600_000L))
                    log.warn("MoySklad ruxsat yo'q -> HTTP {} ({})", resp.statusCode(), url);
                last403At = System.currentTimeMillis();
                last403Url = url;
                failing.add(resp.statusCode() == 401 ? TOKEN_KEY : endpoint(url));
                publish(new MsAuthEvent(false, resp.statusCode(), url));
                throw new MsAuthException(resp.statusCode(), url);
            }
            if (nullOn404 && resp.statusCode() == 404) return null;
            if (resp.statusCode() != 200)
                throw new IllegalStateException("MoySklad HTTP " + resp.statusCode() + ": "
                        + (body.length() > 200 ? body.substring(0, 200) : body));
            if (!failing.isEmpty()) {   // faqat tiklangan paytda bitta hodisa — har so'rovga emas
                boolean changed = failing.remove(TOKEN_KEY) | failing.remove(endpoint(url));
                if (changed && failing.isEmpty()) publish(new MsAuthEvent(true, 200, url));
            }
            return body.isBlank() ? om.createObjectNode() : om.readTree(body);   // korzinaga o'tkazish — bo'sh javob
        } catch (IllegalStateException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("MoySklad so'rovida xato: " + e.getMessage(), e);
        }
    }


    String decodeBody(HttpResponse<byte[]> resp) throws java.io.IOException {
        byte[] b = resp.body() == null ? new byte[0] : resp.body();
        boolean gzip = resp.headers().firstValue("Content-Encoding")
                .map(v -> v.toLowerCase().contains("gzip")).orElse(false);
        if (gzip && b.length > 0) {
            try (GZIPInputStream in = new GZIPInputStream(new ByteArrayInputStream(b))) {
                b = in.readAllBytes();
            }
        }
        return new String(b, StandardCharsets.UTF_8);
    }

}
