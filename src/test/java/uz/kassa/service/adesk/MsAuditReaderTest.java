package uz.kassa.service.adesk;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import uz.kassa.service.moysklad.MoySkladClient;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** MoySklad audit tarixi (kim, qachon, qayerdan) va bitta hujjatni o'qish (07.11 hodisasi asosida). */
class MsAuditReaderTest {

    static final ObjectMapper OM = new ObjectMapper();
    static final DateTimeFormatter F = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS");
    MoySkladClient ms;

    @BeforeEach
    void setUp() {
        ms = mock(MoySkladClient.class);
        // haqiqiy dtOf: Moskva → Toshkent (+2); bu yerda shu qoida bilan
        when(ms.dtOf(any(), anyString())).thenAnswer(inv -> {
            String v = inv.<JsonNode>getArgument(0).path(inv.<String>getArgument(1)).asText("");
            return v.isBlank() ? null : LocalDateTime.parse(v, F).plusHours(2);
        });
        when(ms.idOf(any())).thenAnswer(inv -> {
            String h = inv.<JsonNode>getArgument(0).path("meta").path("href").asText("");
            return h.substring(h.lastIndexOf('/') + 1);
        });
    }

    @Test
    void parsesTrashRestoreAndBotSource() throws Exception {
        when(ms.fetchJson("entity/paymentout/fae4/audit?limit=100")).thenReturn(OM.readTree("""
                {"rows":[
                 {"moment":"2026-11-07 14:43:46.226","uid":"jaxongir@newstarbukhara","source":"app","eventType":"restorefromrecyclebin"},
                 {"moment":"2026-11-07 14:57:30.959","uid":"jaxongir@newstarbukhara","source":"remap-1.2","eventType":"puttorecyclebin"},
                 {"moment":"2026-11-07 14:35:08.082","uid":"jaxongir@newstarbukhara","source":"remap-1.2","eventType":"update",
                  "diff":{"applicable":{"oldValue":true,"newValue":false}}}]}"""));
        List<MsAuditReader.MsAuditEvent> h = new MsAuditReader(ms).history("paymentout", "fae4");
        assertEquals(3, h.size());
        assertEquals("puttorecyclebin", h.get(0).event(), "eng yangisi birinchi");
        assertEquals(LocalDateTime.of(2026, 11, 7, 16, 57, 30, 959_000_000), h.get(0).at());
        assertTrue(MsAuditReader.botSource(h.get(0)));
        assertEquals("restorefromrecyclebin", h.get(1).event());
        assertFalse(MsAuditReader.botSource(h.get(1)));
        assertEquals("jaxongir@newstarbukhara", h.get(1).user());
        assertTrue(h.get(2).diff().contains("applicable"));
    }

    @Test
    void diffIsShortened() throws Exception {
        String big = "x".repeat(900);
        when(ms.fetchJson("entity/demand/d1/audit?limit=100")).thenReturn(OM.readTree(
                "{\"rows\":[{\"moment\":\"2026-11-09 08:20:40.370\",\"uid\":\"bobomurod@newstarbukhara\",\"source\":\"app\",\"eventType\":\"update\","
                        + "\"diff\":{\"description\":{\"oldValue\":\"" + big + "\"}}}]}"));
        assertTrue(new MsAuditReader(ms).history("demand", "d1").get(0).diff().length() <= 200);
        when(ms.fetchJson("entity/demand/none/audit?limit=100")).thenReturn(null);
        assertTrue(new MsAuditReader(ms).history("demand", "none").isEmpty());
    }

    static final String CASHIN = """
            {"id":"4f26","name":"633","moment":"2026-11-08 10:00:00.000","updated":"2026-11-09 08:20:40.370",
             "sum":5000000,"applicable":true,"description":"tushum","paymentPurpose":"",
             "organization":{"meta":{"href":"https://x/entity/organization/org1"}},
             "agent":{"meta":{"href":"https://x/entity/counterparty/cp1","type":"counterparty"}},
             "rate":{"currency":{"meta":{"href":"https://x/entity/currency/uzs"}}}}""";

