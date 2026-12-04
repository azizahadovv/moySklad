package uz.kassa.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import uz.kassa.domain.AdeskLink;
import uz.kassa.repo.AdeskLinkRepo;
import uz.kassa.service.adesk.*;
import uz.kassa.service.adesk.AdeskClient.AdAccount;
import uz.kassa.service.adesk.AdeskClient.AdTx;
import uz.kassa.service.adesk.AdeskDiffService.Diff;
import uz.kassa.service.adesk.AdeskDiffService.DiffReport;
import uz.kassa.service.adesk.AdeskMsReader.MsDocRef;
import uz.kassa.service.adesk.MsAuditReader.MsAuditEvent;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.*;

import static uz.kassa.domain.AdeskLink.*;

/**
 * 🤖 Adesk ↔ MoySklad MCP vositalari (spec §7): 7 ta o'qiydigan va 3 ta tuzatuvchi. Javob — JSON obyekt, ichida qisqa
 * o'zbekcha {@code summary}; summalar so'mda, sanalar dd.MM.yyyy. Tokenlar va maxfiy sozlamalar hech qachon qaytmaydi.
 */
@Configuration
public class AdeskMcpTools {

    private static final DateTimeFormatter DF = DateTimeFormatter.ofPattern("dd.MM.yyyy");
    private static final int MAX_ROWS = 100;
    private static final Map<String, String> RU = new LinkedHashMap<>();
    static {
        for (String e : List.of("cashin", "cashout", "paymentin", "paymentout", "demand", "supply", "salesreturn", "purchasereturn",
                "retaildemand", "retailsalesreturn"))
            RU.put(e, AdeskSyncService.ruName(e));
    }

    private final AdeskConfig cfg;
    private final AdeskRunner runner;
    private final AdeskCheckJob checkJob;
    private final AdeskDiffService diff;
    private final AdeskFixService fixes;
    private final AdeskLinkRepo repo;
    private final AdeskMsReader msr;
    private final AdeskClient ad;
    private final MsAuditReader audit;
    private final ObjectMapper om;

    public AdeskMcpTools(AdeskConfig cfg, AdeskRunner runner, AdeskCheckJob checkJob, AdeskDiffService diff, AdeskFixService fixes,
                         AdeskLinkRepo repo, AdeskMsReader msr, AdeskClient ad, MsAuditReader audit, ObjectMapper om) {
        this.cfg = cfg; this.runner = runner; this.checkJob = checkJob; this.diff = diff; this.fixes = fixes; this.repo = repo;
        this.msr = msr; this.ad = ad; this.audit = audit; this.om = om;
    }

    @FunctionalInterface
    interface Body { JsonNode run(JsonNode args, McpPrincipal p) throws Exception; }

    private McpTool tool(String name, String description, ObjectNode schema, boolean readOnly, boolean destructive, Body body) {
        ObjectNode ann = om.createObjectNode().put("readOnlyHint", readOnly);
        if (!readOnly) ann.put("destructiveHint", destructive);
        return new McpTool() {
            public String name() { return name; }
            public String description() { return description; }
            public ObjectNode inputSchema() { return schema; }
            public ObjectNode annotations() { return ann; }
            public JsonNode call(JsonNode args, McpPrincipal p) throws McpToolException {
                try { return body.run(args, p); }
                catch (McpToolException e) { throw e; }
                catch (IllegalArgumentException e) { throw new McpToolException(e.getMessage()); }
                catch (Exception e) { throw new McpToolException(e.getClass().getSimpleName() + ": " + e.getMessage()); }
            }
        };
    }

    private ObjectNode schema(String... propsTypeDesc) {
        ObjectNode s = om.createObjectNode().put("type", "object");
        ObjectNode props = s.putObject("properties");
        for (int i = 0; i + 2 < propsTypeDesc.length; i += 3) {
            ObjectNode p = props.putObject(propsTypeDesc[i]);
            if (!propsTypeDesc[i + 1].isEmpty()) p.put("type", propsTypeDesc[i + 1]);
            p.put("description", propsTypeDesc[i + 2]);
        }
        s.put("additionalProperties", false);
        return s;
    }

    private ObjectNode required(ObjectNode s, String... names) {
        ArrayNode r = s.putArray("required");
        for (String n : names) r.add(n);
        return s;
    }

    /* ==================== vositalar ==================== */

