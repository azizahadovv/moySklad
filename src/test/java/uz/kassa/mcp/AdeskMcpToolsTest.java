package uz.kassa.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import uz.kassa.domain.AdeskLink;
import uz.kassa.repo.AdeskLinkRepo;
import uz.kassa.service.adesk.*;
import uz.kassa.service.adesk.AdeskClient.AdTx;
import uz.kassa.service.adesk.AdeskDiffService.DiffKind;
import uz.kassa.service.adesk.AdeskDiffService.DiffReport;
import uz.kassa.service.adesk.AdeskMsReader.MsDocRef;
import uz.kassa.service.adesk.AdeskMsReader.MsMoneyDoc;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** 🤖 Claude ko'radigan 10 ta Adesk vositasi. */
class AdeskMcpToolsTest {

    static final ObjectMapper OM = new ObjectMapper();
    static final McpPrincipal P = new McpPrincipal(5L, "Aziz", 1L);

    AdeskConfig cfg;
    AdeskRunner runner;
    AdeskDiffService diff;
    AdeskFixService fixes;
    AdeskLinkRepo repo;
    AdeskMsReader msr;
    AdeskClient ad;
    MsAuditReader audit;
    AdeskMcpTools tools;
    AdeskCheckJob checkJob;
    Map<String, McpTool> byName = new LinkedHashMap<>();

    @BeforeEach
    void setUp() {
        cfg = mock(AdeskConfig.class);
        runner = mock(AdeskRunner.class);
        diff = mock(AdeskDiffService.class);
        fixes = mock(AdeskFixService.class);
        repo = mock(AdeskLinkRepo.class);
        msr = mock(AdeskMsReader.class);
        ad = mock(AdeskClient.class);
        audit = mock(MsAuditReader.class);
        when(cfg.zone()).thenReturn(ZoneId.of("Asia/Tashkent"));
        when(cfg.today()).thenReturn(LocalDate.of(2026, 11, 9));
        when(cfg.start()).thenReturn(LocalDate.of(2026, 9, 1));
        when(cfg.effectiveEnd()).thenReturn(LocalDate.of(2026, 11, 9));
        when(cfg.token()).thenReturn("SECRET-ADESK-TOKEN");
        when(cfg.get(anyString())).thenReturn(Optional.empty());
        checkJob = mock(AdeskCheckJob.class);
        tools = new AdeskMcpTools(cfg, runner, checkJob, diff, fixes, repo, msr, ad, audit, OM);
        tools.all().forEach(t -> byName.put(t.name(), t));
    }

    JsonNode call(String name, String args) throws Exception { return byName.get(name).call(OM.readTree(args), P); }

    @Test
    void listsExactlyTenToolsWithSchemas() {
        assertEquals(List.of("adesk_status", "adesk_check", "adesk_find_differences", "adesk_errors", "adesk_document",
                "adesk_account_balances", "adesk_fix_preview", "adesk_fix_apply", "adesk_fix_status", "adesk_ms_corrections"),
                new ArrayList<>(byName.keySet()));
        for (McpTool t : byName.values()) {
            assertEquals("object", t.inputSchema().path("type").asText(), t.name());
            assertFalse(t.description().isBlank());
        }
        assertTrue(byName.get("adesk_status").annotations().path("readOnlyHint").asBoolean());
        assertTrue(byName.get("adesk_fix_apply").annotations().path("destructiveHint").asBoolean());
        assertTrue(byName.get("adesk_fix_apply").description().contains("Telegram"));
        assertEquals(List.of("action", "target"), OM.convertValue(byName.get("adesk_fix_preview").inputSchema().path("required"), List.class));
    }

