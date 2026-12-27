package uz.kassa.domain;

import jakarta.persistence.*;
import lombok.*;
import java.time.Instant;
import java.time.LocalDate;

/**
 * 📒 Adesk ↔ MoySklad bog'lanishi (V46, docs/ADESK.md §3): MoySklad kaliti ↔ Adesk id.
 * Bitta (kind, msKey) — bitta qator; hash o'zgarmasa qayta yuborilmaydi.
 */
@Entity @Table(name = "adesk_link")
@Getter @Setter @NoArgsConstructor @AllArgsConstructor @Builder
public class AdeskLink {

    public static final String ORG = "ORG", ACCOUNT = "ACCOUNT", CATEGORY = "CATEGORY", CONTRACTOR = "CONTRACTOR",
            EMPLOYEE = "EMPLOYEE", ORGC = "ORGC", PRODUCT = "PRODUCT", MONEY = "MONEY", COMMIT = "COMMIT",
            /** Adesk → MoySklad yozilmagan operatsiya (kalit «ad:<Adesk id>») — ⚠️ Xatolar ro'yxatida sababi bilan ko'rinadi. */
            ADESK = "ADESK",
            /** B4: MoySklad qoldig'idagi farq (korrektirovka) ↔ Adesk «Корректировка остатков» operatsiyasi (kalit «msadj:&lt;hisob&gt;:&lt;sana&gt;»). */
            ADJUST = "ADJUST",
            /** 2026-12-25: boshlang'ich qarz («open:&lt;kontragent&gt;») va корректировка взаиморасчетов («adj:&lt;hujjat&gt;») ↔ Adesk majburiyati. */
            DEBT = "DEBT",
            /** 2026-12-26: xizmat priyomkasi (MoySklad id) ↔ Adesk «Списать в себестоимость» yozuvi. */
            SVCCOST = "SVCCOST",
            /** 2026-12-26: xarajat to'lovining tuzatishdan oldingi holati (kalit — MoySklad hujjati, adCat — eski statya). */
            PAYFIX = "PAYFIX",
            /** 2026-12-26: списание («loss:»), оприходование («enter:») va uning qarzini yopuvchi yozuv («back:»), ➖ «minus:», ↩️ «retin:»/«retout:» + MoySklad id. */
            STOCK = "STOCK",
            /** 2026-12-26: MoySklad tovar id ↔ boshlang'ich partiyasi tuzatilgan Adesk tovari (msCat — avvalgi «son|narx»). */
            BATCH = "BATCH",
            /** 2026-12-27 «🟰 Tenglik»: «enter:»/«adj:» + MoySklad id, «round:<oy>» ↔ Adesk xarajat yozuvi; «ret:»/«cat:» — aytilgan ogohlantirish. */
            LEVEL = "LEVEL";
    public static final String OK = "OK", ERROR = "ERROR", DELETED = "DELETED", SKIP = "SKIP";
    public static final String FROM_MS = "MS", FROM_AD = "AD";

    @Id @GeneratedValue(strategy = GenerationType.IDENTITY) private Long id;
    @Column(nullable = false, length = 16) private String kind;
    @Column(name = "ms_key", nullable = false, length = 160) private String msKey;
    @Column(name = "adesk_id") private Long adeskId;
    @Column(length = 300) private String name;
    @Column(length = 64) private String hash;
    @Column(name = "ms_type", length = 24) private String msType;
    @Column(name = "doc_date") private LocalDate docDate;
    @Column(name = "sum_tiyin") private Long sumTiyin;
    @Column(name = "account_key", length = 100) private String accountKey;
    @Builder.Default @Column(nullable = false, length = 12) private String status = OK;
    @Column(columnDefinition = "text") private String error;
    @Builder.Default @Column(nullable = false, length = 4) private String origin = FROM_MS;
    /** B5 (V48): pul hujjatining oxirgi ko'rilgan MoySklad statyasi (expenseItem id) — o'zgarsa faqat hisobotda ko'rsatiladi. */
    @Column(name = "ms_cat", length = 64) private String msCat;
    /** B5 (V48): yaratishda (yoki bog'lashda) Adesk operatsiyasiga qo'yilgan statya — Adesk'da qo'lda o'zgartirilganini sanash uchun. */
    @Column(name = "ad_cat") private Long adCat;
    @Builder.Default @Column(name = "updated_at", nullable = false) private Instant updatedAt = Instant.now();

    public boolean ok() { return OK.equals(status) && adeskId != null; }
}
