package uz.kassa.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import uz.kassa.service.adesk.AdeskDryRunJob;
import uz.kassa.service.adesk.AdeskDryRunService;
import uz.kassa.service.adesk.dryrun.DryRunLogic.Row;

import java.time.format.DateTimeFormatter;
import java.util.List;

/**
 * 🧪 MCP «adesk_dry_run»: DRY RUN'ni fonda boshlaydi va natijani sahifalab beradi. Faqat o'qiydi: MoySklad va Adesk'da hech narsa
 * o'zgarmaydi; tayyor Excel SuperAdmin'larga Telegram'da yuboriladi.
 */
@Configuration
public class AdeskDryRunMcpTool {

    static final int PAGE = 100;
    private static final DateTimeFormatter DF = DateTimeFormatter.ofPattern("dd.MM.yyyy");

    @Bean
    McpTool adeskDryRun(AdeskDryRunJob job, ObjectMapper om) {
        ObjectNode schema = om.createObjectNode().put("type", "object");
        ObjectNode props = schema.putObject("properties");
        props.putObject("start").put("type", "boolean").put("description", "Start a new dry run (1-10 minutes, in the background)");
        props.putObject("err").put("type", "integer").put("description", "Only rows of this task error number (1-8)");
        props.putObject("action").put("type", "string").put("description",
                "Only rows with this action: яратилади | ўзгаради | ўчирилади | сабаби топилсин | текширилсин | тасдиқлансин | ўзгармайди");
        props.putObject("offset").put("type", "integer").put("description", "Skip this many matching rows (pages of 100)");
        schema.put("additionalProperties", false);
        ObjectNode ann = om.createObjectNode().put("readOnlyHint", true);
        return new McpTool() {
            public String name() { return "adesk_dry_run"; }
            public String description() {
                return "DRY RUN of the planned Adesk <-> MoySklad repair: reads both systems and lists what WOULD be created, changed, "
                        + "deleted or investigated (task errors 1-8), with document number, date, organization, counterparty, sum and reason. "
                        + "Changes nothing in MoySklad or Adesk. start=true begins a background run; then call again (without start) to read "
                        + "the state, summary and rows (100 per page, filter by err/action, page with offset). The full Excel goes to the "
                        + "SuperAdmin in Telegram.";
            }
            public ObjectNode inputSchema() { return schema; }
            public ObjectNode annotations() { return ann; }
            public JsonNode call(JsonNode a, McpPrincipal p) throws McpToolException {
                ObjectNode r = om.createObjectNode();
                if (a.path("start").asBoolean(false)) {
                    try { r.put("started", job.start()); }
                    catch (IllegalStateException e) { throw new McpToolException(e.getMessage()); }
                }
                AdeskDryRunJob.State st = job.state();
                if (st != null) {
                    r.putObject("job").put("running", st.running()).put("stage", st.stage() == null ? "" : st.stage())
                            .put("startedAt", String.valueOf(st.startedAt()))
                            .put("finishedAt", st.finishedAt() == null ? "" : st.finishedAt().toString())
                            .put("error", st.error() == null ? "" : st.error());
                }
                AdeskDryRunService.Result res = job.result();
                if (res == null) {
                    r.put("summary", st == null ? "DRY RUN hali yurmagan — start=true bilan boshlang"
                            : st.running() ? "DRY RUN yurmoqda (bosqich: " + st.stage() + ") — 1–2 daqiqadan keyin qayta so'rang"
                            : "Natija yo'q: " + (st.error() == null ? "" : st.error()));
                    return r;
                }
                r.put("builtAt", res.builtAt().toString());
                ArrayNode sum = r.putArray("report");
                res.summary().forEach(sum::add);
                r.set("counts", om.valueToTree(res.countsByErrAndAction()));
                int err = a.path("err").asInt(0);
                String action = a.path("action").asText("");
                int offset = Math.max(0, a.path("offset").asInt(0));
                List<Row> rows = res.rows().stream()
                        .filter(x -> err == 0 || x.err() == err)
                        .filter(x -> action.isBlank() || x.action().uz.equals(action))
                        .toList();
                r.put("matching", rows.size());
                ArrayNode arr = r.putArray("rows");
                rows.stream().skip(offset).limit(PAGE).forEach(x -> arr.addObject()
                        .put("err", x.err()).put("action", x.action().uz).put("docType", nz(x.docType())).put("number", nz(x.number()))
                        .put("date", x.date() == null ? "" : x.date().format(DF)).put("org", nz(x.org())).put("counterparty", nz(x.counterparty()))
                        .put("som", x.sumTiyin() / 100.0).put("reason", nz(x.reason())).put("msId", nz(x.msId())).put("adeskId", nz(x.adeskId())));
                r.put("summary", res.rows().size() + " ta qator; " + rows.size() + " tasi filtrga mos, " + offset + " dan " + arr.size() + " tasi"
                        + (job.running() ? " · ⏳ yangi DRY RUN yurmoqda" : ""));
                return r;
            }
        };
    }

    private static String nz(String s) { return s == null ? "" : s; }
}