    @Bean McpTool adeskStatus() {
        return tool("adesk_status", "Adesk <-> MoySklad sync status: enabled, running stage, last run/check result, period, Adesk->MoySklad mode, "
                + "error count, Adesk accounts not linked to MoySklad. Call this first.", schema(), true, false, (a, p) -> {
            ObjectNode r = om.createObjectNode();
            r.put("enabled", cfg.enabled());
            r.put("mcp", cfg.mcpEnabled());
            String st = runner.status();
            if (st == null) r.putNull("running"); else r.put("running", st);
            r.put("lastRun", cfg.get(AdeskConfig.LAST_RUN).orElse(""));
            r.put("lastCheck", cfg.get(AdeskConfig.LAST_CHECK).orElse(""));
            r.put("periodFrom", fmt(cfg.start()));
            LocalDate end = cfg.end();
            r.put("periodTo", end == null ? "ochiq (bugungacha)" : fmt(end));
            r.put("adeskToMoySklad", cfg.reverse());
            int errs = repo.findByStatusOrderByUpdatedAtDesc(ERROR).size();
            r.put("errors", errs);
            ArrayNode un = r.putArray("unlinkedAdeskAccounts");
            try {
                Set<Long> linked = new HashSet<>();
                for (AdeskLink l : repo.findByKind(ACCOUNT)) if (AdeskSyncService.linked(l)) linked.add(l.getAdeskId());
                for (AdAccount acc : ad.bankAccounts())
                    if (!linked.contains(acc.id()) && !"closed".equalsIgnoreCase(acc.status()))
                        un.addObject().put("adeskAccountId", acc.id()).put("name", acc.name()).put("balanceSom", acc.amount() == null ? 0 : acc.amount().doubleValue());
            } catch (Exception e) {
                r.put("unlinkedAdeskAccountsError", e.getMessage());
            }
            r.put("summary", (cfg.enabled() ? "Sinxron yoqiq" : "Sinxron o'chiq") + (st == null ? ", hozir yurmayapti" : ": " + st)
                    + "; xatolar: " + errs + "; bog'lanmagan Adesk hisoblari: " + un.size());
            return r;
        });
    }

    @Bean McpTool adeskCheck() {
        ObjectNode s = schema("refresh", "boolean", "Start a new check even if a result from the last 10 minutes exists");
        return tool("adesk_check", "Run the bot's own Adesk <-> MoySklad reconciliation (account balances, cash-flow categories, P&L, document "
                + "counts, errors). It runs as one background job (1-3 minutes): if preparing=true, call again in 1-2 minutes. The result "
                + "is kept for 10 minutes; a failed or stuck check returns an error, refresh=true starts a new one. For per-document causes "
                + "use adesk_find_differences instead.", s, true, false, (a, p) -> {
            // 2026-12-03: avval so'rov ichida 1–3 daqiqa yurardi — claude.ai «502 Bad Gateway»
            AdeskCheckJob.Outcome o;
            try { o = checkJob.get(a.path("refresh").asBoolean(false)); }
            catch (IllegalStateException e) { throw new McpToolException(e.getMessage()); }
            ObjectNode r = om.createObjectNode();
            r.put("preparing", o.result() == null);
            if (o.state() != null) {
                ObjectNode jo = r.putObject("job");
                jo.put("running", o.state().running())
                        .put("startedAt", o.state().startedAt() == null ? "" : o.state().startedAt().toString())
                        .put("finishedAt", o.state().finishedAt() == null ? "" : o.state().finishedAt().toString());
            }
            if (o.result() == null) {
                r.put("summary", "Tekshiruv fonda yurmoqda — 1–2 daqiqadan keyin qayta so'rang");
                return r;
            }
            AdeskCheckService.Result res = o.result();
            r.put("builtAt", o.builtAt() == null ? "" : o.builtAt().toString());
            r.put("equal", res.equal());
            r.put("summary", res.shortLine());
            r.put("report", res.html().replaceAll("<[^>]+>", ""));
            return r;
        });
    }

