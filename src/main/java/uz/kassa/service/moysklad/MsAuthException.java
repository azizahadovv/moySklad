package uz.kassa.service.moysklad;

/**
 * MoySklad 401/403 — token ishlamayapti yoki huquq yo'q (B1, E1). FATAL: yurish to'xtaydi, kursor va watermark
 * surilmaydi, hech narsa o'chirilmaydi. 2026-11-28 gacha bu holat null («bo'sh ro'yxat») bo'lib qaytardi va sinxron
 * jimgina hujjatlarni o'tkazib yuborardi. IllegalStateException'dan meros — eski «ISE bo'lsa to'xta» joylari ham to'xtaydi.
 */
public class MsAuthException extends IllegalStateException {

    private final int status;
    private final String url;

    public MsAuthException(int status, String url) {
        super("MoySklad " + (status == 401 ? "tokeni ishlamayapti (HTTP 401)" : "ruxsat bermadi (HTTP " + status + ", " + MoySkladHttp.endpoint(url) + ")"));
        this.status = status;
        this.url = url == null ? "" : url;
    }

    /** 403 — faqat bitta bo'limga ruxsat yo'q (2026-11-29 user qarori: o'sha bo'lim to'xtaydi, qolganlari ishlaydi); 401 — token. */
    public boolean forbidden() { return status == 403; }

    /** «entity/retaildemand» → «retaildemand» (bo'lim nomi). */
    public String entity() {
        String e = MoySkladHttp.endpoint(url);
        int i = e.indexOf('/');
        return i < 0 ? e : e.substring(i + 1);
    }

    public int status() { return status; }

    public String url() { return url; }
}
