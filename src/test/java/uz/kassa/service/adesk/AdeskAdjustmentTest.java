package uz.kassa.service.adesk;

import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import uz.kassa.domain.AdeskLink;
import uz.kassa.repo.AdeskLinkRepo;
import uz.kassa.service.adesk.AdeskClient.*;
import uz.kassa.service.adesk.AdeskMsReader.*;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * B4 (E2): MoySklad korrektirovkalari Adesk'ka o'tmaydi va boshlang'ich qoldiqqa «singib» ketardi (31.10 №00009, 54 580 521 —
 * «Касса · 001 NSB» 01.09 qoldig'i Adesk'da 264 479, MoySklad'da 54 845 000). Endi boshlang'ich qoldiq muzlatiladi va har to'liq
 * sinxronda farq «Корректировка остатков» operatsiyasi bilan yoziladi (bir marta).
 */
class AdeskAdjustmentTest {

    static final String ORG = "org-1", CASH = ORG + ":CASH";
    static final LocalDate START = LocalDate.of(2026, 9, 1), TODAY = LocalDate.of(2026, 11, 29);
    static final long OPENING = 54_845_000_00L, CORR = -54_580_521_00L, DOCS = 1_000_000_00L;

    AdeskConfig cfg;
    AdeskClient ad;
    AdeskMsReader msr;
    AdeskLinkRepo repo;
    AdeskReverseService reverse;
    AdeskSyncService svc;
    Map<String, AdeskLink> db;
    List<ObjectNode> sent;

    @BeforeEach
    void setUp() {
        cfg = mock(AdeskConfig.class);
        ad = mock(AdeskClient.class);
        msr = mock(AdeskMsReader.class);
        repo = mock(AdeskLinkRepo.class);
        reverse = mock(AdeskReverseService.class);
        when(cfg.start()).thenReturn(START);
        when(cfg.effectiveEnd()).thenReturn(TODAY);
        when(cfg.today()).thenReturn(TODAY);
        when(cfg.openingDate()).thenReturn(START.minusDays(1));
        when(cfg.catIncome()).thenReturn("Выручка");
        when(cfg.catTransfer()).thenReturn("Перемещение");
        when(cfg.catAdjust()).thenReturn("Корректировка остатков");
        when(cfg.currency()).thenReturn("UZS");
        when(cfg.openingFrozen()).thenReturn(true);
        when(cfg.get(anyString())).thenReturn(Optional.empty());
        when(cfg.get(AdeskConfig.KNOWN_ADJ)).thenReturn(Optional.of(CASH + "|2026-10-31|00009|" + CORR));
        db = new LinkedHashMap<>();
        db.put(CASH, AdeskLink.builder().kind(AdeskLink.ACCOUNT).msKey(CASH).adeskId(501L).hash(String.valueOf(OPENING))
                .status(AdeskLink.OK).name("Касса · 001 NSB").updatedAt(Instant.now().minusSeconds(3600)).build());
        when(repo.save(any())).thenAnswer(inv -> { AdeskLink l = inv.getArgument(0); db.put(l.getKind() + "/" + l.getMsKey(), l); return l; });
        when(repo.findByKind(anyString())).thenAnswer(inv -> db.values().stream().filter(l -> l.getKind().equals(inv.getArgument(0))).toList());
        sent = new ArrayList<>();
        when(ad.createTransactions(anyList())).thenAnswer(inv -> {
            List<ObjectNode> l = inv.getArgument(0);
            sent.addAll(l);
            Map<String, Long> ids = new LinkedHashMap<>();
            for (ObjectNode n : l) ids.put(n.path("importedId").asText(), 9100L + sent.size());
            return ids;
        });
        when(ad.transactions(any(), any())).thenReturn(List.of());
        svc = new AdeskSyncService(cfg, ad, msr, repo, reverse);
    }

    AdeskRun fullRun(long balance) {
        AdeskRun r = new AdeskRun(true, LocalDateTime.of(2026, 11, 29, 21, 0), new AtomicBoolean(false));
        r.orgs = List.of(new MsOrg(ORG, "001 NSB New Star Bukhara МЧЖ", "", "", "001 NSB"));
        r.expenseItems = Map.of();
        r.account.put(CASH, 501L);
        r.catIn.put("Корректировка остатков", 31L);
        r.catOut.put("Корректировка остатков", 32L);
        r.balances = new HashMap<>(Map.of(CASH, balance));
        r.allMoney = List.of(new MsMoneyDoc("d1", "cashin", "01300", LocalDate.of(2026, 10, 1), LocalDateTime.of(2026, 10, 1, 10, 0),
                DOCS, DOCS, "", 1, ORG, CASH, ORG, "organization", "", "", "", true));
        r.snapshotStable = true;
        return r;
    }

    @Test
    void knownCorrectionIsWrittenOnceWithItsDateAndNumber() {
        AdeskRun r = fullRun(OPENING + DOCS + CORR);
        svc.adjustments(r);
        assertEquals(1, sent.size());
        ObjectNode n = sent.get(0);
        assertEquals("msadj:" + CASH + ":2026-10-31", n.path("importedId").asText());
        assertEquals("outcome", n.path("type").asText());
        assertEquals("54580521.00", n.path("amount").asText());
        assertEquals("2026-10-31", n.path("date").asText());
        assertEquals(501L, n.path("bankAccountId").asLong());
        assertEquals(32L, n.path("categoryId").asLong());
        assertFalse(n.path("isCommitment").asBoolean(true));
        assertTrue(n.path("contractorId").isNull());
        assertTrue(n.path("description").asText().contains("№00009"), n.path("description").asText());
        AdeskLink l = db.get(AdeskLink.ADJUST + "/msadj:" + CASH + ":2026-10-31");
        assertNotNull(l);
        assertEquals(CORR, l.getSumTiyin());
        assertEquals(1, r.get("adj.created"));

        // ikkinchi yurish: yozilgan operatsiya Adesk'da turibdi (o'zgarmagan) — delta 0, tiklash ham kerak emas
        when(ad.transaction(anyLong())).thenAnswer(inv -> Optional.of(new AdTx(inv.getArgument(0), 2, new BigDecimal("54580521.00"),
                LocalDate.of(2026, 10, 31), 501L, 32L, null, n.path("description").asText(), false, false, "", "Корректировка остатков", "", null, "Касса", null)));
        sent.clear();
        svc.adjustments(fullRun(OPENING + DOCS + CORR));
        assertTrue(sent.isEmpty(), "korrektirovka bir marta yoziladi");
        verify(ad, never()).updateTransactions(anyList());
    }

