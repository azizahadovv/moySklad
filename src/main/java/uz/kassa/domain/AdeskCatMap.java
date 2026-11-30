package uz.kassa.domain;

import jakarta.persistence.*;
import lombok.*;

import java.time.Instant;

/**
 * 📒 B5 (V48): MoySklad «Статья расходов» → Adesk statyasi. Kalit — MoySklad id (nomi o'zgarsa ham bog'lanish saqlanadi).
 * Birinchi to'ldirish nom bo'yicha; keyin Adesk egasi «🏷 Statyalar jadvali» da o'zgartiradi.
 */
@Entity @Table(name = "adesk_cat_map")
@Getter @Setter @NoArgsConstructor @AllArgsConstructor @Builder
public class AdeskCatMap {
    @Id @Column(name = "ms_expense_item_id", length = 64) private String msExpenseItemId;
    @Column(name = "ms_name", length = 300) private String msName;
    @Column(name = "adesk_category_id") private Long adeskCategoryId;
    @Builder.Default @Column(name = "updated_at", nullable = false) private Instant updatedAt = Instant.now();
}