    @Test
    void moneyDocParsesSameAsListParser() throws Exception {
        JsonNode r = OM.readTree(CASHIN);
        when(ms.listAll(startsWith("entity/currency"), anyInt())).thenReturn(List.of(OM.readTree("{\"id\":\"uzs\",\"isoCode\":\"UZS\",\"default\":true}")));
        when(ms.listAll(startsWith("entity/cashin?"), anyInt())).thenReturn(List.of(r));
        when(ms.fetchJson("entity/cashin/4f26")).thenReturn(r);
        AdeskMsReader msr = new AdeskMsReader(ms);
        Map<String, String> cur = msr.currencies();
        AdeskMsReader.MsMoneyDoc fromList = msr.moneyDocs(LocalDate.of(2026, 11, 1), null, null, cur).stream()
                .filter(d -> d.id().equals("4f26")).findFirst().orElseThrow();
        Optional<AdeskMsReader.MsMoneyDoc> byId = msr.moneyDoc("cashin", "4f26");
        assertEquals(Optional.of(fromList), byId);
        assertTrue(byId.get().applicable());
    }

    /** I1: MoySklad o'qilmasa (401/403 → null) hujjat «yo'q» deb hisoblanmaydi; faqat haqiqiy 404 — yo'q. */
    @Test
    void unreadableDocIsNotTreatedAsMissing() throws Exception {
        when(ms.listAll(startsWith("entity/currency"), anyInt())).thenReturn(List.of());
        when(ms.fetchJson("entity/cashin/ruxsat")).thenReturn(null);
        assertThrows(IllegalStateException.class, () -> new AdeskMsReader(ms).moneyDoc("cashin", "ruxsat"));
        when(ms.fetchJson("entity/cashin/yoq")).thenThrow(new IllegalStateException("MoySklad HTTP 404: not found"));
        assertTrue(new AdeskMsReader(ms).moneyDoc("cashin", "yoq").isEmpty());
        when(ms.fetchJson("entity/cashin/x5")).thenThrow(new IllegalStateException("MoySklad HTTP 500: 4044 ms"));
        assertThrows(IllegalStateException.class, () -> new AdeskMsReader(ms).moneyDoc("cashin", "x5"));
    }

    /** I5: «deleted» maydoni tiklangandan keyin ham qolishi mumkin — hisobga faqat applicable olinadi. */
    @Test
    void deletedFieldAloneDoesNotChangeApplicable() throws Exception {
        var node = (com.fasterxml.jackson.databind.node.ObjectNode) OM.readTree(CASHIN);
        node.put("deleted", "2026-11-07 13:22:10.744");
        when(ms.listAll(startsWith("entity/currency"), anyInt())).thenReturn(List.of());
        when(ms.fetchJson("entity/cashin/4f26")).thenReturn(node);
        assertTrue(new AdeskMsReader(ms).moneyDoc("cashin", "4f26").orElseThrow().applicable());
        node.put("applicable", false);
        assertFalse(new AdeskMsReader(ms).moneyDoc("cashin", "4f26").orElseThrow().applicable());
    }

    /* ---------- 2026-12-04: MoySklad korrektirovkalari (API'da hujjat turi yo'q, audit'da bor: cashboxadjustment / accountadjustment) ---------- */

    static String enc(String s) { return java.net.URLEncoder.encode(s, java.nio.charset.StandardCharsets.UTF_8); }

    @Test
    void correctionEventsAreReadFromAudit() throws Exception {
        LocalDateTime since = LocalDateTime.of(2026, 9, 1, 0, 0);
        when(ms.filterTime(since)).thenReturn("2026-08-31 22:00:00");
        when(ms.fetchJsonQuiet(startsWith("audit?"))).thenReturn(null);
        when(ms.fetchJsonQuiet("audit?limit=100&offset=0&filter=" + enc("entityType=cashboxadjustment;moment>=2026-08-31 22:00:00"))).thenReturn(OM.readTree("""
                {"rows":[{"id":"c1","moment":"2026-12-03 13:20:00.000","uid":"jaxongir@newstarbukhara","source":"app","eventType":"create",
                          "entityType":"cashboxadjustment"}]}"""));
        when(ms.fetchJsonQuiet("audit/c1/events")).thenReturn(OM.readTree("""
                {"rows":[
                 {"name":"00009","eventType":"create","moment":"2026-12-03 13:20:00.000","uid":"jaxongir@newstarbukhara","source":"app",
                  "entityType":"cashboxadjustment",
                  "entity":{"meta":{"href":"https://api.moysklad.ru/api/remap/1.2/entity/cashboxadjustment/u9","type":"cashboxadjustment"}}},
                 {"name":"00009","eventType":"update","moment":"2026-12-03 13:25:00.000","uid":"jaxongir@newstarbukhara","source":"app",
                  "entityType":"cashboxadjustment","diff":{"moment":{"oldValue":"2026-12-03 13:19:00","newValue":"2026-10-31 12:00:00"}},
                  "entity":{"meta":{"href":"https://api.moysklad.ru/api/remap/1.2/entity/cashboxadjustment/u9","type":"cashboxadjustment"}}}]}"""));
        List<MsAuditReader.MsAdjEvent> l = new MsAuditReader(ms).corrections(since);
        assertEquals(2, l.size(), l.toString());
        MsAuditReader.MsAdjEvent e = l.get(0);
        assertEquals("cashboxadjustment", e.type());
        assertEquals("create", e.event());
        assertEquals("00009", e.number());
        assertEquals(LocalDateTime.of(2026, 12, 3, 15, 20), e.at(), "Moskva → Toshkent");
        assertEquals("jaxongir@newstarbukhara", e.user());
        assertEquals("entity/cashboxadjustment/u9", e.entityPath());
        assertTrue(l.get(1).diff().contains("2026-10-31"), l.get(1).diff());
    }