    @Test
    void unknownDifferenceIsDatedOnDetectionDay() {
        when(cfg.get(AdeskConfig.KNOWN_ADJ)).thenReturn(Optional.empty());
        svc.adjustments(fullRun(OPENING + DOCS + 100_000_00L));
        assertEquals(1, sent.size());
        assertEquals("income", sent.get(0).path("type").asText());
        assertEquals(TODAY.toString(), sent.get(0).path("date").asText());
        assertEquals("msadj:" + CASH + ":" + TODAY, sent.get(0).path("importedId").asText());
        assertEquals(31L, sent.get(0).path("categoryId").asLong());
    }

    @Test
    void nothingIsWrittenWhileNotFrozen() {
        when(cfg.openingFrozen()).thenReturn(false);
        svc.adjustments(fullRun(OPENING + DOCS + CORR));
        assertTrue(sent.isEmpty());
    }

    @Test
    void movingMoneyPostponesCorrection() {
        AdeskRun r = fullRun(OPENING + DOCS + CORR);
        r.snapshotStable = false;   // qoldiq o'qish davomida o'zgardi — soxta ±X yozilmasin
        svc.adjustments(r);
        assertTrue(sent.isEmpty());
    }

    @Test
    void frozenOpeningReplacesRecomputedOne() {
        MsAccount cash = new MsAccount(CASH, ORG, null, "Касса", "", "", true, false);
        when(msr.accounts(any())).thenReturn(List.of(cash));
        when(ad.bankAccounts()).thenReturn(List.of(new AdAccount(501L, "Касса · 001 NSB", "Cash", 77L, BigDecimal.ZERO,
                new BigDecimal("264479.00"), START.minusDays(1), "open", "UZS")));
        AdeskRun r = fullRun(OPENING + DOCS + CORR);   // qayta hisoblansa 264 479 chiqardi
        r.orgLe.put(ORG, 77L);
        svc.accounts(r);
        verify(ad).updateBankAccount(eq(501L), anyString(), eq(77L), anyInt(), eq(new BigDecimal("54845000.00")), eq(START.minusDays(1)));
    }

    /** 🔓 Muzlatish bekor qilinsa: yozilgan korrektirovka Adesk'da qoladi — qayta hisoblangan boshlang'ich qoldiq uni ayiradi (ikki marta sanalmasin). */
    @Test
    void unfrozenRecalculationDoesNotDoubleCountWrittenCorrections() {
        when(cfg.openingFrozen()).thenReturn(false);
        db.put(AdeskLink.ADJUST + "/k", AdeskLink.builder().kind(AdeskLink.ADJUST).msKey("msadj:" + CASH + ":2026-10-31").adeskId(9101L)
                .status(AdeskLink.OK).accountKey(CASH).sumTiyin(CORR).docDate(LocalDate.of(2026, 10, 31)).build());
        MsAccount cash = new MsAccount(CASH, ORG, null, "Касса", "", "", true, false);
        when(msr.accounts(any())).thenReturn(List.of(cash));
        when(ad.bankAccounts()).thenReturn(List.of(new AdAccount(501L, "Касса · 001 NSB", "Cash", 77L, BigDecimal.ZERO,
                new BigDecimal("54845000.00"), START.minusDays(1), "open", "UZS")));
        AdeskRun r = fullRun(OPENING + DOCS + CORR);
        r.orgLe.put(ORG, 77L);
        svc.accounts(r);
        verify(ad, never()).updateBankAccount(anyLong(), anyString(), anyLong(), anyInt(), any(), any());   // 54 845 000 to'g'ri — tegilmaydi
    }

    /** Ma'lum korrektirovka farqqa mos kelmasa (minus unutilgan) — yozilmaydi, farq oddiy korrektirovka bo'lib yoziladi. */
    @Test
    void knownCorrectionWithWrongSignIsNotApplied() {
        when(cfg.get(AdeskConfig.KNOWN_ADJ)).thenReturn(Optional.of(CASH + "|2026-10-31|00009|" + (-CORR)));   // + bilan kiritilgan
        AdeskRun r = fullRun(OPENING + DOCS + CORR);
        svc.adjustments(r);
        assertEquals(1, sent.size(), "faqat haqiqiy farq — bitta operatsiya");
        assertEquals("54580521.00", sent.get(0).path("amount").asText());
        assertEquals("outcome", sent.get(0).path("type").asText());
        assertEquals(TODAY.toString(), sent.get(0).path("date").asText());
        assertTrue(r.notes.stream().anyMatch(n -> n.contains("00009")), r.notes.toString());
    }

    /** Kichik farq (1 tiyin) bo'lsa katta ma'lum korrektirovka yozilmaydi (−54,58 mln va +54,58 mln juftligi bo'lmasin). */
    @Test
    void knownCorrectionLargerThanDifferenceIsNotApplied() {
        svc.adjustments(fullRun(OPENING + DOCS - 1));   // ma'lum −54 580 521 hali yozilmagan, lekin farq atigi −0,01
        assertEquals(1, sent.size());
        assertEquals("0.01", sent.get(0).path("amount").asText());
    }

