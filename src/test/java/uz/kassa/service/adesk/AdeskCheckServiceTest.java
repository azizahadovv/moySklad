package uz.kassa.service.adesk;

import org.junit.jupiter.api.Test;
import uz.kassa.domain.AdeskLink;
import uz.kassa.service.adesk.AdeskClient.AdTx;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/** 📒 Solishtirish: ДДС qatorlari ikki tomonda bitta nom bilan yig'ilishi. */
class AdeskCheckServiceTest {

    static AdeskLink cat(String key, long adeskId, String status) {
        return AdeskLink.builder().kind(AdeskLink.CATEGORY).msKey(key).adeskId(adeskId).status(status).build();
    }

    static AdTx tx(long id, int type, Long categoryId, String categoryName, boolean transfer) {
        return new AdTx(id, type, new BigDecimal("100.00"), LocalDate.of(2026, 11, 7), 501L, categoryId, null, "",
                transfer, false, "", categoryName, "", null, "acc");
    }

    /**
     * 2026-11-05 dan: Adesk'da «Выручка» statyasi «Поступление от покупателей» deb qayta nomlangan. Bot pulni o'sha id'ga yozishda
     * davom etgan, lekin solishtirish MoySklad tomonini sozlama nomi, Adesk tomonini joriy nom bilan yig'gan — ikki qator bo'lib,
     * har kuni tushumga teng «farq» (8,35 → 8,99 mlrd) ko'rsatgan. Bot bog'lagan statya bot nomi bilan sanaladi.
     */
    @Test
    void renamedAdeskCategoryIsCountedOnTheSameRowAsMoySklad() {
        Map<Long, List<String>> bot = AdeskCheckService.botCategoryNames(List.of(
                cat("in:Выручка", 11, AdeskLink.OK),
                cat("out:Аренда", 21, AdeskLink.OK),
                cat("in:Eski", 99, AdeskLink.DELETED)));
        assertEquals(Map.of(11L, List.of("Выручка"), 21L, List.of("Аренда")), bot, "faqat amaldagi bog'lanishlar");

        Set<String> msIn = Set.of("Выручка", "Перемещение"), msOut = Set.of("Аренда", "Маркетинг");
        Map<Long, String> adName = Map.of(11L, "Поступление от покупателей", 21L, "Аренда офиса", 77L, "Маркетинг");
        assertEquals("Выручка", AdeskCheckService.adCatName(tx(1, 1, 11L, "Поступление от покупателей", false), bot, adName, "Перемещение", msIn));
        assertEquals("Аренда", AdeskCheckService.adCatName(tx(2, 2, 21L, "Аренда офиса", false), bot, adName, "Перемещение", msOut));
        assertEquals("Маркетинг", AdeskCheckService.adCatName(tx(3, 2, 77L, "Маркетинг", false), bot, adName, "Перемещение", msOut),
                "Adesk'da qo'lda ochilgan statya — Adesk nomi");
        assertEquals("Перемещение", AdeskCheckService.adCatName(tx(4, 1, null, "", true), bot, adName, "Перемещение", msIn));
        assertEquals("Статьясиз", AdeskCheckService.adCatName(tx(5, 2, null, "", false), bot, adName, "Перемещение", msOut));
        assertEquals("Связь", AdeskCheckService.adCatName(tx(6, 2, 55L, "Связь", false), bot, adName, "Перемещение", msOut),
                "ro'yxatda yo'q id — operatsiyadagi nom");
    }

    /** MoySklad'da statya qayta nomlansa bot bitta Adesk statyasiga ikki nom bilan bog'lanadi — MoySklad'dagi nom tanlanadi. */
    @Test
    void categoryLinkedUnderTwoNamesPicksTheOneMoySkladUses() {
        Map<Long, List<String>> bot = AdeskCheckService.botCategoryNames(List.of(
                cat("out:Коммунальные", 31, AdeskLink.OK),
                cat("out:Коммунальные (свет, вода, газ)", 31, AdeskLink.OK)));
        Map<Long, String> adName = Map.of(31L, "Коммунальные (свет, вода, газ)");
        assertEquals("Коммунальные (свет, вода, газ)", AdeskCheckService.adCatName(tx(1, 2, 31L, "", false), bot, adName, "Перемещение",
                Set.of("Коммунальные (свет, вода, газ)")), "Adesk nomi MoySklad'da bor — o'zgarmaydi");
        assertEquals("Коммунальные", AdeskCheckService.adCatName(tx(2, 2, 31L, "", false), bot, Map.of(31L, "Свет"), "Перемещение",
                Set.of("Коммунальные")));
    }