    @Bean McpTool adeskFindDifferences() {
        ObjectNode s = schema("from", "string", "Start date yyyy-MM-dd (default: 30 days before today)",
                "to", "string", "End date yyyy-MM-dd (default: today)",
                "kind", "string", "Filter: MS_ONLY | ADESK_ONLY | AMOUNT_OR_DATE | DUPLICATE | NOT_COUNTED_IN_MS",
                "refresh", "boolean", "Recompute even if a fresh (<10 min) result is cached");
        return tool("adesk_find_differences", "Document-level comparison of MoySklad and Adesk for a period: documents missing on either side, "
                + "amount/date mismatches, duplicates. Every difference has a cause (in Uzbek), evidence (who/when from the MoySklad audit) and a "
                + "suggested fixAction with a ready fixTarget for adesk_fix_preview. Periods up to 31 days are computed within the request. "
                + "Longer periods run as one background job at a time: if preparing=true, see `job` (period, stage, startedAt) and call again "
                + "in 2-4 minutes. A failed or stuck job returns an error instead of staying preparing; refresh=true starts it again.",
                s, true, false, (a, p) -> {
            LocalDate to = date(a, "to", cfg.today());
            LocalDate from = date(a, "from", to.minusDays(30));
            // sinxron davri bilan chegaralanadi: davrdan tashqaridagi hujjat Adesk'ka ataylab o'tmaydi — «farq» emas
            if (from.isBefore(cfg.start())) from = cfg.start();
            LocalDate end = cfg.effectiveEnd();
            if (end != null && to.isAfter(end)) to = end;
            if (from.isAfter(to)) throw new McpToolException("Davr sinxron davridan tashqarida (" + fmt(cfg.start()) + " – " + fmt(end) + ")");
            DiffReport rep = diff.cachedOrRefresh(from, to, a.path("refresh").asBoolean(false));
            String kind = a.path("kind").asText("");
            ObjectNode r = om.createObjectNode();
            r.put("from", fmt(rep.from())).put("to", fmt(rep.to()));
            r.put("builtAt", rep.builtAt() == null ? "" : rep.builtAt().toString());
            r.put("preparing", rep.preparing());
            r.put("msDocs", rep.msDocs()).put("matched", rep.matched());
            r.set("notTransferredByRule", om.valueToTree(rep.notTransferredByRule()));
            List<Diff> list = rep.diffs().stream().filter(d -> kind.isBlank() || d.kind().name().equals(kind)).toList();
            r.put("count", list.size());
            ArrayNode arr = r.putArray("diffs");
            list.stream().limit(MAX_ROWS).forEach(d -> arr.add(diffJson(d)));
            Map<String, Long> byKind = new TreeMap<>();
            rep.diffs().forEach(d -> byKind.merge(d.kind().name(), 1L, Long::sum));
            AdeskDiffService.JobState js = diff.job();
            // job — faqat «tayyorlanmoqda» yoki shu davr bo'lsa (boshqa davrning eski xatosi shu so'rovniki bo'lib ko'rinmasin)
            if (js != null && (rep.preparing() || (js.from().equals(rep.from()) && js.to().equals(rep.to())))) {
                ObjectNode jo = r.putObject("job");
                jo.put("from", fmt(js.from())).put("to", fmt(js.to())).put("running", js.running()).put("stage", nz(js.stage()))
                        .put("startedAt", js.startedAt() == null ? "" : js.startedAt().toString())
                        .put("finishedAt", js.finishedAt() == null ? "" : js.finishedAt().toString())
                        .put("error", nz(js.error()));
            }
            boolean other = js != null && js.running() && !(js.from().equals(rep.from()) && js.to().equals(rep.to()));
            r.put("summary", rep.preparing() && other ? "Boshqa davr (" + fmt(js.from()) + " – " + fmt(js.to()) + ") hisoblanmoqda, bosqich: "
                    + nz(js.stage()) + " — tugagach qayta so'rang"
                    : rep.preparing() && rep.builtAt() == null ? "Katta davr — fonda hisoblanmoqda" + (js != null ? " (bosqich: " + nz(js.stage()) + ")" : "")
                    + ", 2–4 daqiqadan keyin qayta so'rang"
                    : rep.diffs().size() + " ta farq " + byKind + "; MoySklad'da " + rep.msDocs() + " ta hujjat, " + rep.matched() + " tasi Adesk'da bor"
                    + (list.size() > MAX_ROWS ? "; ro'yxatda birinchi " + MAX_ROWS + " tasi" : ""));
            return r;
        });
    }

    @Bean McpTool adeskErrors() {
        return tool("adesk_errors", "The bot's current Adesk sync errors grouped by reason, with examples and a suggested fix.", schema(), true, false, (a, p) -> {
            Map<String, List<AdeskLink>> groups = new LinkedHashMap<>();
            for (AdeskLink l : repo.findByStatusOrderByUpdatedAtDesc(ERROR)) {
                String e = l.getError() == null ? "sababsiz" : l.getError();
                groups.computeIfAbsent(e.length() > 120 ? e.substring(0, 120) : e, k -> new ArrayList<>()).add(l);
            }
            ObjectNode r = om.createObjectNode();
            ArrayNode arr = r.putArray("groups");
            int total = 0;
            for (var g : groups.entrySet()) {
                total += g.getValue().size();
                ObjectNode o = arr.addObject().put("reason", g.getKey()).put("count", g.getValue().size()).put("suggestion", suggestion(g.getKey()));
                ArrayNode ex = o.putArray("examples");
                g.getValue().stream().limit(5).forEach(l -> ex.addObject().put("kind", l.getKind()).put("msType", nz(l.getMsType()))
                        .put("name", nz(l.getName())).put("msId", l.getMsKey()).put("date", fmt(l.getDocDate()))
                        .put("som", l.getSumTiyin() == null ? 0 : l.getSumTiyin() / 100.0));
            }
            r.put("summary", total == 0 ? "Xato yo'q" : total + " ta xato, " + groups.size() + " xil sabab");
            return r;
        });
    }

