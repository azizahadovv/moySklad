package uz.kassa.service.adesk;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import uz.kassa.domain.AdeskCatMap;
import uz.kassa.repo.AdeskCatMapRepo;
import uz.kassa.service.adesk.AdeskClient.AdCategory;

import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/** B5: «🏷 Statyalar jadvali» — MoySklad statyasi → Adesk statyasi; Adesk egasi tanlaydi, faqat faol chiqim statyalari. */
class AdeskCatTableServiceTest {

    AdeskCatMapRepo repo;
    AdeskClient ad;
    AdeskCatTableService svc;
    Map<String, AdeskCatMap> table;

    @BeforeEach
    void setUp() {
        repo = mock(AdeskCatMapRepo.class);
        ad = mock(AdeskClient.class);
        table = new LinkedHashMap<>();
        table.put("ei-zp", AdeskCatMap.builder().msExpenseItemId("ei-zp").msName("Зарплата").adeskCategoryId(21L).build());
        table.put("ei-ar", AdeskCatMap.builder().msExpenseItemId("ei-ar").msName("Аренда").adeskCategoryId(77L).build());
        when(repo.findAll()).thenAnswer(inv -> new ArrayList<>(table.values()));
        when(repo.findById(any())).thenAnswer(inv -> Optional.ofNullable(table.get((String) inv.getArgument(0))));
        when(repo.save(any())).thenAnswer(inv -> { AdeskCatMap m = inv.getArgument(0); table.put(m.getMsExpenseItemId(), m); return m; });
        when(ad.categories()).thenReturn(List.of(
                new AdCategory(21L, "Зарплата", 2, false, false),
                new AdCategory(99L, "Ойлик (офис)", 2, false, false),
                new AdCategory(98L, "Эски", 2, false, true),        // arxivda
                new AdCategory(22L, "Перемещение", 2, true, false),  // faqat o'z hisoblar orasidagi o'tkazma (user, 2026-11-29)
                new AdCategory(11L, "Выручка", 1, false, false)));   // kirim
        svc = new AdeskCatTableService(repo, ad);
    }

    @Test
    void rowsShowAdeskNamesSortedByMoySkladName() {
        List<AdeskCatTableService.Row> rows = svc.rows();
        assertEquals(List.of("Аренда", "Зарплата"), rows.stream().map(AdeskCatTableService.Row::msName).toList());
        assertEquals("Зарплата", rows.get(1).adeskName());
        assertNull(rows.get(0).adeskName(), "77 Adesk'da yo'q — nom yo'q (ekranda ⚠️)");
    }

    @Test
    void choicesAreActiveOutcomeCategoriesOnly() {
        assertEquals(List.of(21L, 99L), svc.choices().stream().map(AdCategory::id).toList());
    }

    @Test
    void ownerChoiceIsSaved() {
        AdeskCatTableService.Row r = svc.set("ei-zp", 99L);
        assertEquals(99L, table.get("ei-zp").getAdeskCategoryId());
        assertEquals("Зарплата", table.get("ei-zp").getMsName());
        assertEquals("Ойлик (офис)", r.adeskName());
    }

    @Test
    void archivedIncomeOrUnknownCategoryIsRejected() {
        for (long bad : new long[]{98L, 11L, 22L, 12345L})
            assertThrows(IllegalArgumentException.class, () -> svc.set("ei-zp", bad), "statya " + bad);
        assertThrows(IllegalArgumentException.class, () -> svc.set("yoq", 99L));
        assertEquals(21L, table.get("ei-zp").getAdeskCategoryId());
        verify(repo, never()).save(any());
    }
}
