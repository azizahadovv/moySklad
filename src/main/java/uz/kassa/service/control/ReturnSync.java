package uz.kassa.service.control;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import uz.kassa.domain.Shipment;
import uz.kassa.service.moysklad.MoySkladClient;
import uz.kassa.service.moysklad.MoySkladClient.MsReturn;
import uz.kassa.service.moysklad.MsAuthException;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;

/**
 * Otgruzkaga bog'langan mijoz qaytarishlarini (salesreturn) o'qib, {@code Shipment.returnSum}ni yangilaydi.
 * Faqat o'tkazilgan (applicable) qaytarishlar yig'iladi. Id'lar to'plami o'zgarmasa MoySklad'ga so'rov yo'q.
 * <p>{@code returnsKey}: null — qaytarishlar hali o'qilmagan; "" — bog'langan qaytarish yo'q (so'rovsiz «o'qilgan»);
 * aks holda saralangan id'lar SHA-256 hex'i (64 belgi — VARCHAR(600) ustuniga har qancha qaytarishda ham sig'adi).
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class ReturnSync {

    /**
     * Qaytarishni o'qib bo'lmadi (token/ruxsatdan boshqa xato: 429, 5xx, tarmoq) — maydonlar va kalit o'zgarmagan.
     * Xabari — asl xatoniki (masalan «MoySklad HTTP 429: …»). Oddiy oqim (fill) log qilib davom etadi, kalit eski
     * qolgani uchun keyingi safar qayta uriniladi; Q8 tuzatishi (FixApplier) qatorni «yangilanmagan» deb sanaydi.
     */
    public static class ReturnReadException extends RuntimeException {
        ReturnReadException(Throwable cause) { super(String.valueOf(cause.getMessage()), cause); }
    }

    private final MoySkladClient ms;

    /** @return maydonlar o'zgartirilgan bo'lsa true; kalit bir xil bo'lsa false. */
    public boolean sync(Shipment s, List<String> returnIds) {
        return sync(s, returnIds, false);
    }

    /**
     * force=true — kalitga qaramay qayta o'qiydi (qaytarish o'tkazilishi bekor qilingan bo'lishi mumkin).
     * 401/403 — {@link MsAuthException} o'zi chiqadi; boshqa o'qish xatosi — {@link ReturnReadException}
     * (ikkalasida ham maydonlar va kalit o'zgarmaydi).
     */
    public boolean sync(Shipment s, List<String> returnIds, boolean force) {
        List<String> ids = new ArrayList<>(returnIds == null ? List.<String>of() : returnIds);
        if (ids.isEmpty()) {   // bog'langan qaytarish yo'q — so'rovsiz «o'qilgan» (kalit "", null emas)
            boolean changed = !"".equals(s.getReturnsKey()) || s.getReturnSum() != 0 || s.getReturnsN() != 0;
            s.setReturnSum(0);
            s.setReturnsN(0);
            s.setReturnsKey("");
            return changed;
        }
        String key = key(ids);
        if (!force && key.equals(s.getReturnsKey())) return false;
        long sum = 0;
        int n = 0;
        try {
            for (String id : ids) {
                MsReturn r = ms.fetchSalesReturn(id);
                if (r == null) continue;          // o'chirilgan — hisobga olinmaydi
                n++;
                if (r.applicable()) sum += r.sumSom();
            }
        } catch (MsAuthException e) {
            throw e;                               // token/ruxsat — «o'qilmadi» emas, uzilish (chaqiruvchi hal qiladi)
        } catch (RuntimeException e) {
            throw new ReturnReadException(e);      // kalit yangilanmaydi — keyingi safar qayta uriniladi
        }
        s.setReturnSum(sum);
        s.setReturnsN(n);
        s.setReturnsKey(key);
        return true;
    }

    /** Qaytarishlar kaliti: saralangan, vergul bilan qo'shilgan id'lar SHA-256 (kichik hex, 64 belgi); bo'sh — "". */
    static String key(List<String> returnIds) {
        List<String> ids = new ArrayList<>(returnIds == null ? List.<String>of() : returnIds);
        if (ids.isEmpty()) return "";
        ids.sort(null);
        try {
            byte[] h = MessageDigest.getInstance("SHA-256").digest(String.join(",", ids).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(h);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);   // har JVM'da bor
        }
    }
}