    /** 2026-12-04: MoySklad korrektirovkalari audit'dan — sana/raqam avtomatik topilishini tekshirish uchun (faqat o'qiydi). */
    @Test
    void msCorrectionsListsAuditEventsAndTheirDocuments() throws Exception {
        LocalDateTime since = LocalDate.of(2026, 9, 1).atStartOfDay();
        when(audit.corrections(since)).thenReturn(List.of(
                new MsAuditReader.MsAdjEvent("cashboxadjustment", "create", "00009", LocalDateTime.of(2026, 12, 3, 15, 20), "jaxongir@nsb", "app",
                        "entity/cashboxadjustment/u9", ""),
                new MsAuditReader.MsAdjEvent("cashboxadjustment", "update", "00009", LocalDateTime.of(2026, 12, 3, 15, 25), "jaxongir@nsb", "app",
                        "entity/cashboxadjustment/u9", "{\"moment\":{}}"),
                new MsAuditReader.MsAdjEvent("accountadjustment", "create", "00011", LocalDateTime.of(2026, 12, 4, 10, 0), "aziz@nsb", "app",
                        "entity/accountadjustment/a1", "")));
        when(audit.document("entity/cashboxadjustment/u9")).thenReturn(new MsAuditReader.MsAdjDoc("00009", LocalDateTime.of(2026, 10, 31, 14, 0),
                -5458052100L, true, List.of("name", "moment", "sum", "organization"), List.of("organization=organization/org1"), "{\"name\":\"00009\"}"));
        when(audit.document("entity/accountadjustment/a1")).thenThrow(new IllegalStateException("MoySklad HTTP 404: not found"));
        JsonNode r = call("adesk_ms_corrections", "{}");
        JsonNode c = r.path("corrections");
        assertEquals(3, c.size(), r.toString());
        assertEquals("00009", c.get(0).path("number").asText());
        assertEquals("касса", c.get(0).path("kind").asText());
        assertEquals("03.12.2026 15:20", c.get(0).path("at").asText());
        assertEquals("31.10.2026 14:00", c.get(0).path("document").path("moment").asText());
        assertEquals(-54580521.0, c.get(0).path("document").path("sumSom").asDouble());
        assertEquals("organization=organization/org1", c.get(0).path("document").path("refs").path(0).asText(), "qaysi hisob — keyingi qadam uchun");
        assertEquals("ҳисоб", c.get(2).path("kind").asText());
        assertTrue(c.get(2).path("documentError").asText().contains("404"), c.get(2).toString());
        verify(audit, times(1)).document("entity/cashboxadjustment/u9");   // bir hujjat bir marta o'qiladi
        assertTrue(r.path("summary").asText().contains("3"), r.path("summary").asText());
        assertTrue(byName.get("adesk_ms_corrections").annotations().path("readOnlyHint").asBoolean());
    }

    /**
     * 2026-12-04: audit korrektirovka sanasini bermadi. Sinov: MoySklad kunlik pul harakati (firma bo'yicha) − botning shu firma
     * hujjatlari = hujjatsiz harakat (korrektirovka) — qaysi kunda chiqsa, o'sha sana. Yaratish hodisasining xom JSON'i ham ko'rinadi.
     */
    @Test
    void msCorrectionsWithOrgShowsTheDayMoneyMovedWithoutDocuments() throws Exception {
        when(audit.corrections(any())).thenReturn(List.of(
                new MsAuditReader.MsAdjEvent("cashboxadjustment", "create", "00009", LocalDateTime.of(2026, 11, 3, 21, 12), "j", "app", "", "",
                        "{\"entityType\":\"cashboxadjustment\",\"objectCount\":1}"),
                new MsAuditReader.MsAdjEvent("cashboxadjustment", "create", "00010", LocalDateTime.of(2026, 11, 4, 9, 0), "j", "app", "", "",
                        "{\"entityType\":\"cashboxadjustment\"}")));
        when(msr.orgs()).thenReturn(List.of(new AdeskMsReader.MsOrg("org1", "001 NSB", "New Star Bukhara", "302037932", "NSB"),
                new AdeskMsReader.MsOrg("org2", "003 ITT", "ITT", "308974032", "ITT")));
        LocalDate f = LocalDate.of(2026, 10, 30), t = LocalDate.of(2026, 11, 1);
        when(msr.moneyPlot("org1", f, t)).thenReturn(new AdeskMsReader.MoneyPlot(List.of(
                new AdeskMsReader.MoneyDay(f, 10000, 0),
                new AdeskMsReader.MoneyDay(f.plusDays(1), 0, 5458052100L),
                new AdeskMsReader.MoneyDay(t, 0, 0)), "{\"series\":[]}"));
        when(msr.currencies()).thenReturn(Map.of());
        when(msr.moneyDocs(f, t, null, Map.of())).thenReturn(List.of(
                money("cashin", f, 10000, "org1", true),
                money("cashout", t, 7000, "org2", true),     // boshqa firma
                money("cashout", t, 5000, "org1", false)));  // проведён emas
        JsonNode r = call("adesk_ms_corrections", "{\"org\":\"001 nsb\",\"from\":\"2026-10-30\",\"to\":\"2026-11-01\"}");
        assertEquals("{\"entityType\":\"cashboxadjustment\",\"objectCount\":1}", r.path("corrections").get(0).path("raw").asText());
        assertFalse(r.path("corrections").get(1).has("raw"), "xom JSON har tur uchun bir marta");
        JsonNode m = r.path("moneyDays");
        assertEquals("001 NSB", m.path("org").asText(), m.toString());
        JsonNode days = m.path("days");
        assertEquals(2, days.size(), "faqat harakatli kunlar: " + m);
        assertEquals("30.10.2026", days.get(0).path("day").asText());
        assertEquals(100.0, days.get(0).path("msNetSom").asDouble());
        assertEquals(100.0, days.get(0).path("botNetSom").asDouble());
        assertEquals(0.0, days.get(0).path("residualSom").asDouble());
        assertEquals("31.10.2026", days.get(1).path("day").asText());
        assertEquals(-54580521.0, days.get(1).path("residualSom").asDouble());
        assertEquals(-54580521.0, days.get(1).path("cumSom").asDouble());
        assertEquals("31.10.2026", m.path("residualDays").get(0).asText());
        assertEquals(1, m.path("residualDays").size());
        assertTrue(m.path("plotRaw").asText().contains("series"));
        McpToolException e = assertThrows(McpToolException.class, () -> call("adesk_ms_corrections", "{\"org\":\"999 YO'Q\"}"));
        assertTrue(e.getMessage().contains("001 NSB"), "bor firmalar ko'rsatiladi: " + e.getMessage());
    }