    static AdeskMsReader.MsMoneyDoc cashout(String expenseItem, String agentType) {
        return new AdeskMsReader.MsMoneyDoc("d1", "cashout", "02296", LocalDate.of(2026, 11, 7), LocalDate.of(2026, 11, 7).atTime(9, 0),
                139_000_00L, 139_000_00L, "", 1, "org-1", "org-1:CASH", "cp-1", agentType, expenseItem, "", "", true);
    }

    /** B5: MoySklad tomoni — MoySklad ДДС'idagi statya; firma bo'lmagan oluvchiga «Перемещение» ham «Перемещение» (avval «Прочие расходы»). */
    @Test
    void moySkladSideUsesItsOwnStatya() {
        Map<String, String> exp = Map.of("ei-tr", "Перемещение", "ei-zp", "Зарплата", "ei-bo", "");
        assertEquals("Перемещение", AdeskCheckService.msCatName(cashout("ei-tr", "counterparty"), exp));
        assertEquals("Зарплата", AdeskCheckService.msCatName(cashout("ei-zp", "employee"), exp));
        assertEquals("Прочие расходы", AdeskCheckService.msCatName(cashout("yoq", "counterparty"), exp));
        assertEquals("Прочие расходы", AdeskCheckService.msCatName(cashout("ei-bo", "counterparty"), exp));
    }

    static AdeskLink money(long adeskId, String msCat, Long adCat, String origin) {
        return AdeskLink.builder().kind(AdeskLink.MONEY).msKey("d" + adeskId).adeskId(adeskId).status(AdeskLink.OK)
                .msCat(msCat).adCat(adCat).origin(origin).build();
    }

    /**
     * 2026-11-29 user (B5.3): statyalar solishtiruvida bog'langan Adesk operatsiyasi bog'lanishdagi ms_cat (MoySklad statyasi) bo'yicha
     * sanaladi — Adesk'da qo'lda o'zgartirilgan statya farq bo'lib chiqmaydi.
     */
    @Test
    void linkedExpenseIsGroupedByMoySkladStatya() {
        Map<String, String> exp = Map.of("ei-zp", "Зарплата", "ei-tr", "Перемещение");
        assertEquals("Зарплата", AdeskCheckService.linkedCatName(tx(1, 2, 55L, "Ойлик", false), money(1, "ei-zp", 21L, AdeskLink.FROM_MS), exp));
        assertEquals("Перемещение", AdeskCheckService.linkedCatName(tx(2, 2, 23L, "Прочие расходы", false), money(2, "ei-tr", 23L, AdeskLink.FROM_MS), exp),
                "firma bo'lmagan oluvchi — Adesk'da «Прочие расходы», MS ДДС'ida «Перемещение»");
        assertEquals("Прочие расходы", AdeskCheckService.linkedCatName(tx(3, 2, 23L, "", false), money(3, "", null, AdeskLink.FROM_MS), exp));
        assertNull(AdeskCheckService.linkedCatName(tx(4, 2, 55L, "Ойлик", false), null, exp), "bog'lanmagan — Adesk statyasi bo'yicha");
        assertNull(AdeskCheckService.linkedCatName(tx(5, 2, 55L, "Ойлик", false), money(5, null, null, AdeskLink.FROM_MS), exp), "ms_cat hali yo'q");
        assertNull(AdeskCheckService.linkedCatName(tx(6, 1, 11L, "Выручка", false), money(6, null, null, AdeskLink.FROM_MS), exp), "kirim");
        assertNull(AdeskCheckService.linkedCatName(tx(7, 2, null, "", true), money(7, "ei-tr", null, AdeskLink.FROM_MS), exp), "Adesk perevodi");
    }