    @Bean McpTool adeskDocument() {
        ObjectNode s = required(schema("ref", "string", "MoySklad document number (e.g. '02974', 'Отгрузка 16727', 'Исходящий платёж 02974') or an Adesk record id"), "ref");
        return tool("adesk_document", "Full trace of one document: MoySklad state (incl. trashed), the bot's link row, the Adesk record, and the "
                + "MoySklad audit history (who changed/trashed/restored it and when).", s, true, false, (a, p) -> {
            String ref = a.path("ref").asText("").trim();
            if (ref.isEmpty()) throw new McpToolException("ref bo'sh");
            List<String[]> found = new ArrayList<>();   // [entity, msId]
            if (ref.matches("\\d{8,}")) {
                long id = Long.parseLong(ref);
                for (String k : List.of(MONEY, COMMIT))
                    for (AdeskLink l : repo.findByKindAndAdeskId(k, id)) if (l.getMsType() != null) found.add(new String[]{l.getMsType(), l.getMsKey()});
            }
            if (found.isEmpty()) {
                String type = null, num = ref;
                for (var e : RU.entrySet()) if (ref.startsWith(e.getValue())) { type = e.getKey(); num = ref.substring(e.getValue().length()).trim(); }
                List<String> scan = new ArrayList<>(RU.keySet());
                if (!cfg.retail()) scan.removeAll(AdeskMsReader.RETAIL_ENTITIES.keySet());   // B7: chakana o'chiq — so'ralmaydi (403 bo'lishi mumkin)
                for (String e : type != null ? List.of(type) : scan)
                    for (MsDocRef d : msr.findByNumber(e, num.replaceFirst("^№", ""))) found.add(new String[]{d.entity(), d.id()});
            }
            ObjectNode r = om.createObjectNode();
            ArrayNode docs = r.putArray("documents");
            for (String[] f : found.stream().limit(5).toList()) docs.add(docJson(f[0], f[1]));
            r.put("summary", found.isEmpty() ? "Topilmadi: " + ref : found.size() + " ta hujjat topildi");
            return r;
        });
    }