    /**
     * 2026-12-04 jonli: audit hodisalarida hujjat havolasi kelmadi, yaratishda diff yo'q. O'chirish hodisasi esa hujjatning BARCHA eski
     * maydonlarini beradi (sana, summa, hisob bo'lishi mumkin) — 200 belgida kesilmasin; yaratish hodisasining xom JSON'i ko'rinsin.
     */
    @Test
    void deletedCorrectionKeepsItsLongDiffAndCreateEventKeepsRawJson() throws Exception {
        LocalDateTime since = LocalDateTime.of(2026, 9, 1, 0, 0);
        when(ms.filterTime(since)).thenReturn("2026-08-31 22:00:00");
        when(ms.fetchJsonQuiet(startsWith("audit?"))).thenReturn(null);
        when(ms.fetchJsonQuiet("audit?limit=100&offset=0&filter=" + enc("entityType=cashboxadjustment;moment>=2026-08-31 22:00:00")))
                .thenReturn(OM.readTree("{\"rows\":[{\"id\":\"c1\"}]}"));
        String pad = "x".repeat(300);
        when(ms.fetchJsonQuiet("audit/c1/events")).thenReturn(OM.readTree("""
                {"rows":[
                 {"name":"00009","eventType":"create","moment":"2026-11-03 19:12:00.000","uid":"j","source":"app",
                  "entityType":"cashboxadjustment","objectCount":1},
                 {"name":"00008","eventType":"delete","moment":"2026-09-03 03:13:00.000","uid":"system@system","source":"clearrecyclebin",
                  "entityType":"cashboxadjustment",
                  "diff":{"description":{"oldValue":"%s"},"moment":{"oldValue":"2026-08-31 21:00:00"},"sum":{"oldValue":-25147537482}}}]}"""
                .formatted(pad)));
        List<MsAuditReader.MsAdjEvent> l = new MsAuditReader(ms).corrections(since);
        assertEquals(2, l.size(), l.toString());
        MsAuditReader.MsAdjEvent del = l.get(0), create = l.get(1);
        assertEquals("delete", del.event());
        assertTrue(del.diff().contains("\"moment\"") && del.diff().contains("-25147537482"), del.diff());
        assertTrue(create.raw().contains("objectCount"), create.raw());
        assertTrue(create.raw().length() <= 1500);
    }

    /**
     * 2026-12-04 jonli: hodisaning additionalInfo'si «от <Moskva vaqti> <summa> сум» — hodisadan keyingi hujjat sanasi va summasi.
     * Sana Toshkent vaqtiga o'tkaziladi (Moskva 22:00 dan keyin — ertangi kun), summa so'mda va ba'zan E-ko'rinishda.
     */
    @Test
    void correctionEventsCarryDocumentDateAndSumFromAdditionalInfo() throws Exception {
        LocalDateTime since = LocalDateTime.of(2026, 9, 1, 0, 0);
        when(ms.filterTime(since)).thenReturn("2026-08-31 22:00:00");
        when(ms.fetchJsonQuiet(startsWith("audit?"))).thenReturn(null);
        when(ms.fetchJsonQuiet("audit?limit=100&offset=0&filter=" + enc("entityType=cashboxadjustment;moment>=2026-08-31 22:00:00")))
                .thenReturn(OM.readTree("{\"rows\":[{\"id\":\"c1\"}]}"));
        when(ms.fetchJsonQuiet("audit/c1/events")).thenReturn(OM.readTree("""
                {"rows":[
                 {"name":"00009","eventType":"create","moment":"2026-11-03 19:12:05.666","entityType":"cashboxadjustment",
                  "additionalInfo":"от 2026-10-31 21:59:00 -5.1515521E7 сум"},
                 {"name":"00009","eventType":"update","moment":"2026-11-05 17:25:00.000","entityType":"cashboxadjustment",
                  "diff":{"sum":{"oldValue":-51515521,"newValue":-52645521}},"additionalInfo":"от 2026-10-31 21:59:00 -5.2645521E7 сум"},
                 {"name":"00012","eventType":"create","moment":"2026-11-06 10:00:00.000","entityType":"cashboxadjustment",
                  "additionalInfo":"от 2026-10-31 22:30:00 1189244.52 сум"},
                 {"name":"00013","eventType":"create","moment":"2026-11-06 11:00:00.000","entityType":"cashboxadjustment",
                  "additionalInfo":"noma'lum matn"}]}"""));
        List<MsAuditReader.MsAdjEvent> l = new MsAuditReader(ms).corrections(since);
        assertEquals(4, l.size(), l.toString());
        assertEquals(LocalDate.of(2026, 10, 31), l.get(0).docDate(), "21:59 Moskva = 23:59 Toshkent");
        assertEquals(-5151552100L, l.get(0).docSumTiyin());
        assertNull(l.get(0).oldSumTiyin());
        assertEquals(-5151552100L, l.get(1).oldSumTiyin());
        assertEquals(-5264552100L, l.get(1).docSumTiyin());
        assertEquals(LocalDate.of(2026, 11, 1), l.get(2).docDate(), "22:30 Moskva = 00:30 Toshkent, ertangi kun");
        assertEquals(118924452L, l.get(2).docSumTiyin());
        assertNull(l.get(3).docDate(), "o'qib bo'lmagan matn — sana yo'q");
        assertNull(l.get(3).docSumTiyin());
    }