    /** Hujjatning o'zini o'qib ko'rish (ro'yxat yoki id) — faqat ikki korrektirovka turi; boshqa yo'l rad etiladi. */
    @Test
    void msCorrectionsDocProbeReadsOnlyAdjustmentPaths() throws Exception {
        when(audit.corrections(any())).thenReturn(List.of(
                new MsAuditReader.MsAdjEvent("cashboxadjustment", "update", "00009", LocalDateTime.of(2026, 11, 5, 19, 25), "j", "app", "", "{}",
                        "{\"eventType\":\"update\"}")));
        when(audit.document("entity/cashboxadjustment?limit=3")).thenReturn(new MsAuditReader.MsAdjDoc("", null, null, null,
                List.of("context", "meta", "rows"), List.of(), "{\"rows\":[{\"name\":\"00009\",\"moment\":\"2026-10-31 12:00:00.000\"}]}"));
        JsonNode r = call("adesk_ms_corrections", "{\"doc\":\"entity/cashboxadjustment?limit=3\"}");
        assertEquals("{\"eventType\":\"update\"}", r.path("corrections").get(0).path("raw").asText(), "xom JSON har tur+hodisa uchun bir marta");
        assertTrue(r.path("docProbe").path("raw").asText().contains("2026-10-31"), r.toString());
        assertEquals("entity/cashboxadjustment?limit=3", r.path("docProbe").path("path").asText());
        when(audit.document("entity/accountadjustment/0a1b2c3d-0000-11ef-0a80-0000000000aa")).thenThrow(new IllegalStateException("MoySklad HTTP 404"));
        JsonNode r2 = call("adesk_ms_corrections", "{\"doc\":\"entity/accountadjustment/0a1b2c3d-0000-11ef-0a80-0000000000aa\"}");
        assertTrue(r2.path("docProbe").path("error").asText().contains("404"), r2.toString());
        assertThrows(McpToolException.class, () -> call("adesk_ms_corrections", "{\"doc\":\"entity/demand?limit=3\"}"));
        verify(audit, never()).document("entity/demand?limit=3");
    }