    /**
     * 2026-12-04: MoySklad korrektirovkalari (kassa / hisob) audit'dan — sana va raqamni avtomatik topish mumkinligini tekshirish uchun.
     * Faqat o'qiydi. Hujjatning o'zi API'da hujjatlanmagan — bera olsa sana/summa ko'rsatiladi, bermasa sababi (documentError).
     */
    @Bean McpTool adeskMsCorrections() {
        ObjectNode s = schema("org", "string", "Optional: MoySklad organization (name part or id). Adds moneyDays: MoySklad daily money movement "
                        + "(report/money/plotseries) minus the bot's money documents of that organization per day; a non-zero residual is movement "
                        + "without a document (a correction) on that day",
                "from", "string", "moneyDays start yyyy-MM-dd (default: period start)",
                "to", "string", "moneyDays end yyyy-MM-dd (default: today; at most 100 days)",
                "doc", "string", "Optional: try reading the correction document itself: entity/cashboxadjustment or entity/accountadjustment, "
                        + "with ?limit=N (list) or /<id>. Adds docProbe (fields, raw) or its error");
        return tool("adesk_ms_corrections", "MoySklad cash/bank balance corrections («Корректировка остатков в кассе / на счете») from the MoySklad "
                + "audit since the period start: number, kind, who and when created/changed/deleted it (with diff; raw JSON of the first create "
                + "event per kind), and the correction document itself (date, sum) when MoySklad returns it; autoMode (off/preview/on of the automatic 📝 list) and lastAdjustmentStep (notes of the last full sync's correction step). With org: daily residual of "
                + "MoySklad money movement not explained by documents. Read-only.", s, true, false, (a, p) -> {
            java.time.LocalDateTime since = cfg.start().atStartOfDay();
            List<MsAuditReader.MsAdjEvent> events = audit.corrections(since);
            DateTimeFormatter dtf = DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm");
            Map<String, ObjectNode> docs = new HashMap<>();
            java.util.Set<String> rawShown = new java.util.HashSet<>();
            ObjectNode r = om.createObjectNode();
            ArrayNode rows = r.putArray("corrections");
            for (MsAuditReader.MsAdjEvent e : events.stream().limit(MAX_ROWS).toList()) {
                ObjectNode o = rows.addObject();
                o.put("kind", "cashboxadjustment".equals(e.type()) ? "касса" : "ҳисоб").put("number", e.number()).put("event", e.event())
                        .put("at", e.at() == null ? "" : e.at().format(dtf)).put("user", e.user()).put("source", e.source());
                if (!e.diff().isEmpty()) o.put("diff", e.diff());
                // hujjat havolasi qayerda kelishini ko'rish uchun: har tur + hodisa (create/update/delete) bo'yicha birinchisining xom JSON'i
                if (e.raw() != null && !e.raw().isEmpty() && rawShown.add(e.type() + ":" + e.event())) o.put("raw", e.raw());
                if (e.entityPath().isEmpty()) continue;
                ObjectNode d = docs.computeIfAbsent(e.entityPath(), path -> {
                    ObjectNode x = om.createObjectNode();
                    try {
                        MsAuditReader.MsAdjDoc doc = audit.document(path);
                        x.put("number", doc.number()).put("moment", doc.moment() == null ? "" : doc.moment().format(dtf));
                        if (doc.sumTiyin() != null) x.put("sumSom", doc.sumTiyin() / 100.0);
                        if (doc.applicable() != null) x.put("applicable", doc.applicable());
                        x.set("fields", om.valueToTree(doc.fields()));
                        x.set("refs", om.valueToTree(doc.refs()));
                        x.put("raw", doc.raw());
                    } catch (Exception ex) {
                        x.put("error", String.valueOf(ex.getMessage()));
                    }
                    return x;
                });
                if (d.has("error")) o.put("documentError", d.path("error").asText());
                else o.set("document", d);
            }
            // audit'dan o'qilgan holatlar (avtomat shu bilan ishlaydi) — jonli ma'lumotda tekshirish uchun
            java.time.LocalDateTime auditSince = uz.kassa.service.adesk.AdeskSyncService.autoSince(cfg);
            ArrayNode st = r.putArray("auditStates");
            for (MsAuditReader.MsAdjState x : MsAuditReader.states(events, auditSince)) {
                ObjectNode o = st.addObject().put("kind", x.cash() ? "касса" : "ҳисоб").put("number", x.number())
                        .put("date", LocalDate.MIN.equals(x.date()) ? "" : x.date().format(DF)).put("sumSom", x.sumTiyin() / 100.0)
                        .put("consistent", x.consistent()).put("deleted", x.deleted()).put("createdSince", x.createdSince());
                if (x.changeSince() != null) o.put("changeSinceSom", x.changeSince() / 100.0);
            }
            r.put("auditSince", auditSince == null ? "" : auditSince.toString());
            // 🤖 avtomat 📝 holati va oxirgi to'liq sinxronning korrektirovka bosqichi eslatmalari (lastRun har 10 daqiqada almashadi)
            r.put("autoMode", cfg.autoAdj() == null ? "off" : cfg.autoAdj());
            r.put("lastAdjustmentStep", cfg.get(AdeskConfig.AUTO_ADJ_LOG).orElse(""));
            String org = a.path("org").asText("").trim();
            if (!org.isEmpty()) r.set("moneyDays", moneyDays(org, date(a, "from", cfg.start()), date(a, "to", cfg.today())));
            String docPath = a.path("doc").asText("").trim();
            if (!docPath.isEmpty()) {
                // faqat ikki korrektirovka turi: ro'yxat (?limit=N) yoki id — boshqa MoySklad yo'li bu vosita orqali o'qilmaydi
                if (!docPath.matches("entity/(cashboxadjustment|accountadjustment)(/[0-9a-f-]{36})?(\\?limit=\\d{1,2})?"))
                    throw new McpToolException("doc: faqat entity/cashboxadjustment yoki entity/accountadjustment (…?limit=N yoki …/<id>)");
                ObjectNode d = r.putObject("docProbe").put("path", docPath);
                try {
                    MsAuditReader.MsAdjDoc doc = audit.document(docPath);
                    d.put("number", doc.number()).put("moment", doc.moment() == null ? "" : doc.moment().format(dtf));
                    if (doc.sumTiyin() != null) d.put("sumSom", doc.sumTiyin() / 100.0);
                    d.set("fields", om.valueToTree(doc.fields()));
                    d.set("refs", om.valueToTree(doc.refs()));
                    d.put("raw", doc.raw());
                } catch (Exception ex) {
                    d.put("error", String.valueOf(ex.getMessage()));
                }
            }
            r.put("summary", events.isEmpty() ? "MoySklad audit'ida " + fmt(cfg.start()) + " dan beri korrektirovka yo'q"
                    : events.size() + " ta korrektirovka hodisasi (" + fmt(cfg.start()) + " dan beri)");
            return r;
        });
    }