    /** Javob yo'qolgan (yaratilgan, lekin bot bilmaydi): ertasi kuni yangi kalit bilan takror yozilmaydi — o'sha yozuv topilib bog'lanadi. */
    @Test
    void lostCreateResponseIsResolvedNotDuplicated() {
        List<AdTx> inAdesk = new ArrayList<>();
        when(ad.transactions(any(), any())).thenAnswer(inv -> new ArrayList<>(inAdesk));
        when(ad.createTransactions(anyList())).thenAnswer(inv -> {
            ObjectNode n = ((List<ObjectNode>) inv.getArgument(0)).get(0);
            sent.add(n);
            inAdesk.add(new AdTx(9200L, 2, new BigDecimal(n.path("amount").asText()), LocalDate.parse(n.path("date").asText()), 501L, 32L, null,
                    n.path("description").asText(), false, false, "", "Корректировка остатков", "", null, "Касса", null));   // v1 importedId bermaydi
            throw new AdeskHttp.AdeskException(0, 0, "tarmoq xatosi: request timed out", false);
        });
        svc.adjustments(fullRun(OPENING + DOCS + CORR));
        assertEquals(1, sent.size());
        AdeskLink pending = db.get(AdeskLink.ADJUST + "/msadj:" + CASH + ":2026-10-31");
        assertNotNull(pending, "yozilmagan korrektirovka eslab qolinadi");
        assertEquals(AdeskLink.ERROR, pending.getStatus());

        svc.adjustments(fullRun(OPENING + DOCS + CORR));   // keyingi kun
        assertEquals(1, sent.size(), "qayta yaratilmadi");
        AdeskLink l = db.get(AdeskLink.ADJUST + "/msadj:" + CASH + ":2026-10-31");
        assertEquals(AdeskLink.OK, l.getStatus());
        assertEquals(9200L, l.getAdeskId());
    }

    /* ---- 2026-11-29 user qo'shimchalari ---- */

    /** Har yangi korrektirovka SuperAdmin'ga aytiladi: hisob, sana, summa; raqamsiz — «sababi noma'lum». */
    @Test
    void newCorrectionsAreCollectedForAnnouncement() {
        when(cfg.get(AdeskConfig.KNOWN_ADJ)).thenReturn(Optional.empty());
        AdeskRun r = fullRun(OPENING + DOCS - 250_000_00L);
        svc.adjustments(r);
        assertEquals(1, r.adjustmentsWritten.size());
        String t = AdeskRunner.adjustmentText(r.adjustmentsWritten);
        assertTrue(t.contains("Касса · 001 NSB") && t.contains("29.11.2026") && t.contains("250 000"), t);
        assertTrue(t.contains("sababi noma'lum") && t.contains("01.09 dan oldingi hujjat"), t);
    }

    @Test
    void knownCorrectionAnnouncementNamesTheDocument() {
        AdeskRun r = fullRun(OPENING + DOCS + CORR);
        svc.adjustments(r);
        String t = AdeskRunner.adjustmentText(r.adjustmentsWritten);
        assertTrue(t.contains("№00009") && t.contains("31.10.2026"), t);
        assertFalse(t.contains("sababi noma'lum"), t);
    }

    static AdeskLink writtenAdj() {
        return AdeskLink.builder().kind(AdeskLink.ADJUST).msKey("msadj:" + CASH + ":2026-10-31").adeskId(9100L).status(AdeskLink.OK)
                .accountKey(CASH).sumTiyin(CORR).docDate(LocalDate.of(2026, 10, 31)).hash("00009").name("Корректировка №00009")
                .updatedAt(Instant.now().minusSeconds(3600)).build();
    }

    /** Adesk'da o'chirilgan korrektirovka to'liq sinxronda qayta yaratiladi (boshqa MS yozuvlari kabi). */
    @Test
    void correctionDeletedInAdeskIsRecreated() {
        db.put(AdeskLink.ADJUST + "/msadj:" + CASH + ":2026-10-31", writtenAdj());
        when(ad.transaction(9100L)).thenReturn(Optional.empty());
        AdeskRun r = fullRun(OPENING + DOCS + CORR);
        svc.adjustments(r);
        assertEquals(1, sent.size());
        assertEquals("msadj:" + CASH + ":2026-10-31", sent.get(0).path("importedId").asText());
        assertEquals("54580521.00", sent.get(0).path("amount").asText());
        assertEquals("2026-10-31", sent.get(0).path("date").asText());
        assertNotEquals(9100L, db.get(AdeskLink.ADJUST + "/msadj:" + CASH + ":2026-10-31").getAdeskId());
        assertTrue(r.adjustmentsWritten.isEmpty(), "tiklash — yangi korrektirovka emas");
    }

    /** Adesk'da summasi o'zgartirilgan korrektirovka asl holiga qaytariladi. */
    @Test
    void correctionEditedInAdeskIsRestored() {
        db.put(AdeskLink.ADJUST + "/msadj:" + CASH + ":2026-10-31", writtenAdj());
        when(ad.transactions(any(), any())).thenReturn(List.of(new AdTx(9100L, 2, new BigDecimal("50000000.00"), LocalDate.of(2026, 10, 31),
                501L, 32L, null, "", false, false, "", "Корректировка остатков", "", null, "Касса", null)));
        svc.adjustments(fullRun(OPENING + DOCS + CORR));
        verify(ad).updateTransactions(argThat(l -> l.size() == 1 && l.get(0).path("id").asLong() == 9100L
                && "54580521.00".equals(l.get(0).path("amount").asText()) && "2026-10-31".equals(l.get(0).path("date").asText())));
        assertTrue(sent.isEmpty());
    }

    /* ---------- 2026-12-03 (1-band): MoySklad API'da korrektirovka hujjati yo'q — o'zgarishi 🧊 ro'yxati orqali Adesk yozuviga yetadi ---------- */

    void adeskHasWrittenCorrection() {
        db.put(AdeskLink.ADJUST + "/msadj:" + CASH + ":2026-10-31", writtenAdj());
        when(ad.transactions(any(), any())).thenReturn(List.of(new AdTx(9100L, 2, new BigDecimal("54580521.00"), LocalDate.of(2026, 10, 31),
                501L, 32L, null, "MS Корректировка остатков №00009 · 31.10.2026", false, false, "", "Корректировка остатков", "", null, "Касса", null)));
    }

