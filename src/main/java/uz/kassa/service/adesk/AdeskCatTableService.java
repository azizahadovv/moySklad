package uz.kassa.service.adesk;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import uz.kassa.domain.AdeskCatMap;
import uz.kassa.repo.AdeskCatMapRepo;
import uz.kassa.service.adesk.AdeskClient.AdCategory;

import java.time.Instant;
import java.util.*;

/**
 * B5: «🏷 Statyalar jadvali» (adesk_cat_map, V48). MoySklad «Статья расходов» → Adesk statyasi. Jadvalni sinxron nom bo'yicha
 * to'ldiradi; keyin Adesk egasi shu yerda o'zgartiradi. Statya faqat YANGI operatsiya yaratilganda ishlatiladi — mavjudlari o'zgarmaydi.
 */
@Service
@RequiredArgsConstructor
public class AdeskCatTableService {

    private final AdeskCatMapRepo repo;
    private final AdeskClient ad;

    /** adeskName — null: statya Adesk'da yo'q (o'chirilgan) yoki arxivda. */
    public record Row(String msId, String msName, Long adeskId, String adeskName) {}

    public List<Row> rows() {
        Map<Long, String> names = new HashMap<>();
        for (AdCategory c : choices()) names.put(c.id(), c.name());
        return repo.findAll().stream()
                .map(m -> new Row(m.getMsExpenseItemId(), m.getMsName(), m.getAdeskCategoryId(), names.get(m.getAdeskCategoryId())))
                .sorted(Comparator.comparing((Row r) -> r.msName() == null ? "" : r.msName(), String.CASE_INSENSITIVE_ORDER))
                .toList();
    }

    /**
     * Tanlash mumkin bo'lgan statyalar: Adesk'dagi faol (arxivda emas) chiqim statyalari, nom bo'yicha. Adesk «Перемещение»
     * (ownerTransfer) — faqat o'z hisoblar orasidagi o'tkazma uchun (2026-11-29 user), ro'yxatda yo'q.
     */
    public List<AdCategory> choices() {
        return ad.categories().stream()
                .filter(c -> c.type() == 2 && !c.archived() && !c.ownerTransfer())
                .sorted(Comparator.comparing(AdCategory::name, String.CASE_INSENSITIVE_ORDER))
                .toList();
    }

    public Row set(String msId, long adeskCategoryId) {
        AdeskCatMap m = repo.findById(msId).orElseThrow(() -> new IllegalArgumentException("jadvalda bunday MoySklad statyasi yo'q"));
        AdCategory c = choices().stream().filter(x -> x.id() == adeskCategoryId).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Adesk'da bunday faol chiqim statyasi yo'q"));
        m.setAdeskCategoryId(c.id());
        m.setUpdatedAt(Instant.now());
        repo.save(m);
        return new Row(m.getMsExpenseItemId(), m.getMsName(), c.id(), c.name());
    }
}