    /**
     * 2026-12-04 (sinov): bitta firma bo'yicha kunlik «MoySklad pul harakati − botning pul hujjatlari». Qoldiq ≠ 0 kun — hujjatsiz harakat
     * (korrektirovka) bo'lishi mumkin. MoySklad kuni Moskva, bot hujjati Toshkent sanasi bilan — yarim tun atrofidagi hujjat qo'shni kunlarda
     * +x/−x beradi, cum (yig'ma qoldiq) esa faqat haqiqiy hujjatsiz harakatda siljiydi. Hisoblash serverda emas — xom ko'rsatiladi.
     */
    private ObjectNode moneyDays(String orgArg, LocalDate from, LocalDate to) throws McpToolException {
        if (to.isBefore(from) || from.plusDays(100).isBefore(to)) throw new McpToolException("from–to oralig'i 1–100 kun bo'lsin");
        List<AdeskMsReader.MsOrg> orgs = msr.orgs();
        String q = orgArg.toLowerCase(java.util.Locale.ROOT);
        List<AdeskMsReader.MsOrg> hit = orgs.stream().filter(o -> o.id().equals(orgArg)
                || (o.name() != null && o.name().toLowerCase(java.util.Locale.ROOT).contains(q))).toList();
        if (hit.size() != 1)
            throw new McpToolException((hit.isEmpty() ? "Yuridik shaxs topilmadi: " : "Bir nechta mos keldi: ") + orgArg + "; bor: "
                    + String.join(", ", (hit.isEmpty() ? orgs : hit).stream().map(AdeskMsReader.MsOrg::name).toList()));
        AdeskMsReader.MsOrg o = hit.get(0);
        AdeskMsReader.MoneyPlot plot = msr.moneyPlot(o.id(), from, to);
        Map<LocalDate, Long> ms = new java.util.TreeMap<>(), bot = new java.util.TreeMap<>();
        for (AdeskMsReader.MoneyDay d : plot.days()) ms.merge(d.day(), d.creditTiyin() - d.debitTiyin(), Long::sum);
        for (AdeskMsReader.MsMoneyDoc d : msr.moneyDocs(from, to, null, msr.currencies()))
            if (d.applicable() && o.id().equals(d.orgId())) bot.merge(d.date(), d.signedTiyin(), Long::sum);
        java.util.TreeSet<LocalDate> days = new java.util.TreeSet<>(ms.keySet());
        days.addAll(bot.keySet());
        ObjectNode m = om.createObjectNode();
        m.put("org", o.name()).put("from", fmt(from)).put("to", fmt(to))
                .put("note", "day = MoySklad day (Moscow) for msNet, Tashkent date for botNet; residual = msNet − botNet; cum = running residual");
        ArrayNode out = m.putArray("days"), res = m.putArray("residualDays");
        long cum = 0;
        for (LocalDate day : days) {
            long msNet = ms.getOrDefault(day, 0L), botNet = bot.getOrDefault(day, 0L), residual = msNet - botNet;
            cum += residual;
            if (msNet == 0 && botNet == 0) continue;
            out.addObject().put("day", fmt(day)).put("msNetSom", msNet / 100.0).put("botNetSom", botNet / 100.0)
                    .put("residualSom", residual / 100.0).put("cumSom", cum / 100.0);
            if (residual != 0) res.add(fmt(day));
        }
        m.put("plotRaw", plot.raw());
        return m;
    }