    /** MoySklad'da summasi o'zgargan (🧊 da yangilangan) korrektirovka — Adesk'dagi yozuv yangilanadi, yangi «farq» yozuvi yaratilmaydi. */
    @Test
    void changedKnownCorrectionUpdatesTheWrittenRecord() {
        long now = -54_000_000_00L;
        adeskHasWrittenCorrection();
        when(cfg.get(AdeskConfig.KNOWN_ADJ)).thenReturn(Optional.of(CASH + "|2026-10-31|00009|" + now));
        AdeskRun r = fullRun(OPENING + DOCS + now);
        svc.adjustments(r);
        assertTrue(sent.isEmpty(), "yangi yozuv yo'q: " + sent);
        verify(ad).updateTransactions(argThat(l -> l.size() == 1 && l.get(0).path("id").asLong() == 9100L
                && "54000000.00".equals(l.get(0).path("amount").asText()) && "outcome".equals(l.get(0).path("type").asText())));
        assertEquals(now, db.get(AdeskLink.ADJUST + "/msadj:" + CASH + ":2026-10-31").getSumTiyin());
        assertEquals(1, r.get("adj.updated"));
    }

    /** Ro'yxatda yangilangan, lekin MoySklad qoldig'i o'zgarmagan — yozuvga tegilmaydi, eslatma. */
    @Test
    void changedKnownCorrectionNotSeenInMsIsNotApplied() {
        adeskHasWrittenCorrection();
        when(cfg.get(AdeskConfig.KNOWN_ADJ)).thenReturn(Optional.of(CASH + "|2026-10-31|00009|" + (-54_000_000_00L)));
        AdeskRun r = fullRun(OPENING + DOCS + CORR);
        svc.adjustments(r);
        verify(ad, never()).updateTransactions(anyList());
        assertTrue(sent.isEmpty());
        assertTrue(r.notes.stream().anyMatch(n -> n.contains("00009")), r.notes.toString());
    }

    /** MoySklad'da o'chirilgan/проведён emas qilingan korrektirovka (🧊 ro'yxatidan olib tashlangan) — Adesk'dagi yozuv ham o'chiriladi. */
    @Test
    void removedKnownCorrectionIsDeletedWhenMsNoLongerHasIt() {
        adeskHasWrittenCorrection();
        when(cfg.get(AdeskConfig.KNOWN_ADJ)).thenReturn(Optional.of(""));
        AdeskRun r = fullRun(OPENING + DOCS);
        svc.adjustments(r);
        verify(ad).removeTransactions(List.of(9100L));
        assertEquals(AdeskLink.DELETED, db.get(AdeskLink.ADJUST + "/msadj:" + CASH + ":2026-10-31").getStatus());
        assertTrue(sent.isEmpty(), "teskari «farq» yozuvi yaratilmaydi: " + sent);
    }

    /**
     * MoySklad'da sanasi o'zgargan korrektirovka: 🧊 da eski sana 0, yangi sana bilan qayta. Qoldiq o'zgarmaydi (farq 0), lekin juftlik
     * birgalikda farqqa teng — eski yozuv o'chiriladi, yangisi yangi sana bilan yoziladi.
     */
    @Test
    void movedCorrectionDateIsAppliedAsAPair() {
        adeskHasWrittenCorrection();
        when(cfg.get(AdeskConfig.KNOWN_ADJ)).thenReturn(Optional.of(CASH + "|2026-10-30|00009|" + CORR));
        AdeskRun r = fullRun(OPENING + DOCS + CORR);
        svc.adjustments(r);
        verify(ad).removeTransactions(List.of(9100L));
        assertEquals(1, sent.size(), sent.toString());
        assertEquals("2026-10-30", sent.get(0).path("date").asText());
        assertEquals("54580521.00", sent.get(0).path("amount").asText());
    }

    /** Ro'yxatdan olib tashlangan, lekin MoySklad'da hali bor — o'chirilmaydi. */
    @Test
    void removedFromListButStillInMsIsKept() {
        adeskHasWrittenCorrection();
        when(cfg.get(AdeskConfig.KNOWN_ADJ)).thenReturn(Optional.of(""));
        svc.adjustments(fullRun(OPENING + DOCS + CORR));
        verify(ad, never()).removeTransactions(anyList());
        assertTrue(sent.isEmpty());
    }

    /* ---------- 2026-12-04: bot topgan kuni bilan (raqamsiz) yozilgan korrektirovka keyin 📝 ga kiritilsa — o'zi to'g'ri sanaga ko'chadi ---------- */

    static final String UNDATED_DESC = "Корректировка остатков · MoySklad qoldig'i bilan farq (29.11.2026 da aniqlandi)";

    /** Adesk'da bot aniqlagan kuni (TODAY) bilan yozilgan raqamsiz korrektirovka. */
    void adeskHasUndated(long sum) {
        db.put(AdeskLink.ADJUST + "/msadj:" + CASH + ":" + TODAY, AdeskLink.builder().kind(AdeskLink.ADJUST).msKey("msadj:" + CASH + ":" + TODAY)
                .adeskId(9100L).status(AdeskLink.OK).accountKey(CASH).sumTiyin(sum).docDate(TODAY).hash("").name("Корректировка")
                .updatedAt(Instant.now().minusSeconds(3600)).build());
        when(ad.transactions(any(), any())).thenReturn(List.of(new AdTx(9100L, sum > 0 ? 1 : 2, BigDecimal.valueOf(Math.abs(sum), 2), TODAY,
                501L, sum > 0 ? 31L : 32L, null, UNDATED_DESC, false, false, "", "Корректировка остатков", "", null, "Касса", null)));
    }