    /** Kirimda ms_cat yo'q — bog'langan MoySklad hujjatining turi bo'yicha (Выручка yoki Перемещение). */
    @Test
    void linkedIncomeIsGroupedByMoySkladDocument() {
        AdeskMsReader.MsMoneyDoc sale = new AdeskMsReader.MsMoneyDoc("d1", "cashin", "07318", LocalDate.of(2026, 11, 7), LocalDate.of(2026, 11, 7).atTime(9, 0),
                100_00L, 100_00L, "", 1, "org-1", "org-1:CASH", "cp-1", "counterparty", "", "", "", true);
        assertEquals("Выручка", AdeskCheckService.linkedInName(tx(1, 1, 88L, "Возврат займа", false), money(1, null, 11L, AdeskLink.FROM_MS), sale,
                "Выручка", "Перемещение"));
        assertNull(AdeskCheckService.linkedInName(tx(1, 1, 88L, "Возврат займа", false), money(1, null, 11L, AdeskLink.FROM_MS), null,
                "Выручка", "Перемещение"), "MoySklad hujjati suratda yo'q — Adesk statyasi bo'yicha");
        assertNull(AdeskCheckService.linkedInName(tx(1, 1, 88L, "Возврат займа", false), money(1, null, 11L, AdeskLink.FROM_AD), sale,
                "Выручка", "Перемещение"), "Adesk'da kiritilgan — Adesk statyasi bo'yicha");
    }

    /** Faqat ma'lumot: Adesk'da statyasi bot yuborganidan boshqa bo'lgan bog'langan operatsiyalar soni. */
    @Test
    void operationsWithCategoryChangedInAdeskAreCounted() {
        Map<Long, AdeskLink> links = new HashMap<>();
        links.put(1L, money(1, "ei-zp", 21L, AdeskLink.FROM_MS));   // o'zgartirilgan (55)
        links.put(2L, money(2, "ei-zp", 21L, AdeskLink.FROM_MS));   // o'zgarmagan
        links.put(3L, money(3, "ei-zp", null, AdeskLink.FROM_MS));  // yuborilgani noma'lum — sanalmaydi
        links.put(4L, AdeskLink.builder().kind(AdeskLink.MONEY).msKey("d4").adeskId(4L).status(AdeskLink.DELETED).adCat(21L).build());
        List<AdTx> txs = List.of(tx(1, 2, 55L, "Ойлик", false), tx(2, 2, 21L, "Зарплата", false), tx(3, 2, 55L, "Ойлик", false),
                tx(4, 2, 55L, "Ойлик", false), tx(9, 2, 55L, "Ойлик", false));
        assertEquals(1, AdeskCheckService.adeskCatChanged(txs, links));
    }

    /** B5: Adesk egasi «🏷 Statyalar jadvali» da boshqa statya tanlasa — o'sha statyadagi operatsiyalar MoySklad nomi qatorida sanaladi. */
    @Test
    void tableChoiceIsCountedUnderMoySkladName() {
        Map<Long, List<String>> bot = AdeskCheckService.withTable(AdeskCheckService.botCategoryNames(List.of(cat("out:Зарплата", 21, AdeskLink.OK))),
                List.of(uz.kassa.domain.AdeskCatMap.builder().msExpenseItemId("ei-zp").msName("Зарплата").adeskCategoryId(99L).build()));
        Map<Long, String> adName = Map.of(21L, "Зарплата", 99L, "Ойлик (офис)");
        assertEquals("Зарплата", AdeskCheckService.adCatName(tx(1, 2, 99L, "Ойлик (офис)", false), bot, adName, "Перемещение", Set.of("Зарплата")));
        assertEquals("Зарплата", AdeskCheckService.adCatName(tx(2, 2, 21L, "Зарплата", false), bot, adName, "Перемещение", Set.of("Зарплата")),
                "jadval o'zgarishidan oldin yaratilganlari ham shu qatorda");
    }
}