    @Bean McpTool adeskAccountBalances() {
        return tool("adesk_account_balances", "Current balance of every account in MoySklad and Adesk side by side, plus Adesk accounts that are "
                + "not linked to any MoySklad account (msAccountKey/adeskAccountId values for link_account).", schema(), true, false, (a, p) -> {
            Map<String, Long> ms = msr.balancesTiyin();
            Map<Long, AdAccount> adAcc = new HashMap<>();
            ad.bankAccounts().forEach(x -> adAcc.put(x.id(), x));
            ObjectNode r = om.createObjectNode();
            ArrayNode rows = r.putArray("accounts");
            Set<Long> linked = new HashSet<>();
            int diffs = 0;
            for (AdeskLink l : repo.findByKind(ACCOUNT)) {
                if (!AdeskSyncService.linked(l)) continue;
                linked.add(l.getAdeskId());
                AdAccount x = adAcc.get(l.getAdeskId());
                long msv = ms.getOrDefault(l.getMsKey(), 0L);
                long adv = x == null || x.amount() == null ? 0 : AdeskSyncService.tiyin(x.amount());
                if (msv != adv) diffs++;
                rows.addObject().put("name", nz(l.getName())).put("msAccountKey", l.getMsKey()).put("adeskAccountId", l.getAdeskId())
                        .put("moySkladSom", msv / 100.0).put("adeskSom", adv / 100.0).put("diffSom", (msv - adv) / 100.0);
            }
            ArrayNode un = r.putArray("unlinkedAdeskAccounts");
            for (AdAccount x : adAcc.values())
                if (!linked.contains(x.id()) && !"closed".equalsIgnoreCase(x.status()))
                    un.addObject().put("adeskAccountId", x.id()).put("name", x.name()).put("adeskSom", x.amount() == null ? 0 : x.amount().doubleValue());
            ArrayNode unMs = r.putArray("unlinkedMoySkladAccounts");
            Set<String> linkedMs = new HashSet<>();
            for (AdeskLink l : repo.findByKind(ACCOUNT)) if (AdeskSyncService.linked(l)) linkedMs.add(l.getMsKey());
            ms.forEach((k, v) -> { if (!linkedMs.contains(k)) unMs.addObject().put("msAccountKey", k).put("moySkladSom", v / 100.0); });
            r.put("summary", rows.size() + " ta bog'langan hisob, " + diffs + " tasida farq; bog'lanmagan: Adesk " + un.size() + ", MoySklad " + unMs.size());
            return r;
        });
    }

    @Bean McpTool adeskFixPreview() {
        ObjectNode s = required(schema("action", "string", "resync | remove_adesk_record | relink | align | link_account | run_sync",
                "target", "object", "Usually the fixTarget from adesk_find_differences. resync {docs:[{entity,id}]}; remove_adesk_record "
                        + "{transactions:[ids]} or {commitments:[ids]}; relink {entity,msId,adeskId}; align {entity,msId,direction:'adesk_to_ms'}; "
                        + "link_account {msAccountKey,adeskAccountId,adeskAccountName}; run_sync {full:boolean}",
                "params", "object", "Optional extra parameters"), "action", "target");
        return tool("adesk_fix_preview", "Prepare a fix WITHOUT changing anything: returns fixId and the exact list of changes (system, record, "
                + "old -> new). Show the changes to the user. At most 50 records per fix.", s, true, false, (a, p) -> {
            AdeskFixService.FixView v = fixes.preview(a.path("action").asText(""), a.path("target"), a.has("params") ? a.path("params") : null, p);
            ObjectNode r = viewJson(v);
            r.put("summary", "Tuzatish #" + v.fixId() + " tayyor (" + v.changes().size() + " ta o'zgarish). Userga ko'rsating; rozi bo'lsa adesk_fix_apply.");
            return r;
        });
    }

    @Bean McpTool adeskFixApply() {
        ObjectNode s = required(schema("fixId", "string", "fixId from adesk_fix_preview"), "fixId");
        return tool("adesk_fix_apply", "Ask the SuperAdmin to approve a previewed fix in Telegram. Nothing changes until they tap the approve "
                + "button in Telegram; the fix then runs and the result is written to the same Telegram message. Poll adesk_fix_status "
                + "(PENDING -> APPLIED / FAILED / REJECTED / EXPIRED after 15 min).", s, false, true, (a, p) -> {
            AdeskFixService.FixView v = fixes.requestApply(a.path("fixId").asText(""), p);
            ObjectNode r = viewJson(v);
            r.put("summary", "Telegram'da tasdiqlang: bot sizga «✅ Tasdiqlash» tugmali xabar yubordi. Holatni adesk_fix_status bilan tekshiring.");
            return r;
        });
    }

    @Bean McpTool adeskFixStatus() {
        ObjectNode s = required(schema("fixId", "string", "fixId"), "fixId");
        return tool("adesk_fix_status", "Status and result of a fix: PREVIEW, PENDING (waiting for Telegram approval), APPROVED (running), "
                + "APPLIED, FAILED, REJECTED, EXPIRED.", s, true, false, (a, p) -> {
            AdeskFixService.FixView v = fixes.status(a.path("fixId").asText(""));
            ObjectNode r = viewJson(v);
            r.put("summary", "Tuzatish #" + v.fixId() + ": " + v.status() + (v.result() == null ? "" : " — " + v.result()));
            return r;
        });
    }

    /** Testlar va ro'yxat tartibi uchun. */
    List<McpTool> all() {
        return List.of(adeskStatus(), adeskCheck(), adeskFindDifferences(), adeskErrors(), adeskDocument(), adeskAccountBalances(),
                adeskFixPreview(), adeskFixApply(), adeskFixStatus(), adeskMsCorrections());
    }

