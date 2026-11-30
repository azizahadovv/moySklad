package uz.kassa.service.moysklad;

/**
 * MoySkladHttp → {@link MsAuthMonitor}: ok=false — 401/403 javob; ok=true — muvaffaqiyatsizlikdan keyingi birinchi 200
 * (har muvaffaqiyatli so'rovga hodisa chiqmaydi).
 */
public record MsAuthEvent(boolean ok, int status, String url) {}