    @Test
    void undatedCorrectionMovesToItsDateWhenListedLater() {
        adeskHasUndated(CORR);   // 📝 ro'yxatida (setUp): 31.10.2026 №00009 −54 580 521
        AdeskRun r = fullRun(OPENING + DOCS + CORR);
        svc.adjustments(r);
        verify(ad).removeTransactions(List.of(9100L));
        assertEquals(1, sent.size(), sent.toString());
        assertEquals("2026-10-31", sent.get(0).path("date").asText());
        assertEquals("54580521.00", sent.get(0).path("amount").asText());
        assertEquals("outcome", sent.get(0).path("type").asText());
        assertTrue(sent.get(0).path("description").asText().contains("№00009"), sent.get(0).path("description").asText());
        assertEquals(AdeskLink.DELETED, db.get(AdeskLink.ADJUST + "/msadj:" + CASH + ":" + TODAY).getStatus());
        assertEquals(AdeskLink.OK, db.get(AdeskLink.ADJUST + "/msadj:" + CASH + ":2026-10-31").getStatus());
        assertTrue(r.adjustmentsWritten.isEmpty(), "ko'chirish — yangi korrektirovka emas");
        assertTrue(r.notes.stream().anyMatch(n -> n.contains("00009") && n.contains("29.11.2026") && n.contains("31.10.2026")), r.notes.toString());

        // keyingi yurish: ko'chirilgan yozuv Adesk'da turibdi — boshqa hech narsa qilinmaydi
        when(ad.transaction(anyLong())).thenAnswer(inv -> Optional.of(new AdTx(inv.getArgument(0), 2, new BigDecimal("54580521.00"),
                LocalDate.of(2026, 10, 31), 501L, 32L, null, "", false, false, "", "Корректировка остатков", "", null, "Касса", null)));
        svc.adjustments(fullRun(OPENING + DOCS + CORR));
        assertEquals(1, sent.size(), "takror yozilmadi: " + sent);
        verify(ad, times(1)).removeTransactions(anyList());
    }

    /** 📝 dagi sana bot aniqlagan kun bilan bir xil — yozuv joyida qoladi, faqat MoySklad raqami qo'shiladi. */
    @Test
    void undatedCorrectionGetsItsNumberWhenListedWithTheSameDate() {
        long sum = -500_000_00L;
        adeskHasUndated(sum);
        when(cfg.get(AdeskConfig.KNOWN_ADJ)).thenReturn(Optional.of(CASH + "|" + TODAY + "|00010|" + sum));
        AdeskRun r = fullRun(OPENING + DOCS + sum);
        svc.adjustments(r);
        verify(ad, never()).removeTransactions(anyList());
        assertTrue(sent.isEmpty(), sent.toString());
        verify(ad).updateTransactions(argThat(l -> l.size() == 1 && l.get(0).path("id").asLong() == 9100L
                && l.get(0).path("description").asText().contains("№00010") && TODAY.toString().equals(l.get(0).path("date").asText())
                && "500000.00".equals(l.get(0).path("amount").asText())));
        assertEquals("00010", db.get(AdeskLink.ADJUST + "/msadj:" + CASH + ":" + TODAY).getHash());
    }

    /** MoySklad'da summasi ham o'zgargan: 📝 dagi yangi summa = eski yozuv + yangi farq — eski o'chadi, yangisi o'z sanasi bilan. */
    @Test
    void undatedCorrectionIsReplacedWhenListedWithTheChangedSum() {
        adeskHasUndated(-500_000_00L);
        when(cfg.get(AdeskConfig.KNOWN_ADJ)).thenReturn(Optional.of(CASH + "|2026-11-27|00010|" + (-600_000_00L)));
        AdeskRun r = fullRun(OPENING + DOCS - 600_000_00L);
        svc.adjustments(r);
        verify(ad).removeTransactions(List.of(9100L));
        assertEquals(1, sent.size(), "faqat bitta yozuv (−600 000), qo'shimcha −100 000 «farq» yo'q: " + sent);
        assertEquals("2026-11-27", sent.get(0).path("date").asText());
        assertEquals("600000.00", sent.get(0).path("amount").asText());
    }

    /**
     * Eski raqamsiz −500 000 turibdi, MoySklad'da YANA −500 000 korrektirovka bo'ldi va u 📝 da: yangi farq uning o'zi — yangi yozuv
     * bo'lib yoziladi, eski yozuvning sanasi o'zgarmaydi va eslatma «yangi korrektirovka» deb aytadi.
     */
    @Test
    void newListedCorrectionWithTheSameSumIsWrittenAsNew() {
        adeskHasUndated(-500_000_00L);
        when(cfg.get(AdeskConfig.KNOWN_ADJ)).thenReturn(Optional.of(CASH + "|2026-11-28|00012|" + (-500_000_00L)));
        AdeskRun r = fullRun(OPENING + DOCS - 1_000_000_00L);
        svc.adjustments(r);
        verify(ad, never()).removeTransactions(anyList());
        assertEquals(1, sent.size(), sent.toString());
        assertEquals("2026-11-28", sent.get(0).path("date").asText());
        assertTrue(sent.get(0).path("description").asText().contains("№00012"));
        assertEquals(AdeskLink.OK, db.get(AdeskLink.ADJUST + "/msadj:" + CASH + ":" + TODAY).getStatus(), "eski yozuv joyida");
        assertEquals(1, r.adjustmentsWritten.size());
    }

    /** 📝 dagi summa mos kelmasa — bot yozuviga tegilmaydi (noto'g'ri kiritilgan qator hech narsani buzmaydi). */
    @Test
    void listedCorrectionThatDoesNotMatchLeavesTheUndatedOneAlone() {
        adeskHasUndated(-500_000_00L);
        when(cfg.get(AdeskConfig.KNOWN_ADJ)).thenReturn(Optional.of(CASH + "|2026-11-27|00010|" + (-700_000_00L)));
        svc.adjustments(fullRun(OPENING + DOCS - 500_000_00L));
        verify(ad, never()).removeTransactions(anyList());
        verify(ad, never()).updateTransactions(anyList());
        assertTrue(sent.isEmpty(), sent.toString());
    }

    @Test
    void untouchedCorrectionIsLeftAlone() {
        db.put(AdeskLink.ADJUST + "/msadj:" + CASH + ":2026-10-31", writtenAdj());
        when(ad.transactions(any(), any())).thenReturn(List.of(new AdTx(9100L, 2, new BigDecimal("54580521.00"), LocalDate.of(2026, 10, 31),
                501L, 32L, null, "MS Корректировка остатков №00009 · 31.10.2026", false, false, "", "Корректировка остатков", "", null, "Касса", null)));
        svc.adjustments(fullRun(OPENING + DOCS + CORR));
        verify(ad, never()).updateTransactions(anyList());
        assertTrue(sent.isEmpty());
    }