    /* ==================== JSON ==================== */

    private ObjectNode diffJson(Diff d) {
        ObjectNode o = om.createObjectNode();
        o.put("kind", d.kind().name());
        if (d.entity() != null) o.put("document", RU.getOrDefault(d.entity(), d.entity())).put("entity", d.entity());
        if (d.msId() != null) o.put("msId", d.msId()).put("msNumber", d.msNumber()).put("msDate", fmt(d.msDate()))
                .put("msSom", d.msTiyin() == null ? 0 : d.msTiyin() / 100.0);
        ArrayNode ids = o.putArray("adeskIds");
        d.adeskIds().forEach(ids::add);
        if (d.adDate() != null) o.put("adeskDate", fmt(d.adDate()));
        if (d.adTiyin() != null) o.put("adeskSom", d.adTiyin() / 100.0);
        o.put("account", nz(d.account())).put("counterparty", nz(d.counterparty()));
        o.put("cause", d.cause()).put("evidence", nz(d.evidence())).put("fixAction", d.fixAction());
        o.set("fixTarget", d.fixTarget());
        return o;
    }

    private ObjectNode docJson(String entity, String msId) {
        ObjectNode o = om.createObjectNode().put("entity", entity).put("document", RU.getOrDefault(entity, entity)).put("msId", msId);
        boolean money = AdeskMsReader.MONEY_ENTITIES.contains(entity);
        if (money) msr.moneyDoc(entity, msId).ifPresent(m -> o.put("number", m.number()).put("date", fmt(m.date())).put("som", m.sumTiyin() / 100.0)
                .put("applicable", m.applicable()).put("description", m.description()).put("updated", String.valueOf(m.updated())));
        else msr.goodsDoc(entity, msId).ifPresent(g -> o.put("number", g.number()).put("date", fmt(g.date())).put("som", g.sumTiyin() / 100.0)
                .put("applicable", g.applicable()).put("state", g.state()).put("description", g.description()));
        if (!o.has("number")) o.put("moySkladMissing", true);
        Optional<AdeskLink> l = repo.findByKindAndMsKey(money ? MONEY : COMMIT, msId);
        if (l.isPresent()) {
            AdeskLink x = l.get();
            o.putObject("link").put("status", x.getStatus()).put("adeskId", x.getAdeskId() == null ? 0 : x.getAdeskId()).put("origin", x.getOrigin())
                    .put("error", nz(x.getError())).put("updatedAt", String.valueOf(x.getUpdatedAt()));
            if (money && x.getAdeskId() != null) {
                Optional<AdTx> t = ad.transaction(x.getAdeskId());
                if (t.isPresent()) o.putObject("adesk").put("id", t.get().id()).put("date", fmt(t.get().date()))
                        .put("som", Math.abs(t.get().signedTiyin()) / 100.0).put("account", nz(t.get().accountName()))
                        .put("description", nz(t.get().description())).put("transfer", t.get().transfer());
                else o.put("adeskMissing", true);
            }
        } else o.putNull("link");
        ArrayNode h = o.putArray("history");
        for (MsAuditEvent e : audit.history(entity, msId).stream().limit(15).toList())
            h.addObject().put("at", e.at() == null ? "" : e.at().format(DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm")))
                    .put("user", e.user()).put("bot", MsAuditReader.botSource(e)).put("event", e.event()).put("diff", e.diff());
        return o;
    }

    private ObjectNode viewJson(AdeskFixService.FixView v) {
        ObjectNode r = om.createObjectNode();
        r.put("fixId", v.fixId()).put("action", v.action()).put("status", v.status());
        ArrayNode ch = r.putArray("changes");
        v.changes().forEach(ch::add);
        if (v.result() != null) r.put("result", v.result());
        if (v.expiresAt() != null) r.put("expiresAt", v.expiresAt().toString());
        return r;
    }

    private static String suggestion(String reason) {
        String s = reason.toLowerCase();
        if (s.contains("bog'lanmagan")) return "link_account (hisobni bog'lash)";
        if (s.contains("kontragent")) return "manual: MoySklad'da kontragentni to'g'rilang, keyin resync";
        return "resync";
    }

    private LocalDate date(JsonNode a, String field, LocalDate def) throws McpToolException {
        String v = a.path(field).asText("");
        if (v.isBlank()) return def;
        try { return LocalDate.parse(v); }
        catch (Exception e) { throw new McpToolException(field + " formati yyyy-MM-dd bo'lishi kerak: " + v); }
    }

    private static String fmt(LocalDate d) { return d == null ? "" : d.format(DF); }

    private static String nz(String s) { return s == null ? "" : s; }
}