    static MsAuditReader.MsAdjEvent ev(String type, String num, String event, LocalDateTime at, String date, Long sum, Long old) {
        return new MsAuditReader.MsAdjEvent(type, event, num, at, "u", "app", "", "", "", date == null ? null : LocalDate.parse(date), sum, old);
    }

    /**
     * Korrektirovkaning hozirgi holati (oxirgi hodisa), since dan beri yaratilganmi, since dan beri summasi qanchaga o'zgargani.
     * Raqam — hujjat kimligi emas: o'chirilgandan keyin shu raqam bilan yangi hodisa yoki zanjir uzilsa (eski summa ≠ oldingisi) —
     * ishonchsiz (consistent=false), avtomat ishlatilmaydi.
     */
    @Test
    void correctionStatesTellCurrentValuesAndChangeSinceTheLastReconciliation() {
        String C = "cashboxadjustment", A = "accountadjustment";
        LocalDateTime since = LocalDateTime.of(2026, 12, 3, 21, 0);
        List<MsAuditReader.MsAdjEvent> events = List.of(
                ev(C, "00009", "create", LocalDateTime.of(2026, 11, 3, 21, 12), "2026-10-31", -5151552100L, null),
                ev(C, "00009", "update", LocalDateTime.of(2026, 11, 9, 19, 29), "2026-10-31", -5458052100L, -5151552100L),
                ev(A, "00040", "create", LocalDateTime.of(2026, 12, 4, 10, 0), "2026-12-04", 100000000L, null),
                ev(A, "00029", "update", LocalDateTime.of(2026, 11, 20, 10, 0), "2026-05-31", -21759374135L, -21000000000L),
                ev(A, "00029", "update", LocalDateTime.of(2026, 12, 4, 11, 0), "2026-05-31", -21690284135L, -21759374135L),
                ev(A, "00031", "update", LocalDateTime.of(2026, 12, 4, 12, 0), "2026-05-31", -250924452L, -118924452L),
                ev(C, "00008", "delete", LocalDateTime.of(2026, 9, 3, 5, 13), "2026-08-25", -22038737482L, null),
                ev(C, "00008", "update", LocalDateTime.of(2026, 9, 29, 7, 2), "2026-08-25", -25077537482L, -25147537482L),
                ev(C, "00011", "create", LocalDateTime.of(2026, 12, 4, 9, 0), "2026-12-01", 500000L, null),
                ev(C, "00011", "puttorecyclebin", LocalDateTime.of(2026, 12, 4, 9, 30), "2026-12-01", 500000L, null));
        Map<String, MsAuditReader.MsAdjState> s = new LinkedHashMap<>();
        for (MsAuditReader.MsAdjState x : MsAuditReader.states(events, since)) s.put(x.number(), x);
        MsAuditReader.MsAdjState n9 = s.get("00009");
        assertTrue(n9.cash() && n9.consistent() && !n9.deleted() && !n9.createdSince());
        assertEquals(LocalDate.of(2026, 10, 31), n9.date());
        assertEquals(-5458052100L, n9.sumTiyin(), "oxirgi hodisa summasi");
        assertEquals(0L, n9.changeSince());
        MsAuditReader.MsAdjState n40 = s.get("00040");
        assertTrue(n40.createdSince() && !n40.cash());
        assertEquals(100000000L, n40.changeSince());
        assertEquals(69090000L, s.get("00029").changeSince(), "since gacha −217 593 741,35, keyin −216 902 841,35");
        assertEquals(-132000000L, s.get("00031").changeSince(), "since gacha hodisa yo'q — birinchi o'zgarishning eski summasidan");
        assertFalse(s.get("00008").consistent(), "o'chirilgandan keyin shu raqam bilan boshqa hujjat");
        assertTrue(s.get("00011").deleted());
    }