    @Test
    void correctionCategoriesAreCreatedWithPnlExclusionWhenConfigured() {
        when(cfg.pnlExcludeParam()).thenReturn(Map.of("pnl_section", "exclude"));
        when(ad.categories()).thenReturn(List.of());
        when(ad.createCategory(anyString(), anyInt(), anyInt(), anyBoolean(), anyMap()))
                .thenAnswer(inv -> new AdCategory(700L + (int) inv.getArgument(1), inv.getArgument(0), inv.getArgument(1), false, false));
        when(ad.createCategory(anyString(), anyInt(), anyInt(), anyBoolean()))
                .thenAnswer(inv -> new AdCategory(600L, inv.getArgument(0), inv.getArgument(1), false, false));
        AdeskRun r = new AdeskRun(true, LocalDateTime.of(2026, 11, 29, 21, 0), new AtomicBoolean(false));
        r.expenseItems = Map.of();
        svc.categories(r);
        verify(ad).createCategory(eq("Корректировка остатков"), eq(1), anyInt(), eq(false), eq(Map.of("pnl_section", "exclude")));
        verify(ad).createCategory(eq("Корректировка остатков"), eq(2), anyInt(), eq(false), eq(Map.of("pnl_section", "exclude")));
        assertEquals(701L, r.catIn.get("Корректировка остатков"));
        assertEquals(702L, r.catOut.get("Корректировка остатков"));
    }

    /** Reverse bu operatsiyani «Adesk'da qo'lda kiritilgan» deb MoySklad'ga yozmasin (aylana bo'lmasin). */
    @Test
    void correctionOperationIsNotTreatedAsManual() {
        db.put(AdeskLink.ADJUST + "/msadj:x", AdeskLink.builder().kind(AdeskLink.ADJUST).msKey("msadj:x").adeskId(9100L)
                .status(AdeskLink.OK).accountKey(CASH).sumTiyin(CORR).build());
        AdTx adj = new AdTx(9100L, 2, new BigDecimal("54580521.00"), LocalDate.of(2026, 10, 31), 501L, 32L, null,
                "MS Корректировка №00009", false, false, "msadj:x", "Корректировка остатков", "", null, "Касса", null);
        when(ad.transactions(any(), any())).thenReturn(List.of(adj));
        when(msr.moneyDocs(any(), any(), any(), any())).thenReturn(List.of());
        AdeskRun r = fullRun(OPENING + DOCS + CORR);
        r.allMoney = List.of();
        svc.money(r);
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<AdTx>> manual = ArgumentCaptor.forClass(List.class);
        verify(reverse, atLeastOnce()).handle(any(), manual.capture());
        assertTrue(manual.getAllValues().stream().flatMap(List::stream).noneMatch(t -> t.id() == 9100L));
    }

    /* ==================== 🤖 avtomat 📝 (2026-12-04, 3-qism) ==================== */
    // MoySklad audit'i korrektirovka raqami, sanasi va summasini beradi; bot qoldiq farqi qaysi hisob ekanini va qancha ekanini aytadi.
    // Avtomat faqat 📝 ro'yxatiga yozadi (aniq, yagona moslik bo'lsa) — Adesk'ka yozish avvalgi kod orqali. Sozlama: off (asl) / preview / on.

    static final LocalDateTime SINCE = LocalDateTime.of(2026, 11, 28, 21, 0);   // oldingi to'liq sinxron
    static final String CB = "cashboxadjustment", AC = "accountadjustment";
    MsAuditReader audit;

    void auto(String mode, MsAuditReader.MsAdjEvent... events) {
        audit = mock(MsAuditReader.class);
        when(audit.corrections(START.atStartOfDay())).thenReturn(List.of(events));
        when(cfg.autoAdj()).thenReturn(mode);
        when(cfg.get(AdeskConfig.AUTO_ADJ_FROM)).thenReturn(Optional.of(SINCE.toString()));
        svc.setAudit(audit);
    }

    static MsAuditReader.MsAdjEvent ev(String type, String num, String event, LocalDateTime at, String date, long sum, Long old) {
        return new MsAuditReader.MsAdjEvent(type, event, num, at, "jaxongir", "app", "", "", "", LocalDate.parse(date), sum, old);
    }

    String savedKnown() {
        ArgumentCaptor<String> c = ArgumentCaptor.forClass(String.class);
        verify(cfg, atLeastOnce()).set(eq(AdeskConfig.KNOWN_ADJ), c.capture());
        return c.getValue();
    }

    /** Adesk yozilgan korrektirovkalarni o'zgarmagan holda qaytaradi (keyingi yurishda «tiklash» bo'lmasin). */
    void adeskMirrorsDb() {
        when(ad.transactions(any(), any())).thenAnswer(inv -> db.values().stream()
                .filter(l -> AdeskLink.ADJUST.equals(l.getKind()) && AdeskLink.OK.equals(l.getStatus()) && l.getSumTiyin() != null)
                .map(l -> new AdTx(l.getAdeskId(), l.getSumTiyin() > 0 ? 1 : 2, BigDecimal.valueOf(Math.abs(l.getSumTiyin()), 2), l.getDocDate(),
                        501L, l.getSumTiyin() > 0 ? 31L : 32L, null, "x", false, false, "", "Корректировка остатков", "", null, "Касса", null))
                .toList());
    }

    @Test
    void autoOffNeverReadsTheAudit() {
        when(cfg.get(AdeskConfig.KNOWN_ADJ)).thenReturn(Optional.empty());
        auto("off", ev(CB, "00009", "create", SINCE.plusHours(13), "2026-10-31", CORR, null));
        svc.adjustments(fullRun(OPENING + DOCS + CORR));
        assertEquals(1, sent.size());
        assertEquals(TODAY.toString(), sent.get(0).path("date").asText(), "o'chiq — avvalgidek aniqlangan kun");
        verify(audit, never()).corrections(any());
    }

