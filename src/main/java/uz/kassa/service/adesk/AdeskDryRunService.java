package uz.kassa.service.adesk;

import com.fasterxml.jackson.databind.JsonNode;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import uz.kassa.domain.AdeskLink;
import uz.kassa.repo.AdeskLinkRepo;
import uz.kassa.service.adesk.AdeskClient.AdCommit;
import uz.kassa.service.adesk.AdeskDiffService.Diff;
import uz.kassa.service.adesk.AdeskMsReader.MsGoodsDoc;
import uz.kassa.service.adesk.AdeskMsReader.MsMoneyDoc;
import uz.kassa.service.adesk.AdeskMsReader.MsPos;
import uz.kassa.service.adesk.dryrun.DryRunLogic;
import uz.kassa.service.adesk.dryrun.DryRunLogic.Action;
import uz.kassa.service.adesk.dryrun.DryRunLogic.Row;
import uz.kassa.service.moysklad.MoySkladClient;
import uz.kassa.webapp.ExcelReportService.SheetDef;

import java.math.BigDecimal;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.YearMonth;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.function.Consumer;

import static uz.kassa.domain.AdeskLink.*;

/**
 * 🧪 DRY RUN (2026-12-24, user vazifasi «МойСклад → Adesk синхронини тузат», 1-PR): MoySklad va Adesk'ni FAQAT O'QIYDI va
 * «nima yaratiladi / o'zgaradi / o'chiriladi / sababi topilsin» ro'yxatini summa va hujjat raqami bilan chiqaradi. Hech qanday
 * yozuv, o'chirish yoki sozlama o'zgarishi yo'q: bu klassda AdeskClient'ning faqat o'qiydigan usullari (transactionsRaw,
 * commitments) va MoySklad GET so'rovlari chaqiriladi, AdeskLinkRepo'dan faqat o'qiladi.
 *
 * Bo'limlar (vazifadagi xato raqamlari):
 *  1 — 31.08 holatidagi boshlang'ich qarzlar (MoySklad «Взаиморасчеты», report/counterparty, momentTo = davr boshi);
 *  2 — «Корректировка взаиморасчётов» (counterpartyadjustment);
 *  3 — списание / оприходование va xaridor qaytarishi;
 *  4 — ikki tomonda mos kelmaydigan hujjatlar (AdeskDiffService bilan bir xil qoidalar);
 *  5 — xarajat/dividend operatsiyasida qarz ham yozilgan («Учитывать в обязательствах»), podotchet alohida;
 *  6 — qoldiqdan ko'p jo'natilgan tovarlar;
 *  7 — yetkazuvchi qarzi omborga kirgan tovardan ko'p (oylik va hujjatma-hujjat);
 *  8 — eski «Корректировка остатков» yozuvlari («сабаби топилсин», o'chirilmaydi).
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class AdeskDryRunService {

    private final AdeskConfig cfg;
    private final AdeskMsReader msr;
    private final MoySkladClient ms;
    private final AdeskClient ad;
    private final AdeskLinkRepo repo;
    private final AdeskDiffService diff;

    /** Qarz hosil qiladigan (to'g'ri) moddalar, vergul bilan — sozlamada o'zgartirish mumkin. Ulardan tashqari moddalar — 5-xato. */
    public static final String DEBT_CATS = "adesk.dryRun.debtCats";
    static final List<String> DEFAULT_DEBT_CATS = List.of("Закупка товаров", "Возврат", "Выдача / возврат займа", "Birja zalogi",
            "Перемещение", "Выручка");
    static final String PODOTCHET_CAT = "Закупка товаров";

    /** Vazifada berilgan qiymatlar — natija shular bilan solishtiriladi (usul to'g'riligini tekshirish uchun). */
    static final long EXPECT_OPENING = -334_076_739_062L;
    static final Map<YearMonth, Long> EXPECT_E5 = Map.of(YearMonth.of(2026, 10), 35_174_821_000L, YearMonth.of(2026, 11), 25_096_850_677L);
    static final Map<YearMonth, Long> EXPECT_E7 = Map.of(YearMonth.of(2026, 10), 20_105_000_681L, YearMonth.of(2026, 11), 21_236_575_559L);

    static final DateTimeFormatter DF = DateTimeFormatter.ofPattern("dd.MM.yyyy");
    static final String[] COLS = {"Хато", "Амал", "Ҳужжат тури", "Рақам", "Сана", "Ташкилот", "Контрагент", "Сумма (сўм)", "Сабаб",
            "MoySklad ID", "Adesk ID"};

    public record Result(List<Row> rows, List<SheetDef> sheets, List<String> summary, Instant builtAt) {
        public Map<String, Long> countsByErrAndAction() {
            Map<String, Long> m = new TreeMap<>();
            for (Row r : rows) m.merge(r.err() + " · " + r.action().uz, 1L, Long::sum);
            return m;
        }
    }

    /** Bir yurishdagi o'qilgan ma'lumot (faqat xotirada). */
    private static final class Ctx {
        LocalDate start, today;
        final Map<String, String> orgs = new HashMap<>();          // MoySklad tashkilot id → qisqa nom
        final Map<String, String> agents = new HashMap<>();        // kontragent/xodim/tashkilot id → nom
        final Map<String, String> employees = new LinkedHashMap<>();
        final Map<String, String> currencies = new HashMap<>();
        final Map<String, MsMoneyDoc> money = new HashMap<>();
        final Map<String, List<MsGoodsDoc>> goods = new LinkedHashMap<>();
        final Map<Long, String> accountOrg = new HashMap<>();      // Adesk hisob id → MoySklad tashkilot id
        final Map<Long, AdeskLink> commitLinks = new HashMap<>();  // Adesk majburiyat id → bog'lanish
        final List<AdCommit> commits = new ArrayList<>();
        final List<Row> rows = new ArrayList<>();
        final List<String> summary = new ArrayList<>();
        final List<SheetDef> extra = new ArrayList<>();
    }

    /** Asosiy yurish. stage — bosqich nomi (MCP holati uchun). Biror bo'lim o'qilmasa — qolganlari davom etadi, xulosada yoziladi. */
    public Result run(Consumer<String> stage) {
        Ctx c = new Ctx();
        c.start = cfg.start();
        c.today = cfg.today();
        LocalDate end = cfg.effectiveEnd();
        if (end != null && end.isBefore(c.today)) c.today = end;
        c.summary.add("🧪 DRY RUN · давр " + c.start.format(DF) + " – " + c.today.format(DF) + " · ҳеч нарса ўзгартирилмади");

        stage.accept("маълумотномалар");
        section(c, "маълумотномалар", () -> loadRefs(c));
        stage.accept("пул ҳужжатлари");
        section(c, "МойСклад пул ҳужжатлари", () -> { for (MsMoneyDoc d : msr.moneyDocs(c.start, c.today, null, c.currencies)) c.money.put(d.id(), d); });
        stage.accept("товар ҳужжатлари");
        List<String> goodsTypes = new ArrayList<>(List.of("supply", "demand", "salesreturn", "purchasereturn", "loss", "enter"));
        if (cfg.retail()) goodsTypes.addAll(List.of("retaildemand", "retailsalesreturn"));
        for (String e : goodsTypes)
            section(c, "МойСклад " + e, () -> c.goods.put(e, msr.goodsDocs(e, c.start, c.today, null)));
        stage.accept("Adesk начислениелари");
        section(c, "Adesk начислениелари", () -> c.commits.addAll(ad.commitments(c.start, c.today)));

        stage.accept("1 · бошланғич қарзлар");
        section(c, "1-хато", () -> openingDebts(c));
        stage.accept("2 · корректировка взаиморасчётов");
        section(c, "2-хато", () -> counterpartyAdjustments(c));
        stage.accept("3 · списание ва қайтаришлар");
        section(c, "3-хато", () -> lossEnterReturns(c));
        stage.accept("4 · ҳужжатлар фарқи");
        section(c, "4-хато", () -> documentDiffs(c, stage));
        stage.accept("5, 8 · Adesk операциялари");
        section(c, "5- ва 8-хато", () -> transactions(c));
        stage.accept("6 · қолдиқдан кўп жўнатиш");
        section(c, "6-хато", () -> oversold(c));
        stage.accept("7 · етказувчи қарзи ва омбор");
        section(c, "7-хато", () -> supplierGap(c));

        List<SheetDef> sheets = new ArrayList<>();
        List<Object[]> sum = new ArrayList<>();
        for (String s : c.summary) sum.add(new Object[]{s});
        sheets.add(new SheetDef("Хулоса", new String[]{"Хулоса"}, sum));
        List<Object[]> all = new ArrayList<>();
        for (Row r : c.rows) all.add(cells(r));
        sheets.add(new SheetDef("Амаллар", COLS, all));
        sheets.addAll(c.extra);
        return new Result(List.copyOf(c.rows), sheets, List.copyOf(c.summary), Instant.now());
    }

    @FunctionalInterface private interface Step { void run() throws Exception; }

    private void section(Ctx c, String name, Step s) {
        try { s.run(); }
        catch (Exception e) {
            c.summary.add("⚠️ " + name + " ўқилмади: " + e.getMessage());
            log.warn("Adesk DRY RUN: {} — {}", name, e.toString());
        }
    }

    /* ==================== ma'lumotnomalar ==================== */

    private void loadRefs(Ctx c) {
        c.currencies.putAll(msr.currencies());
        for (AdeskMsReader.MsOrg o : msr.orgs()) {
            c.orgs.put(o.id(), o.shortName());
            c.agents.put(o.id(), o.shortName());
        }
        c.employees.putAll(msr.employees());
        c.agents.putAll(c.employees);
        for (AdeskMsReader.MsCounterparty p : msr.counterparties(null)) c.agents.put(p.id(), p.name());
        for (AdeskLink l : repo.findByKind(ACCOUNT))
            if (l.getAdeskId() != null && l.getMsKey() != null) c.accountOrg.put(l.getAdeskId(), l.getMsKey().split(":")[0]);
        for (AdeskLink l : repo.findByKind(COMMIT)) if (l.getAdeskId() != null) c.commitLinks.put(l.getAdeskId(), l);
        List<Object[]> emp = new ArrayList<>();
        c.employees.forEach((id, name) -> emp.add(new Object[]{name, id}));
        c.extra.add(new SheetDef("Ходимлар (МойСклад)", new String[]{"Ходим", "MoySklad ID"}, emp));
        c.summary.add("ℹ️ Ходимлар МойСклад «Сотрудник» маълумотидан: " + c.employees.size() + " та (исм бўйича тахмин қилинмади)");
    }

    /* ==================== 1: boshlang'ich qarzlar ==================== */

    private void openingDebts(Ctx c) {
        String moment = ms.filterTime(c.start.atStartOfDay());
        long total = 0;
        int n = 0;
        for (JsonNode r : ms.listAll("report/counterparty?limit=1000&momentTo=" + enc(moment), 100)) {
            long bal = Math.round(r.path("balance").asDouble(0));
            if (bal == 0) continue;
            String id = ms.idOf(r.path("counterparty"));
            String name = r.path("counterparty").path("name").asText(c.agents.getOrDefault(id, id));
            String type = DryRunLogic.commitType(bal);
            c.rows.add(new Row(1, Action.CREATE, "Бошланғич қарз → начисление «" + type + "», лойиҳасиз", "",
                    c.start.minusDays(1), "— (ташкилот кесими аниқланмаган)", name, bal,
                    bal < 0 ? "контрагент бизга қарз (МойСклад, " + c.start.format(DF) + " 00:00)" : "биз қарзмиз (МойСклад, " + c.start.format(DF) + " 00:00)",
                    id, ""));
            total += bal;
            n++;
        }
        c.summary.add("1️⃣ Бошланғич қарзлар: " + n + " та контрагент, соф " + DryRunLogic.som(total) + " · вазифада "
                + DryRunLogic.som(EXPECT_OPENING) + (total == EXPECT_OPENING ? " ✅ тенг" : " ⚠️ тенг эмас — усул текширилсин"));
        // Adesk'da davr boshigacha bo'lgan majburiyatlar — takror yaratilmasin
        int before = 0;
        for (AdCommit a : ad.commitments(LocalDate.of(2020, 1, 1), c.start.minusDays(1))) {
            before++;
            c.rows.add(new Row(1, Action.CHECK, "Adesk начислениеси (" + (a.type() == 2 ? "out" : "in") + ")", "#" + a.id(), a.date(),
                    "", "", signedCommit(a), "Adesk'да " + c.start.format(DF) + " гача начисление бор — бошланғич қарз билан такрорланмасин · "
                    + nz(a.description()), "", String.valueOf(a.id())));
        }
        if (before > 0) c.summary.add("   Adesk'да " + c.start.format(DF) + " гача " + before + " та начисление бор — «текширилсин»");
    }

    /* ==================== 2: Корректировка взаиморасчётов ==================== */

    private void counterpartyAdjustments(Ctx c) {
        long total = 0;
        int n = 0;
        Map<String, Long> byAgent = new TreeMap<>();
        Set<String> fields = new TreeSet<>();
        for (JsonNode r : ms.listAll("entity/counterpartyadjustment?limit=1000&filter=" + enc(period(c.start, c.today)), 100)) {
            if (fields.isEmpty()) r.fieldNames().forEachRemaining(fields::add);
            if (!r.path("applicable").asBoolean(true)) continue;
            long sum = Math.round(r.path("sum").asDouble(0));
            String agent = ms.idOf(r.path("agent"));
            String name = c.agents.getOrDefault(agent, agent);
            String type = DryRunLogic.commitType(sum);
            LocalDate d = date(r);
            c.rows.add(new Row(2, Action.CREATE, "Корректировка взаиморасчётов → начисление «" + type + "», лойиҳасиз",
                    r.path("name").asText(""), d, c.orgs.getOrDefault(ms.idOf(r.path("organization")), ""), name, sum,
                    "Adesk'га ўтмаган (синхрон бу ҳужжат турини ўқимайди)", r.path("id").asText(""), ""));
            byAgent.merge(name, sum, Long::sum);
            total += sum;
            n++;
        }
        c.summary.add("2️⃣ Корректировка взаиморасчётов: " + n + " та, соф " + DryRunLogic.som(total)
                + " · ишора қоидаси: «sum» майдони ишораси билан олинди — Пешку ХТБ мисолида −329 129 200 чиқиши керак"
                + (fields.isEmpty() ? "" : " · майдонлар: " + String.join(", ", fields)));
        List<Object[]> rows = new ArrayList<>();
        byAgent.forEach((k, v) -> rows.add(new Object[]{k, v / 100.0}));
        c.extra.add(new SheetDef("2 · Контрагент бўйича", new String[]{"Контрагент", "Соф сумма (сўм)"}, rows));
    }

    /* ==================== 3: списание, оприходование, qaytarishlar ==================== */

    private void lossEnterReturns(Ctx c) {
        for (String e : List.of("loss", "enter")) {
            long total = 0;
            int n = 0;
            for (MsGoodsDoc d : c.goods.getOrDefault(e, List.of())) {
                if (!d.applicable()) continue;
                long v = goodsValue(d);
                long signed = "loss".equals(e) ? -v : v;
                c.rows.add(new Row(3, Action.CHECK, "loss".equals(e) ? "Списание" : "Оприходование", d.number(), d.date(),
                        c.orgs.getOrDefault(d.orgId(), ""), "", signed,
                        "Adesk'га ўтмаган; Adesk API'да товарни ҳисобдан чиқариш/кирим қилиш усули расмий ҳужжатда тасдиқланмаган — "
                                + d.positions().size() + " та қатор", d.id(), ""));
                total += signed;
                n++;
            }
            c.summary.add("3️⃣ " + ("loss".equals(e) ? "Списание" : "Оприходование") + ": " + n + " та, " + DryRunLogic.som(total));
        }
        String mode = cfg.returnsMode();
        int n = 0, missing = 0;
        for (MsGoodsDoc d : c.goods.getOrDefault("salesreturn", List.of())) {
            if (!d.applicable() || d.sumTiyin() <= 0) continue;
            n++;
            AdeskLink l = repo.findByKindAndMsKey(COMMIT, d.id()).orElse(null);
            boolean ok = l != null && AdeskSyncService.linked(l);
            String why = !ok ? "Adesk'га ўтмаган ёки боғланмаган"
                    : AdeskConfig.RET_SUM.equals(mode) ? "Adesk'га позициясиз (фақат манфий сумма) ўтган — товар Adesk омборига қайтмаган"
                    : AdeskConfig.RET_PRICE.equals(mode) ? "Adesk'га «out» (манфий нарх) бўлиб ўтган — омбор кўпайдими ёки камайдими, текширилсин"
                    : null;
            if (why == null) continue;
            if (!ok) missing++;
            c.rows.add(new Row(3, Action.CHECK, "Возврат покупателя", d.number(), d.date(), c.orgs.getOrDefault(d.orgId(), ""),
                    c.agents.getOrDefault(d.agentId(), ""), d.sumTiyin(), why, d.id(), l == null || l.getAdeskId() == null ? "" : String.valueOf(l.getAdeskId())));
        }
        c.summary.add("   Возврат покупателя: " + n + " та, режим «" + mode + "», боғланмагани " + missing + " та");
    }

    /* ==================== 4: hujjatlar farqi ==================== */

    private void documentDiffs(Ctx c, Consumer<String> stage) {
        AdeskDiffService.DiffReport rep = diff.compute(c.start, c.today, st -> stage.accept("4 · " + st));
        Map<String, Integer> by = new TreeMap<>();
        for (Diff d : rep.diffs()) {
            Action a;
            String why = nz(d.cause());
            switch (d.kind()) {
                case ADESK_ONLY, DUPLICATE -> a = Action.DELETE;
                case AMOUNT_OR_DATE -> a = Action.UPDATE;
                case NOT_COUNTED_IN_MS -> a = Action.CHECK;
                default -> {
                    AdeskLink l = d.msId() == null ? null : linkOf(d.msId());
                    if (l != null && DELETED.equals(l.getStatus())) {
                        a = Action.KEEP;
                        why = "Adesk'дан қўлда ўчирилган — қайта яратилмайди (тасдиқлансин) · " + why;
                    } else if ("wait".equals(d.fixAction())) a = Action.CHECK;
                    else a = Action.CREATE;
                }
            }
            by.merge(d.kind().name() + " → " + a.uz, 1, Integer::sum);
            long sum = d.msTiyin() != null ? d.msTiyin() : d.adTiyin() != null ? d.adTiyin() : 0;
            LocalDate dt = d.msDate() != null ? d.msDate() : d.adDate();
            c.rows.add(new Row(4, a, d.entity() == null ? "Adesk ёзуви" : AdeskSyncService.ruName(d.entity()), nz(d.msNumber()), dt,
                    nz(d.account()), nz(d.counterparty()), sum, why + (d.evidence() == null || d.evidence().isBlank() ? "" : " · " + d.evidence()),
                    nz(d.msId()), d.adeskIds() == null ? "" : joinIds(d.adeskIds())));
        }
        c.summary.add("4️⃣ Ҳужжатлар фарқи: " + rep.diffs().size() + " та " + by + " · МойСклад'да " + rep.msDocs() + ", мос " + rep.matched());
    }

    private AdeskLink linkOf(String msId) {
        AdeskLink l = repo.findByKindAndMsKey(MONEY, msId).orElse(null);
        return l != null ? l : repo.findByKindAndMsKey(COMMIT, msId).orElse(null);
    }

    /* ==================== 5 va 8: Adesk operatsiyalari ==================== */

    private void transactions(Ctx c) {
        Set<String> debtCats = new LinkedHashSet<>();
        String conf = cfg.get(DEBT_CATS).orElse("").trim();
        if (conf.isEmpty()) debtCats.addAll(DEFAULT_DEBT_CATS);
        else for (String s : conf.split(",")) if (!s.isBlank()) debtCats.add(s.trim());
        Map<YearMonth, Map<String, Long>> byMonthCat = new TreeMap<>();
        Map<YearMonth, Long> byMonth = new TreeMap<>();
        Map<String, long[]> dividends = new TreeMap<>();   // kontragent → {soni, jami}
        int noField = 0, doubles = 0, podotchet = 0, adj = 0;
        long adjTotal = 0;
        for (JsonNode j : ad.transactionsRaw(c.start, c.today)) {
            long id = j.path("id").asLong();
            int type = j.path("type").asInt(0);
            String cat = j.path("category").path("name").asText("");
            JsonNode ctr = j.path("contractor");
            boolean hasCtr = AdeskClient.idOf(ctr) != null;
            String ctrName = ctr.path("name").asText("");
            String imported = j.path("importedId").asText("");
            long tiyin = AdeskClient.dec(j.path("amount")).movePointRight(2).setScale(0, java.math.RoundingMode.HALF_UP).longValue();
            long signed = type == 1 ? tiyin : -tiyin;
            LocalDate d = AdeskClient.date(j.path("dateIso").asText(""));
            if (d == null) d = AdeskClient.date(j.path("date").asText(""));
            MsMoneyDoc md = imported.startsWith("ms:") ? c.money.get(imported.substring(3)) : null;
            String org = md != null ? c.orgs.getOrDefault(md.orgId(), "")
                    : c.orgs.getOrDefault(c.accountOrg.getOrDefault(AdeskClient.idOf(j.path("bankAccount")), ""), "");
            String acc = j.path("bankAccount").path("name").asText("");

            // 8: eski «Корректировка остатков» — o'chirilmaydi, sababi topiladi
            if (imported.startsWith("msadj:") || DryRunLogic.norm(cat).contains("корректировка")) {
                adj++;
                adjTotal += signed;
                c.rows.add(new Row(8, Action.FIND_CAUSE, "Корректировка остатков (" + acc + ")", "#" + id, d, org, "", signed,
                        "ўрнига ҳақиқий ҳужжат ёки сабаб топилгандан кейингина ўчирилади (ҳозир ўчирилса тенг пул қолдиғи бузилади) · "
                                + j.path("description").asText(""), "", String.valueOf(id)));
                continue;
            }
            if (DryRunLogic.norm(cat).contains("дивиденд")) {
                long[] a = dividends.computeIfAbsent(ctrName.isBlank() ? "(контрагентсиз)" : ctrName, k -> new long[2]);
                a[0]++;
                a[1] += signed;
            }
            boolean isCommitment;
            String note = "";
            if (j.has("isCommitment")) isCommitment = j.path("isCommitment").asBoolean(false);
            else {   // javobda maydon yo'q — bot qoidasi (AdeskSyncService: isCommitment = kontragent bor)
                noField++;
                isCommitment = hasCtr && imported.startsWith("ms:");
                note = " (isCommitment жавобда йўқ — бот қоидасидан)";
            }
            boolean employee = md != null && "employee".equals(md.agentType());
            DryRunLogic.TxKind k = DryRunLogic.classifyTx(type == 2, isCommitment, hasCtr, cat, employee, debtCats, PODOTCHET_CAT);
            if (k == DryRunLogic.TxKind.DOUBLE) {
                doubles++;
                YearMonth ym = d == null ? null : YearMonth.from(d);
                if (ym != null) {
                    byMonth.merge(ym, tiyin, Long::sum);
                    byMonthCat.computeIfAbsent(ym, x -> new TreeMap<>()).merge(cat.isBlank() ? "(моддасиз)" : cat, tiyin, Long::sum);
                }
                c.rows.add(new Row(5, Action.UPDATE, (md == null ? "Adesk операцияси" : AdeskSyncService.ruName(md.entity()))
                        + " · isCommitment: true → false", md == null ? "#" + id : md.number(), d, org, ctrName, signed,
                        "«" + cat + "» — " + (employee ? "ходимга " : "") + "харажат/дивиденд; «Учитывать в обязательствах» туфайли қарз ҳам ёзилган"
                                + note, md == null ? "" : md.id(), String.valueOf(id)));
            } else if (k == DryRunLogic.TxKind.PODOTCHET) {
                podotchet++;
                c.rows.add(new Row(5, Action.KEEP, "Подотчёт (" + (md == null ? "Adesk" : AdeskSyncService.ruName(md.entity())) + ")",
                        md == null ? "#" + id : md.number(), d, org, ctrName, signed,
                        "ходимга «" + cat + "» учун берилган пул — подотчёт, харажат деб ёпилмайди" + note, md == null ? "" : md.id(), String.valueOf(id)));
            }
        }
        StringBuilder s = new StringBuilder("5️⃣ Қарз икки марта: " + doubles + " та операция, подотчёт " + podotchet + " та");
        for (var e : byMonth.entrySet()) {
            Long exp = EXPECT_E5.get(e.getKey());
            s.append(" · ").append(e.getKey()).append(": ").append(DryRunLogic.som(e.getValue()));
            if (exp != null) s.append(e.getValue().equals(exp) ? " ✅" : " (вазифада " + DryRunLogic.som(exp) + " ⚠️)");
        }
        if (noField > 0) s.append(" · ⚠️ ").append(noField).append(" та операция жавобида isCommitment йўқ");
        s.append(" · қарз моддалари (ўзгармайди): ").append(String.join(", ", debtCats));
        c.summary.add(s.toString());
        c.summary.add("8️⃣ Эски «Корректировка остатков»: " + adj + " та, соф " + DryRunLogic.som(adjTotal) + " — ҳаммаси «сабаби топилсин»");
        List<Object[]> mc = new ArrayList<>();
        byMonthCat.forEach((ym, m) -> m.forEach((cat, v) -> mc.add(new Object[]{ym.toString(), cat, v / 100.0})));
        c.extra.add(new SheetDef("5 · Ой ва модда бўйича", new String[]{"Ой", "Модда", "Сумма (сўм)"}, mc));
        List<Object[]> dv = new ArrayList<>();
        dividends.forEach((k, a) -> dv.add(new Object[]{k, a[0], a[1] / 100.0, "кимлиги ва қандай ёзилиши тасдиқлансин"}));
        c.extra.add(new SheetDef("Дивиденд олувчилар", new String[]{"Контрагент (Adesk)", "Сони", "Жами (сўм)", "Изоҳ"}, dv));
        c.summary.add("   Дивиденд олувчилар: " + dividends.size() + " та контрагент — рўйхат тасдиғингиз учун; «101 Сохибов Жасур Директор» ва "
                + "«Жасур Сохибов» бирлаштирилмаган, алоҳида кўрсатилган");
    }

    /* ==================== 6: qoldiqdan ko'p jo'natish ==================== */

    private void oversold(Ctx c) {
        Map<String, Double> opening = new HashMap<>();
        int[] neg = new int[1];
        for (AdeskMsReader.MsStock s : msr.stockAt(c.start, neg)) opening.put(s.productId(), s.qty());
        Map<String, Integer> sign = Map.of("supply", 1, "salesreturn", 1, "enter", 1, "retailsalesreturn", 1,
                "demand", -1, "purchasereturn", -1, "loss", -1, "retaildemand", -1);
        List<DryRunLogic.Move> moves = new ArrayList<>();
        for (var e : c.goods.entrySet()) {
            Integer sg = sign.get(e.getKey());
            if (sg == null) continue;
            String ru = ruGoods(e.getKey());
            for (MsGoodsDoc d : e.getValue()) {
                if (!d.applicable()) continue;
                for (MsPos p : d.positions()) {
                    if (!"product".equals(p.assortmentType()) && !"variant".equals(p.assortmentType())) continue;
                    // bir kunda avval kirim, keyin chiqim — ataylab yumshoq (kun ichidagi tartib noma'lum)
                    moves.add(new DryRunLogic.Move(p.assortmentId(), d.date(), sg > 0 ? 0 : 1, sg * p.quantity(), ru, d.number()));
                }
            }
        }
        Map<String, AdeskMsReader.MsProduct> prods = new HashMap<>();
        for (AdeskMsReader.MsProduct p : msr.products(null)) prods.put(p.id(), p);
        List<DryRunLogic.Oversold> list = DryRunLogic.oversold(opening, moves);
        List<Object[]> rows = new ArrayList<>();
        for (DryRunLogic.Oversold o : list) {
            AdeskMsReader.MsProduct p = prods.get(o.productId());
            String code = p == null ? "" : p.code();
            String name = p == null ? o.productId() : p.name();
            rows.add(new Object[]{code, name, fmt(o.firstDate()), o.firstDoc(), o.maxDeficit(), o.endQty()});
            c.rows.add(new Row(6, Action.CHECK, "Товар: " + name, code, o.firstDate(), "", "", 0,
                    "отгрузка қолдиқдан кўп: энг катта етишмовчилик " + qty(o.maxDeficit()) + ", биринчиси " + o.firstDoc()
                            + " — ортиқча қисмнинг таннархи Adesk'да 0 ёки тўлиқ эмас", o.productId(), ""));
        }
        c.extra.add(new SheetDef("6 · Товарлар", new String[]{"Код", "Товар", "Биринчи манфий сана", "Ҳужжат", "Энг катта етишмовчилик", "Охирги қолдиқ"}, rows));
        c.summary.add("6️⃣ Қолдиқдан кўп жўнатилган товар: " + list.size() + " та (вазифада 186) · давр бошида манфий қолдиқли: " + neg[0]
                + " та (Adesk'га бошланғич партиясиз ўтган)");
    }

    /* ==================== 7: yetkazuvchi qarzi > ombor ==================== */

    private void supplierGap(Ctx c) {
        Map<String, Long> commitByMs = new HashMap<>();   // MoySklad hujjat id → Adesk majburiyat summasi (ishorasiz)
        Map<String, Integer> commitCount = new HashMap<>();
        Map<YearMonth, Long> orphanIn = new TreeMap<>();
        Map<YearMonth, Long> adeskIn = new TreeMap<>();
        Map<String, List<AdCommit>> byHead = new HashMap<>();
        for (AdCommit a : c.commits) {
            long t = a.amount().movePointRight(2).setScale(0, java.math.RoundingMode.HALF_UP).longValue();
            AdeskLink l = c.commitLinks.get(a.id());
            if (a.type() == 1 && a.date() != null) adeskIn.merge(YearMonth.from(a.date()), t, Long::sum);
            if (l != null) {
                commitByMs.merge(l.getMsKey(), t, Long::sum);
                commitCount.merge(l.getMsKey(), 1, Integer::sum);
            } else if (a.type() == 1) {
                if (a.date() != null) orphanIn.merge(YearMonth.from(a.date()), t, Long::sum);
                c.rows.add(new Row(7, Action.CHECK, "Adesk начислениеси «in» (боғланмаган)", "#" + a.id(), a.date(), "", "", t,
                        "МойСклад ҳужжатига боғланмаган — қўлда киритилган ёки ўчириб-қайта яратилган приёмкадан қолган · " + nz(a.description()),
                        "", String.valueOf(a.id())));
            }
            String head = head(a.description());
            if (!head.isEmpty()) byHead.computeIfAbsent(head, k -> new ArrayList<>()).add(a);
        }
        for (var e : byHead.entrySet())
            if (e.getValue().size() > 1)
                for (AdCommit a : e.getValue())
                    c.rows.add(new Row(7, Action.CHECK, "Такрор начисление", e.getKey(), a.date(), "", "", signedCommit(a),
                            "Adesk'да бир ҳужжат номи билан " + e.getValue().size() + " та начисление", "", String.valueOf(a.id())));

        Map<YearMonth, long[]> sup = new TreeMap<>();   // {Adesk qarzi (bog'langan priyomka), ombor qiymati}
        Map<YearMonth, long[]> ret = new TreeMap<>();   // yetkazuvchiga qaytarish
        for (String e : List.of("supply", "purchasereturn")) {
            for (MsGoodsDoc d : c.goods.getOrDefault(e, List.of())) {
                if (!d.applicable() || d.sumTiyin() <= 0) continue;
                List<DryRunLogic.Pos> ps = new ArrayList<>();
                for (MsPos p : d.positions()) ps.add(new DryRunLogic.Pos(p.assortmentType(), p.quantity(), p.priceTiyin()));
                DryRunLogic.SupplyCheck chk = DryRunLogic.supplyCheck(d.sumTiyin(), ps);
                Long commit = commitByMs.get(d.id());
                long[] a = ("supply".equals(e) ? sup : ret).computeIfAbsent(YearMonth.from(d.date()), k -> new long[2]);
                a[0] += commit == null ? 0 : commit;
                a[1] += chk.goodsTiyin();
                List<String> why = new ArrayList<>(chk.reasons());
                if (commit == null) why.add("Adesk'да начисление йўқ");
                else if (commit != d.sumTiyin()) why.add("Adesk начислениеси " + DryRunLogic.som(commit) + " — ҳужжатдан фарқли");
                if (commitCount.getOrDefault(d.id(), 0) > 1) why.add("Adesk'да " + commitCount.get(d.id()) + " та начислениега боғланган");
                if (why.isEmpty()) continue;
                long gap = (commit == null ? 0 : commit) - chk.goodsTiyin();
                c.rows.add(new Row(7, Action.CHECK, ruGoods(e), d.number(), d.date(), c.orgs.getOrDefault(d.orgId(), ""),
                        c.agents.getOrDefault(d.agentId(), ""), "supply".equals(e) ? gap : -gap,
                        "қарз − омбор = " + DryRunLogic.som(gap) + " · " + String.join("; ", why), d.id(), ""));
            }
        }
        List<Object[]> rows = new ArrayList<>();
        StringBuilder s = new StringBuilder("7️⃣ Етказувчи қарзи − омбор:");
        TreeSet<YearMonth> months = new TreeSet<>(sup.keySet());
        months.addAll(adeskIn.keySet());
        for (YearMonth ym : months) {
            long[] a = sup.getOrDefault(ym, new long[2]);
            long[] r = ret.getOrDefault(ym, new long[2]);
            long all = adeskIn.getOrDefault(ym, 0L), orphan = orphanIn.getOrDefault(ym, 0L);
            long gapLinked = a[0] - a[1];
            long gapAll = all - a[1];
            long gapNet = (all - r[0]) - (a[1] - r[1]);
            rows.add(new Object[]{ym.toString(), all / 100.0, a[0] / 100.0, orphan / 100.0, a[1] / 100.0, gapLinked / 100.0, gapAll / 100.0,
                    r[0] / 100.0, r[1] / 100.0, gapNet / 100.0, EXPECT_E7.containsKey(ym) ? EXPECT_E7.get(ym) / 100.0 : null});
            Long exp = EXPECT_E7.get(ym);
            if (exp != null) {
                String hit = gapAll == exp ? "барча «in» − омбор" : gapLinked == exp ? "боғланган приёмка − омбор" : gapNet == exp ? "қайтаришлар билан" : null;
                s.append(" · ").append(ym).append(": вазифада ").append(DryRunLogic.som(exp))
                        .append(hit == null ? " ⚠️ ҳеч бир вариантга тенг эмас (" + DryRunLogic.som(gapAll) + " / " + DryRunLogic.som(gapLinked)
                                + " / " + DryRunLogic.som(gapNet) + ")" : " ✅ " + hit);
            }
        }
        c.extra.add(new SheetDef("7 · Ой бўйича", new String[]{"Ой", "Adesk «in» жами", "Боғланган приёмка начислениеси", "Боғланмаган «in»",
                "Омборга кирган товар (МойСклад қаторлари)", "Фарқ: боғланган − омбор", "Фарқ: барча «in» − омбор", "Етказувчига қайтариш начислениеси",
                "Қайтарилган товар", "Фарқ: қайтаришлар билан", "Вазифадаги фарқ"}, rows));
        c.summary.add(s.toString());
    }

    /** «MS Приёмка №03266 · Хисобланди · …» → «MS Приёмка №03266». */
    static String head(String desc) {
        if (desc == null || !desc.startsWith("MS ")) return "";
        int i = desc.indexOf(" · ");
        return i < 0 ? desc.trim() : desc.substring(0, i).trim();
    }

    /* ==================== yordamchilar ==================== */

    private long goodsValue(MsGoodsDoc d) {
        long v = 0;
        for (MsPos p : d.positions()) v += Math.round(p.quantity() * p.priceTiyin());
        return v;
    }

    private static long signedCommit(AdCommit a) {
        long t = a.amount().movePointRight(2).setScale(0, java.math.RoundingMode.HALF_UP).longValue();
        return a.type() == 2 ? -t : t;
    }

    private static String ruGoods(String e) {
        return switch (e) {
            case "loss" -> "Списание";
            case "enter" -> "Оприходование";
            default -> AdeskSyncService.ruName(e);
        };
    }

    private LocalDate date(JsonNode r) {
        var m = ms.dtOf(r, "moment");
        return m == null ? null : m.toLocalDate();
    }

    private String period(LocalDate from, LocalDate to) {
        return "moment>=" + ms.filterTime(from.atStartOfDay()) + ";moment<=" + ms.filterTime(to.atTime(LocalTime.of(23, 59, 59)));
    }

    static Object[] cells(Row r) {
        return new Object[]{r.err(), r.action().uz, nz(r.docType()), nz(r.number()), fmt(r.date()), nz(r.org()), nz(r.counterparty()),
                r.sumTiyin() / 100.0, nz(r.reason()), nz(r.msId()), nz(r.adeskId())};
    }

    static String fmt(LocalDate d) { return d == null ? "" : d.format(DF); }

    static String nz(String s) { return s == null ? "" : s; }

    static String qty(double q) { return BigDecimal.valueOf(q).stripTrailingZeros().toPlainString(); }

    private static String joinIds(List<Long> ids) {
        StringBuilder sb = new StringBuilder();
        for (Long id : ids) sb.append(sb.length() == 0 ? "" : ", ").append(id);
        return sb.toString();
    }

    private static String enc(String s) { return URLEncoder.encode(s, StandardCharsets.UTF_8); }
}