    /** Oxirgi to'liq sinxronning korrektirovka bosqichi eslatmalari va 🤖 avtomat holati — 21:00 natijasini ertasiga ham ko'rish uchun. */
    @Test
    void msCorrectionsShowsTheLastAdjustmentStepAndAutoMode() throws Exception {
        when(audit.corrections(any())).thenReturn(List.of());
        when(cfg.autoAdj()).thenReturn("preview");
        when(cfg.get(AdeskConfig.AUTO_ADJ_LOG)).thenReturn(Optional.of("2026-12-04T21:00\n🤖 sinov: №00010 (05.12.2026) −1 000 000 → org-1:CASH"));
        JsonNode r = call("adesk_ms_corrections", "{}");
        assertEquals("preview", r.path("autoMode").asText());
        assertTrue(r.path("lastAdjustmentStep").asText().contains("№00010"), r.toString());
    }

    /** Audit'dan o'qilgan holatlar (sana, summa, ishonchlimi) — jonli ma'lumotda tekshirish uchun, «yoqiq» dan oldin. */
    @Test
    void msCorrectionsShowsParsedAuditStates() throws Exception {
        when(cfg.get(AdeskConfig.AUTO_ADJ_FROM)).thenReturn(Optional.of("2026-12-03T21:00"));
        when(audit.corrections(any())).thenReturn(List.of(
                new MsAuditReader.MsAdjEvent("cashboxadjustment", "create", "00009", LocalDateTime.of(2026, 11, 3, 21, 12), "j", "app", "", "", "",
                        LocalDate.of(2026, 10, 31), -5151552100L, null),
                new MsAuditReader.MsAdjEvent("cashboxadjustment", "update", "00009", LocalDateTime.of(2026, 11, 9, 19, 29), "j", "app", "", "", "",
                        LocalDate.of(2026, 10, 31), -5458052100L, -5151552100L)));
        JsonNode st = call("adesk_ms_corrections", "{}").path("auditStates");
        assertEquals(1, st.size(), st.toString());
        assertEquals("касса", st.get(0).path("kind").asText());
        assertEquals("31.10.2026", st.get(0).path("date").asText());
        assertEquals(-54580521.0, st.get(0).path("sumSom").asDouble());
        assertTrue(st.get(0).path("consistent").asBoolean());
        assertEquals(0.0, st.get(0).path("changeSinceSom").asDouble());
    }

    static AdeskMsReader.MsMoneyDoc money(String entity, LocalDate date, long tiyin, String org, boolean applicable) {
        return new AdeskMsReader.MsMoneyDoc("id-" + entity + date + tiyin, entity, "1", date, date.atStartOfDay(), tiyin, tiyin, "UZS", 1.0,
                org, org + ":CASH", "", "", "", "", "", applicable);
    }

    @Test
    void checkRunsInBackgroundAndReturnsPreparing() throws Exception {
        when(checkJob.get(false)).thenReturn(new AdeskCheckJob.Outcome(null, null, new AdeskCheckJob.State(Instant.now(), null, null, true)));
        JsonNode r = call("adesk_check", "{}");
        assertTrue(r.path("preparing").asBoolean());
        assertTrue(r.path("job").path("running").asBoolean());
        assertTrue(r.path("summary").asText().contains("fonda"), r.path("summary").asText());
        when(checkJob.get(true)).thenReturn(new AdeskCheckJob.Outcome(
                new AdeskCheckService.Result("<b>✅ тенг</b>", List.of(), true, "✅ тенг"), Instant.now(), new AdeskCheckJob.State(Instant.now(), Instant.now(), null, false)));
        JsonNode done = call("adesk_check", "{\"refresh\":true}");
        assertFalse(done.path("preparing").asBoolean());
        assertTrue(done.path("equal").asBoolean());
        assertEquals("✅ тенг", done.path("report").asText());
        when(checkJob.get(false)).thenThrow(new IllegalStateException("Tekshiruv bajarilmadi: vaqt tugadi"));
        McpToolException e = assertThrows(McpToolException.class, () -> call("adesk_check", "{}"));
        assertTrue(e.getMessage().contains("vaqt tugadi"));
    }