    /** Kunlik pul harakati (report/money/plotseries) — bitta yuridik shaxs, kunlar MoySklad (Moskva) sanasi bilan. */
    @Test
    void moneyPlotReadsDailySeriesOfOneOrganization() throws Exception {
        when(ms.href("organization/org1")).thenReturn("https://ms.test/entity/organization/org1");
        String url = "report/money/plotseries?momentFrom=" + enc("2026-10-30 00:00:00") + "&momentTo=" + enc("2026-11-01 23:59:59")
                + "&interval=day&filter=" + enc("organization=https://ms.test/entity/organization/org1");
        when(ms.fetchJsonQuiet(url)).thenReturn(OM.readTree("""
                {"credit":100,"debit":5458052200,"series":[
                  {"date":"2026-10-30 00:00:00","credit":100,"debit":0,"balance":100},
                  {"date":"2026-10-31 00:00:00","credit":0,"debit":5458052100,"balance":-5458052100},
                  {"date":"2026-11-01 00:00:00","credit":0,"debit":100.0,"balance":-100}]}"""));
        AdeskMsReader.MoneyPlot p = new AdeskMsReader(ms).moneyPlot("org1", LocalDate.of(2026, 10, 30), LocalDate.of(2026, 11, 1));
        assertEquals(3, p.days().size(), p.toString());
        assertEquals(new AdeskMsReader.MoneyDay(LocalDate.of(2026, 10, 31), 0, 5458052100L), p.days().get(1));
        assertTrue(p.raw().contains("series"), p.raw());
        when(ms.fetchJsonQuiet(url)).thenReturn(null);
        assertThrows(IllegalStateException.class, () -> new AdeskMsReader(ms).moneyPlot("org1", LocalDate.of(2026, 10, 30), LocalDate.of(2026, 11, 1)));
    }

    @Test
    void correctionDocumentIsParsedWithLocalTime() throws Exception {
        when(ms.fetchJsonQuiet("entity/cashboxadjustment/u9")).thenReturn(OM.readTree("""
                {"name":"00009","moment":"2026-10-31 12:00:00.000","sum":-5458052100,"applicable":true,
                 "organization":{"meta":{"href":"https://api.moysklad.ru/api/remap/1.2/entity/organization/org1"}}}"""));
        MsAuditReader.MsAdjDoc d = new MsAuditReader(ms).document("entity/cashboxadjustment/u9");
        assertEquals("00009", d.number());
        assertEquals(LocalDateTime.of(2026, 10, 31, 14, 0), d.moment());
        assertEquals(-5458052100L, d.sumTiyin());
        assertEquals(Boolean.TRUE, d.applicable());
        assertTrue(d.fields().contains("organization"), d.fields().toString());
        assertEquals(List.of("organization=organization/org1"), d.refs());
        assertTrue(d.raw().length() <= 1500);
        when(ms.fetchJsonQuiet("entity/cashboxadjustment/none")).thenReturn(null);
        assertThrows(IllegalStateException.class, () -> new MsAuditReader(ms).document("entity/cashboxadjustment/none"));
    }

    @Test
    void findByNumberListsAllDocsWithThatNumber() throws Exception {
        when(ms.listAll(startsWith("entity/demand?filter=name%3D14729"), anyInt())).thenReturn(List.of(
                OM.readTree("{\"id\":\"a\",\"name\":\"14729\",\"moment\":\"2026-10-07 10:00:00.000\"}"),
                OM.readTree("{\"id\":\"b\",\"name\":\"14729\",\"moment\":\"2026-10-07 11:00:00.000\"}")));
        List<AdeskMsReader.MsDocRef> refs = new AdeskMsReader(ms).findByNumber("demand", "14729");
        assertEquals(List.of("a", "b"), refs.stream().map(AdeskMsReader.MsDocRef::id).toList());
        assertEquals(LocalDate.of(2026, 10, 7), refs.get(0).date());
    }
}