    @Test
    void autoOnWritesANewCorrectionWithItsAuditDateAndNumber() {
        when(cfg.get(AdeskConfig.KNOWN_ADJ)).thenReturn(Optional.empty());
        auto("on", ev(CB, "00009", "create", SINCE.plusHours(13), "2026-10-31", CORR, null),
                ev(AC, "00040", "create", SINCE.plusHours(14), "2026-11-02", CORR, null));   // hisob korrektirovkasi — kassaga emas
        AdeskRun r = fullRun(OPENING + DOCS + CORR);
        svc.adjustments(r);
        assertEquals(1, sent.size(), sent.toString());
        assertEquals("2026-10-31", sent.get(0).path("date").asText());
        assertTrue(sent.get(0).path("description").asText().contains("№00009"), sent.get(0).path("description").asText());
        assertEquals(CASH + "|2026-10-31|00009|" + CORR, savedKnown());
        assertEquals(1, r.get("adj.auto"));
        verify(cfg).set(AdeskConfig.AUTO_ADJ_FROM, r.startedAt.toString());
        verify(cfg).set(eq(AdeskConfig.AUTO_ADJ_LOG), contains("00009"));
    }

    @Test
    void autoRerunChangesNothing() {
        when(cfg.get(AdeskConfig.KNOWN_ADJ)).thenReturn(Optional.empty());
        auto("on", ev(CB, "00009", "create", SINCE.plusHours(13), "2026-10-31", CORR, null));
        svc.adjustments(fullRun(OPENING + DOCS + CORR));
        String saved = savedKnown();
        when(cfg.get(AdeskConfig.KNOWN_ADJ)).thenReturn(Optional.of(saved));
        adeskMirrorsDb();
        sent.clear();
        svc.adjustments(fullRun(OPENING + DOCS + CORR));
        assertTrue(sent.isEmpty(), sent.toString());
        verify(ad, never()).updateTransactions(anyList());
        verify(audit, times(1)).corrections(any());   // farq 0 — audit o'qilmaydi
    }

    @Test
    void autoFallsBackWhenTwoCorrectionsFit() {
        when(cfg.get(AdeskConfig.KNOWN_ADJ)).thenReturn(Optional.empty());
        auto("on", ev(CB, "00009", "create", SINCE.plusHours(13), "2026-10-31", CORR, null),
                ev(CB, "00010", "create", SINCE.plusHours(14), "2026-11-15", CORR, null));
        AdeskRun r = fullRun(OPENING + DOCS + CORR);
        svc.adjustments(r);
        assertEquals(TODAY.toString(), sent.get(0).path("date").asText());
        assertTrue(r.notes.stream().anyMatch(n -> n.contains("audit") && n.contains("2 ta")), r.notes.toString());
        verify(cfg, never()).set(eq(AdeskConfig.KNOWN_ADJ), anyString());
    }

    @Test
    void autoFallsBackWhenTheDifferenceHasAnotherCauseToo() {
        when(cfg.get(AdeskConfig.KNOWN_ADJ)).thenReturn(Optional.empty());
        auto("on", ev(CB, "00009", "create", SINCE.plusHours(13), "2026-10-31", CORR, null));
        svc.adjustments(fullRun(OPENING + DOCS + CORR + 5_000_00L));
        assertEquals(1, sent.size());
        assertEquals(TODAY.toString(), sent.get(0).path("date").asText());
        verify(cfg, never()).set(eq(AdeskConfig.KNOWN_ADJ), anyString());
    }

    @Test
    void autoUpdatesAListedCorrectionEditedInMoySklad() {
        long corr2 = CORR - 1_000_000_00L;
        db.put(AdeskLink.ADJUST + "/msadj:" + CASH + ":2026-10-31", AdeskLink.builder().kind(AdeskLink.ADJUST).msKey("msadj:" + CASH + ":2026-10-31")
                .adeskId(9100L).status(AdeskLink.OK).accountKey(CASH).sumTiyin(CORR).docDate(LocalDate.of(2026, 10, 31)).hash("00009")
                .name("Корректировка №00009").updatedAt(Instant.now().minusSeconds(3600)).build());
        adeskMirrorsDb();
        auto("on", ev(CB, "00009", "create", LocalDateTime.of(2026, 11, 3, 21, 12), "2026-10-31", CORR, null),
                ev(CB, "00009", "update", SINCE.plusHours(13), "2026-10-31", corr2, CORR));
        svc.adjustments(fullRun(OPENING + DOCS + corr2));
        assertTrue(sent.isEmpty(), "yangi yozuv emas: " + sent);
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<ObjectNode>> up = ArgumentCaptor.forClass(List.class);
        verify(ad).updateTransactions(up.capture());
        assertEquals("55580521.00", up.getValue().get(0).path("amount").asText());
        assertEquals(CASH + "|2026-10-31|00009|" + corr2, savedKnown());
    }

    @Test
    void autoMergesPreStartChangesIntoOneStartRecord() {
        when(cfg.get(AdeskConfig.KNOWN_ADJ)).thenReturn(Optional.empty());
        long d1 = 690_900_00L, d2 = 100_000_00L;
        MsAuditReader.MsAdjEvent e1 = ev(CB, "00029", "update", SINCE.plusHours(13), "2026-05-31", -217_000_000_00L + d1, -217_000_000_00L);
        auto("on", e1);
        AdeskRun r1 = fullRun(OPENING + DOCS + d1);
        svc.adjustments(r1);
        assertEquals(1, sent.size(), sent.toString());
        assertEquals(START.toString(), sent.get(0).path("date").asText(), "Б: 01.09 dan oldingi korrektirovka o'zgarishi — 01.09 sanasi bilan");
        assertEquals(CASH + "|2026-09-01|00029|" + d1, savedKnown());
        // ikkinchi to'liq sinxron: yana bir 01.09 dan oldingi korrektirovka o'zgardi — o'sha 01.09 yozuvi yangilanadi (ustiga yozilmaydi)
        String saved = savedKnown();
        when(cfg.get(AdeskConfig.KNOWN_ADJ)).thenReturn(Optional.of(saved));
        adeskMirrorsDb();
        LocalDateTime since2 = SINCE.plusDays(1);
        when(audit.corrections(START.atStartOfDay())).thenReturn(List.of(e1,
                ev(CB, "00031", "update", since2.plusHours(2), "2026-05-31", -1_189_244_52L + d2, -1_189_244_52L)));
        when(cfg.get(AdeskConfig.AUTO_ADJ_FROM)).thenReturn(Optional.of(since2.toString()));
        sent.clear();
        svc.adjustments(fullRun(OPENING + DOCS + d1 + d2));
        assertTrue(sent.isEmpty(), sent.toString());
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<ObjectNode>> up = ArgumentCaptor.forClass(List.class);
        verify(ad).updateTransactions(up.capture());
        assertEquals("790900.00", up.getValue().get(0).path("amount").asText());
        assertEquals(CASH + "|2026-09-01|00029,00031|" + (d1 + d2), savedKnown());
    }