    @Test
    void findDifferencesShowsTheRunningJob() throws Exception {
        LocalDate from = LocalDate.of(2026, 9, 1), to = LocalDate.of(2026, 11, 9);
        when(diff.cachedOrRefresh(from, to, false)).thenReturn(new DiffReport(from, to, null, 0, 0, List.of(), Map.of(), true));
        when(diff.job()).thenReturn(new AdeskDiffService.JobState(LocalDate.of(2026, 10, 1), LocalDate.of(2026, 11, 9), Instant.now(), null,
                "Adesk operatsiyalari", null, true));
        JsonNode r = call("adesk_find_differences", "{\"from\":\"2026-09-01\",\"to\":\"2026-11-09\"}");
        assertTrue(r.path("preparing").asBoolean());
        assertEquals("01.10.2026", r.path("job").path("from").asText());
        assertEquals("Adesk operatsiyalari", r.path("job").path("stage").asText());
        assertTrue(r.path("summary").asText().contains("Boshqa davr"), r.path("summary").asText());
    }

    @Test
    void findDifferencesPassesPeriodAndKind() throws Exception {
        LocalDate from = LocalDate.of(2026, 11, 1), to = LocalDate.of(2026, 11, 9);
        var t = OM.createObjectNode();
        t.withArray("transactions").add(147821715L);
        when(diff.cachedOrRefresh(from, to, true)).thenReturn(new DiffReport(from, to, Instant.now(), 1115, 1115, List.of(
                new AdeskDiffService.Diff(DiffKind.ADESK_ONLY, null, null, null, null, null, List.of(147821715L), LocalDate.of(2026, 11, 8), 50_000_00L,
                        "Касса · 001 NSB", "", "MoySklad'da Приходный ордер 633 korzinaga o'tkazilgan", "bobomurod · 09.11.2026 10:20",
                        "remove_adesk_record", t),
                new AdeskDiffService.Diff(DiffKind.MS_ONLY, "cashout", "f1", "02711", LocalDate.of(2026, 11, 9), 1_000_000_00L, List.of(), null, null,
                        "", "", "yaqinda", "", "wait", OM.createObjectNode())), Map.of(), false));
        JsonNode r = call("adesk_find_differences", "{\"from\":\"2026-11-01\",\"to\":\"2026-11-09\",\"kind\":\"ADESK_ONLY\",\"refresh\":true}");
        assertEquals(1, r.path("diffs").size());
        JsonNode d = r.path("diffs").get(0);
        assertEquals("ADESK_ONLY", d.path("kind").asText());
        assertEquals(50000.0, d.path("adeskSom").asDouble());
        assertEquals("08.11.2026", d.path("adeskDate").asText());
        assertEquals("remove_adesk_record", d.path("fixAction").asText());
        assertEquals(147821715L, d.path("fixTarget").path("transactions").get(0).asLong());
        assertTrue(r.path("summary").asText().contains("2"), r.path("summary").asText());
        // davrsiz — oxirgi 31 kun
        when(diff.cachedOrRefresh(any(), any(), anyBoolean())).thenReturn(new DiffReport(from, to, Instant.now(), 0, 0, List.of(), Map.of(), false));
        call("adesk_find_differences", "{}");
        verify(diff).cachedOrRefresh(LocalDate.of(2026, 10, 10), LocalDate.of(2026, 11, 9), false);
    }

    @Test
    void documentResolvesMsNumberAndAdeskId() throws Exception {
        MsMoneyDoc d = new MsMoneyDoc("m1", "paymentout", "02974", LocalDate.of(2026, 11, 6), LocalDateTime.now(), 32_000_000_00L, 32_000_000_00L,
                "", 1, "o", "o:a", "o2", "organization", "", "[Adesk #147759469] Перемещение", "", false);
        when(msr.findByNumber(anyString(), anyString())).thenReturn(List.of());
        when(msr.findByNumber("paymentout", "02974")).thenReturn(List.of(new MsDocRef("paymentout", "m1", "02974", LocalDate.of(2026, 11, 6))));
        when(msr.moneyDoc("paymentout", "m1")).thenReturn(Optional.of(d));
        AdeskLink l = AdeskLink.builder().kind(AdeskLink.MONEY).msKey("m1").adeskId(147759469L).status(AdeskLink.DELETED).origin(AdeskLink.FROM_AD)
                .msType("paymentout").build();
        when(repo.findByKindAndMsKey(AdeskLink.MONEY, "m1")).thenReturn(Optional.of(l));
        when(ad.transaction(147759469L)).thenReturn(Optional.empty());
        JsonNode r = call("adesk_document", "{\"ref\":\"Исходящий платёж 02974\"}");
        JsonNode doc = r.path("documents").get(0);
        assertEquals("02974", doc.path("number").asText());
        assertEquals("DELETED", doc.path("link").path("status").asText());
        assertTrue(doc.path("adesk").isNull() || doc.path("adesk").isMissingNode() || doc.path("adeskMissing").asBoolean());
        verify(msr, never()).findByNumber(eq("demand"), anyString());   // turi berilgan — faqat shu tur qidiriladi

        when(repo.findByKindAndAdeskId(AdeskLink.MONEY, 147759469L)).thenReturn(List.of(l));
        JsonNode r2 = call("adesk_document", "{\"ref\":\"147759469\"}");
        assertEquals("m1", r2.path("documents").get(0).path("msId").asText());
    }

    @Test
    void fixApplyReturnsPendingTelegramStatus() throws Exception {
        when(fixes.requestApply("abc", P)).thenReturn(new AdeskFixService.FixView("abc", "remove_adesk_record", "PENDING", "x", List.of("x"), null, Instant.now()));
        JsonNode r = call("adesk_fix_apply", "{\"fixId\":\"abc\"}");
        assertEquals("PENDING", r.path("status").asText());
        assertTrue(r.path("summary").asText().contains("Telegram"));
        when(fixes.preview(eq("bad"), any(), any(), eq(P))).thenThrow(new IllegalArgumentException("Noma'lum amal: bad"));
        McpToolException e = assertThrows(McpToolException.class, () -> call("adesk_fix_preview", "{\"action\":\"bad\",\"target\":{}}"));
        assertTrue(e.getMessage().contains("Noma'lum amal"));
    }

    @Test
    void statusShowsRunningSyncStage() throws Exception {
        when(cfg.enabled()).thenReturn(true);
        when(cfg.mcpEnabled()).thenReturn(true);
        when(runner.status()).thenReturn("⏳ sinxron · pul hujjatlari · 1 daq 5 s");
        when(repo.findByStatusOrderByUpdatedAtDesc(AdeskLink.ERROR)).thenReturn(List.of(AdeskLink.builder().kind("ADESK").msKey("ad:1").build()));
        JsonNode r = call("adesk_status", "{}");
        assertTrue(r.path("running").asText().contains("pul hujjatlari"));
        assertEquals(1, r.path("errors").asInt());
        assertTrue(r.path("enabled").asBoolean());
    }

    @Test
    void noSecretsInAnyResult() throws Exception {
        when(runner.status()).thenReturn(null);
        when(diff.cachedOrRefresh(any(), any(), anyBoolean())).thenReturn(new DiffReport(LocalDate.now(), LocalDate.now(), Instant.now(), 0, 0, List.of(), Map.of(), false));
        when(repo.findByStatusOrderByUpdatedAtDesc(anyString())).thenReturn(List.of());
        when(ad.bankAccounts()).thenReturn(List.of());
        when(msr.balancesTiyin()).thenReturn(Map.of());
        StringBuilder all = new StringBuilder();
        for (String n : List.of("adesk_status", "adesk_find_differences", "adesk_errors", "adesk_account_balances"))
            all.append(call(n, "{}").toString());
        assertFalse(all.toString().contains("SECRET-ADESK-TOKEN"));
        assertFalse(all.toString().contains("api_token"));
    }

    /** I7: so'ralgan davr sinxron davriga qisqartiriladi (davrdan oldingi hujjatlar «farq» bo'lib chiqmasin). */
    @Test
    void findDifferencesIsClampedToSyncPeriod() throws Exception {
        when(diff.cachedOrRefresh(any(), any(), anyBoolean())).thenReturn(new DiffReport(LocalDate.now(), LocalDate.now(), Instant.now(), 0, 0, List.of(), Map.of(), false));
        call("adesk_find_differences", "{\"from\":\"2026-08-01\",\"to\":\"2026-12-31\"}");
        verify(diff).cachedOrRefresh(LocalDate.of(2026, 9, 1), LocalDate.of(2026, 11, 9), false);
    }
}