    @Test
    void autoAuditFailureKeepsTodaysBehaviour() {
        when(cfg.get(AdeskConfig.KNOWN_ADJ)).thenReturn(Optional.empty());
        auto("on");
        when(audit.corrections(any())).thenThrow(new IllegalStateException("MoySklad HTTP 403"));
        AdeskRun r = fullRun(OPENING + DOCS + CORR);
        svc.adjustments(r);
        assertEquals(1, sent.size());
        assertEquals(TODAY.toString(), sent.get(0).path("date").asText());
        assertTrue(r.notes.stream().anyMatch(n -> n.contains("audit") && n.contains("403")), r.notes.toString());
    }

    @Test
    void autoPreviewOnlyTellsWhatItWouldDo() {
        when(cfg.get(AdeskConfig.KNOWN_ADJ)).thenReturn(Optional.empty());
        auto("preview", ev(CB, "00009", "create", SINCE.plusHours(13), "2026-10-31", CORR, null));
        AdeskRun r = fullRun(OPENING + DOCS + CORR);
        svc.adjustments(r);
        assertEquals(TODAY.toString(), sent.get(0).path("date").asText(), "sinov — Adesk'ka avvalgidek");
        assertTrue(r.notes.stream().anyMatch(n -> n.contains("sinov") && n.contains("00009") && n.contains("31.10.2026")), r.notes.toString());
        verify(cfg, never()).set(eq(AdeskConfig.KNOWN_ADJ), anyString());
        verify(cfg).set(eq(AdeskConfig.AUTO_ADJ_LOG), contains("sinov"));
    }

    @Test
    void listedCorrectionIsLeftToTheListByAuto() {
        auto("on", ev(CB, "00009", "create", LocalDateTime.of(2026, 11, 3, 21, 12), "2026-10-31", CORR, null));
        AdeskRun r = fullRun(OPENING + DOCS + CORR);   // 📝 ro'yxatida (setUp) №00009 bor, hali yozilmagan
        svc.adjustments(r);
        assertEquals(1, sent.size());
        assertEquals("2026-10-31", sent.get(0).path("date").asText());
        assertEquals(0, r.get("adj.auto"));
        verify(cfg, never()).set(eq(AdeskConfig.KNOWN_ADJ), anyString());
    }

    /** Birinchi yurish: saqlangan oyna yo'q — oxirgi muvaffaqiyatli to'liq sinxron vaqtidan. */
    @Test
    void autoFirstRunUsesTheLastFullSyncTime() {
        when(cfg.get(AdeskConfig.KNOWN_ADJ)).thenReturn(Optional.empty());
        auto("on", ev(CB, "00009", "create", SINCE.plusHours(13), "2026-10-31", CORR, null));
        when(cfg.get(AdeskConfig.AUTO_ADJ_FROM)).thenReturn(Optional.empty());
        when(cfg.get(AdeskConfig.LAST_FULL_OK)).thenReturn(Optional.of(SINCE.toString()));
        svc.adjustments(fullRun(OPENING + DOCS + CORR));
        assertEquals("2026-10-31", sent.get(0).path("date").asText());
    }

    /** Hech qanday vaqt yo'q — «yangi» va «01.09 dan oldingi» qoidalari ishlamaydi (qachon yaratilgani noma'lum), avvalgidek. */
    @Test
    void autoWithoutAnyWindowDoesNotGuessNewCorrections() {
        when(cfg.get(AdeskConfig.KNOWN_ADJ)).thenReturn(Optional.empty());
        auto("on", ev(CB, "00009", "create", SINCE.plusHours(13), "2026-10-31", CORR, null));
        when(cfg.get(AdeskConfig.AUTO_ADJ_FROM)).thenReturn(Optional.empty());
        svc.adjustments(fullRun(OPENING + DOCS + CORR));
        assertEquals(TODAY.toString(), sent.get(0).path("date").asText());
        verify(cfg, never()).set(eq(AdeskConfig.KNOWN_ADJ), anyString());
    }

    /**
     * Saqlangan jurnal boshida eslatmalarga bog'liq bo'lmagan sarlavha: rejim, audit o'quvchisi bormi, nechta hisob tekshirildi va
     * nechtasida farq, adj.* hisoblagichlari — eslatmalar 40 tadan oshib tashlansa ham «o'zgarish yo'q» bo'lib ko'rinmasin.
     */
    @Test
    void adjustmentLogHeaderSurvivesFullNotes() {
        when(cfg.get(AdeskConfig.KNOWN_ADJ)).thenReturn(Optional.empty());
        auto("on", ev(CB, "00009", "create", SINCE.plusHours(13), "2026-10-31", CORR, null));
        AdeskRun r = fullRun(OPENING + DOCS + CORR);
        for (int i = 0; i < 40; i++) r.note("oldingi bosqich " + i);
        svc.adjustments(r);
        ArgumentCaptor<String> log = ArgumentCaptor.forClass(String.class);
        verify(cfg).set(eq(AdeskConfig.AUTO_ADJ_LOG), log.capture());
        String t = log.getValue();
        assertTrue(t.contains("rejim: on") && t.contains("audit: bor"), t);
        assertTrue(t.contains("hisoblar: 1") && t.contains("farqli: 1"), t);
        assertTrue(t.contains("adj.auto=1") && t.contains("adj.created=1"), t);
    }
}
