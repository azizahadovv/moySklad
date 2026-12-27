package uz.kassa.service.adesk;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.function.Function;

/**
 * 📒 Adesk API'ning integratsiyaga kerakli qismi (docs/ADESK.md §2): yuridik shaxslar, hisoblar, statyalar,
 * kontragentlar, tovar/xizmatlar, operatsiyalar (v2 to'plamli), majburiyatlar (начисления/отгрузки).
 * Ro'yxatlar {@code start/length} bilan sahifalab, id bo'yicha takrorsiz o'qiladi.
 */
@Component
@RequiredArgsConstructor
public class AdeskClient {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(AdeskClient.class);
    /** Oxirgi P&L so'rovi nega to'liq bo'lmagani (null — to'liq): log va kunlik hisobot uchun. */
    private volatile String pnlNote;

    private final AdeskHttp http;

    public static final DateTimeFormatter ISO = DateTimeFormatter.ISO_LOCAL_DATE;
    private static final DateTimeFormatter RU = DateTimeFormatter.ofPattern("dd.MM.yyyy");
    private static final int PAGE = 100;

    /* ==================== obyektlar ==================== */

    public record AdLegal(long id, String name, String inn) {}
    public record AdAccount(long id, String name, String type, Long legalEntityId, BigDecimal amount,
                            BigDecimal initialAmount, LocalDate initialDate, String status, String currency) {}
    /** pnlSection — Adesk statyasi P&L'da (default) yoki tashqarida (exclude); Adesk ro'yxatda bermasa — "" (noma'lum). */
    public record AdCategory(long id, String name, int type, boolean ownerTransfer, boolean archived, String pnlSection) {
        public AdCategory(long id, String name, int type, boolean ownerTransfer, boolean archived) {
            this(id, name, type, ownerTransfer, archived, "");
        }
    }
    public record AdContractor(long id, String name, String phone) {}
    public String pnlNote() { return pnlNote; }

    /** B8: P&L (метод начисления) oyma-oy, tiyinda. materialCost — «Материальные расходы» (shipments); topilmasa null. */
    public record Pnl(List<java.time.YearMonth> periods, List<Long> revenue, List<Long> materialCost) {}

    /**
     * B8 (2026-11-30 user): Adesk veb-ilovasining P&L hisoboti — POST business-analytics/pnl (range=custom). api/v1 bu yo'lni bermasa
     * yoki javob tanish bo'lmasa — bo'sh (solishtiruv «out» majburiyatlarga o'tadi). Token/obuna xatosi — yashirilmaydi.
     * Выручка = directIncomes.totalsByStep, Себестоимость = directOutcomes.variableCosts «Материальные расходы» (rowType shipments).
     */
    public Optional<Pnl> pnl(LocalDate from, LocalDate to) {
        JsonNode j;
        try {
            Map<String, String> f = new LinkedHashMap<>();
            f.put("range", "custom");
            f.put("range_start", from.toString());
            f.put("range_end", to.toString());
            j = http.postForm("business-analytics/pnl", f);
        } catch (AdeskHttp.AdeskException e) {
            if (e.fatal) throw e;
            pnlNote = "HTTP " + e.http + ": " + e.getMessage();
            log.warn("Adesk P&L (v1 business-analytics/pnl) o'qilmadi — {}", pnlNote);
            return Optional.empty();
        }
        try {
            if (j == null || !j.path("periods").isArray() || j.path("periods").isEmpty()) {
                pnlNote = "javobda «periods» yo'q: " + excerpt(j);
                log.warn("Adesk P&L javobi tanish emas — {}", pnlNote);
                return Optional.empty();
            }
            List<java.time.YearMonth> periods = new ArrayList<>();
            for (JsonNode p : j.path("periods")) periods.add(java.time.YearMonth.parse(p.asText().trim().substring(0, 7)));
            List<Long> revenue = steps(j.path("directIncomes").path("totalsByStep"), periods.size());
            if (revenue == null) {
                pnlNote = "«directIncomes.totalsByStep» o'qilmadi: " + excerpt(j.path("directIncomes"));
                log.warn("Adesk P&L javobi tanish emas — {}", pnlNote);
                return Optional.empty();
            }
            List<Long> cost = null;
            List<String> names = new ArrayList<>();
            for (JsonNode it : j.path("directOutcomes").path("variableCosts").path("items")) {
                names.add(it.path("name").asText("") + "/" + it.path("rowType").asText(""));
                if ("Материальные расходы".equals(it.path("name").asText("").trim()) && "shipments".equals(it.path("rowType").asText(""))) {
                    cost = steps(it.path("totalsByStep"), periods.size());
                    if (cost != null) cost = cost.stream().map(Math::abs).toList();
                    break;
                }
            }
            if (cost == null) {
                pnlNote = "«Материальные расходы» (shipments) topilmadi; variableCosts: " + names;
                log.info("Adesk P&L: Себестоимость yo'q — {}", pnlNote);
            } else pnlNote = null;
            return Optional.of(new Pnl(periods, revenue, cost));
        } catch (RuntimeException e) {   // tanish bo'lmagan javob — zaxira yo'l
            pnlNote = "javob o'qilmadi (" + e + "): " + excerpt(j);
            log.warn("Adesk P&L javobi tanish emas — {}", pnlNote);
            return Optional.empty();
        }
    }

    private static String excerpt(JsonNode j) {
        String s = j == null ? "null" : j.toString();
        return s.length() > 300 ? s.substring(0, 299) + "…" : s;
    }

    /** totalsByStep: satr ("123.45") yoki obyekt ({"amount":"123.45"}) — tiyinga; uzunligi davrlar soniga teng bo'lmasa — null. */
    private static List<Long> steps(JsonNode arr, int n) {
        if (!arr.isArray() || arr.size() != n) return null;
        List<Long> out = new ArrayList<>();
        for (JsonNode s : arr) {
            String v = (s.isObject() ? s.path("amount").asText("") : s.asText("")).replace(" ", "").replace(',', '.');
            if (v.isBlank()) return null;
            out.add(new java.math.BigDecimal(v).movePointRight(2).setScale(0, java.math.RoundingMode.HALF_UP).longValueExact());
        }
        return out;
    }
    public record AdUnit(long id, String name, String symbol) {}
    /** batch — boshlang'ich partiya; yo'q bo'lsa null. */
    public record AdProduct(long id, String name, String sku, int type, AdBatch batch) {
        public AdProduct(long id, String name, String sku, int type) { this(id, name, sku, type, null); }
    }
    public record AdBatch(LocalDate date, BigDecimal quantity, BigDecimal price, Long legalEntity) {}
    /**
     * pairedId — perevodning ikkinchi legi (Adesk «pairedTransactionId»), oddiy operatsiyada null.
     * commitment — «Учитывать в обязательствах» (javobda bo'lmasa null — noma'lum); accrual — начисление sanasi, qo'yilmagan bo'lsa null.
     */
    public record AdTx(long id, int type, BigDecimal amount, LocalDate date, Long accountId, Long categoryId,
                       Long contractorId, String description, boolean transfer, boolean planned, String importedId,
                       String categoryName, String contractorName, Long projectId, String accountName, Long pairedId,
                       Boolean commitment, LocalDate accrual) {
        public AdTx(long id, int type, BigDecimal amount, LocalDate date, Long accountId, Long categoryId,
                    Long contractorId, String description, boolean transfer, boolean planned, String importedId,
                    String categoryName, String contractorName, Long projectId, String accountName, Long pairedId) {
            this(id, type, amount, date, accountId, categoryId, contractorId, description, transfer, planned, importedId,
                    categoryName, contractorName, projectId, accountName, pairedId, null, null);
        }
        public AdTx(long id, int type, BigDecimal amount, LocalDate date, Long accountId, Long categoryId,
                    Long contractorId, String description, boolean transfer, boolean planned, String importedId,
                    String categoryName, String contractorName, Long projectId, String accountName) {
            this(id, type, amount, date, accountId, categoryId, contractorId, description, transfer, planned, importedId,
                    categoryName, contractorName, projectId, accountName, null);
        }
        public boolean income() { return type == 1; }
        public long signedTiyin() { long t = amount.movePointRight(2).setScale(0, java.math.RoundingMode.HALF_UP).longValue(); return income() ? t : -t; }
    }
    public record AdCommit(long id, int type, BigDecimal amount, LocalDate date, Long contractorId, String description, boolean shipment, Long projectId) {
        public AdCommit(long id, int type, BigDecimal amount, LocalDate date, Long contractorId, String description) {
            this(id, type, amount, date, contractorId, description, true, null);
        }
    }

    /* B2.5 (AUDIT 3.9-6): yaratish so'rovlari (legal-entity, bank-account, category, contractor, product, commitment,
     * transactions/create, transfer) idempotent emas — timeout/5xx da qayta yuborilmaydi, faqat 429 da. Keyingi yurish hujjatni
     * Adesk'da qidirib bog'laydi (takeFree, importedId/izoh). O'qish, yangilash va o'chirish — qayta yuboriladi. */

    /* ==================== yuridik shaxslar ==================== */

    public List<AdLegal> legalEntities() {
        return listAll("legal-entities", "legalEntities", Map.of(), false,
                j -> new AdLegal(j.path("id").asLong(), j.path("name").asText(""), j.path("inn").asText("")));
    }

    public AdLegal createLegalEntity(String name, String fullName, String inn) {
        Map<String, String> p = new LinkedHashMap<>();
        p.put("name", cut(name, 210));
        if (fullName != null && !fullName.isBlank()) p.put("full_name", cut(fullName, 255));
        if (inn != null && !inn.isBlank()) p.put("inn", cut(inn, 20));
        JsonNode j = http.postForm("legal-entity", p, false).path("legalEntity");
        return new AdLegal(j.path("id").asLong(), j.path("name").asText(name), j.path("inn").asText(""));
    }

    /* ==================== hisoblar ==================== */

    public List<AdAccount> bankAccounts() {
        return listAll("bank-accounts", "bankAccounts", Map.of(), false, this::account);
    }

    /** type: 1 — naqd/kassa, 2 — bank hisobi. initialAmount so'mda (2 xona). */
    public AdAccount createBankAccount(String name, String currency, long legalEntity, int type, String number,
                                       String bankName, BigDecimal initialAmount, LocalDate initialDate) {
        Map<String, String> p = new LinkedHashMap<>();
        p.put("name", cut(name, 210));
        p.put("currency", currency);
        p.put("legal_entity", String.valueOf(legalEntity));
        p.put("type", String.valueOf(type));
        if (number != null && !number.isBlank()) p.put("number", number);
        if (bankName != null && !bankName.isBlank()) p.put("bank_name", cut(bankName, 210));
        if (initialAmount != null) {
            p.put("initial_amount", initialAmount.toPlainString());
            p.put("initial_amount_date", initialDate.format(ISO));
        }
        return account(http.postForm("bank-account", p, false).path("bankAccount"));
    }

    /** Boshlang'ich qoldiqni (va nom/turini) yangilash. Adesk talabi: name har doim yuboriladi. */
    public void updateBankAccount(long id, String name, long legalEntity, int type, BigDecimal initialAmount, LocalDate initialDate) {
        Map<String, String> p = new LinkedHashMap<>();
        p.put("name", cut(name, 210));
        p.put("legal_entity", String.valueOf(legalEntity));
        p.put("type", String.valueOf(type));
        p.put("initial_amount", initialAmount.toPlainString());
        p.put("initial_amount_date", initialDate.format(ISO));
        http.postForm("bank-account/" + id, p);
    }

    private AdAccount account(JsonNode j) {
        Long le = j.path("legalEntity").path("id").isNumber() ? j.path("legalEntity").path("id").asLong() : null;
        return new AdAccount(j.path("id").asLong(), j.path("name").asText(""), j.path("type").asText(""), le,
                dec(j.path("amount")), dec(j.path("initialAmount")), date(j.path("initialAmountDate").asText("")),
                j.path("status").asText("open"), j.path("currency").asText(""));
    }

    /* ==================== statyalar ==================== */

    public List<AdCategory> categories() {
        JsonNode j = http.get("transactions/categories", Map.of());
        List<AdCategory> out = new ArrayList<>();
        for (JsonNode c : j.path("categories"))
            out.add(new AdCategory(c.path("id").asLong(), c.path("name").asText(""), c.path("type").asInt(0),
                    c.path("isOwnerTransfer").asBoolean(false), c.path("isArchived").asBoolean(false),
                    c.path("pnlSection").asText(c.path("pnl_section").asText("")).trim()));   // B4: bo'lmasa — noma'lum
        return out;
    }

    /** Statya id → faoliyat turi (1 — operatsion, 2 — investitsion, 3 — moliyaviy). Adesk bu maydonni bermasa — bo'sh. */
    public Map<Long, Integer> categoryKinds() {
        Map<Long, Integer> out = new HashMap<>();
        JsonNode first = null;
        for (JsonNode c : http.get("transactions/categories", Map.of()).path("categories")) {
            if (first == null) first = c;
            int k = c.path("kind").asInt(0);
            if (k > 0) out.put(c.path("id").asLong(), k);
        }
        if (out.isEmpty() && first != null) {
            List<String> names = new ArrayList<>();
            first.fieldNames().forEachRemaining(names::add);
            log.info("Adesk statyalarida faoliyat turi (kind) yo'q, maydonlar: {}", names);
        }
        return out;
    }

    /** type: 1 — kirim, 2 — chiqim; kind: 1 — operatsion, 2 — investitsion, 3 — moliyaviy. */
    public AdCategory createCategory(String name, int type, int kind, boolean ownerTransfer) {
        Map<String, String> p = new LinkedHashMap<>();
        p.put("name", cut(name, 210));
        p.put("type", String.valueOf(type));
        p.put("kind", String.valueOf(kind));
        p.put("is_owner_transfer", String.valueOf(ownerTransfer));
        JsonNode c = http.postForm("transactions/category", p, false).path("category");
        return new AdCategory(c.path("id").asLong(), c.path("name").asText(name), c.path("type").asInt(type), ownerTransfer, false);
    }

    /** extra — qo'shimcha maydonlar (B4: P&L'dan chiqarish, AdeskConfig.PNL_EXCLUDE); bo'sh — oddiy yaratish. */
    public AdCategory createCategory(String name, int type, int kind, boolean ownerTransfer, Map<String, String> extra) {
        if (extra == null || extra.isEmpty()) return createCategory(name, type, kind, ownerTransfer);
        Map<String, String> p = new LinkedHashMap<>();
        p.put("name", cut(name, 210));
        p.put("type", String.valueOf(type));
        p.put("kind", String.valueOf(kind));
        p.put("is_owner_transfer", String.valueOf(ownerTransfer));
        p.putAll(extra);
        JsonNode c = http.postForm("transactions/category", p, false).path("category");
        return new AdCategory(c.path("id").asLong(), c.path("name").asText(name), c.path("type").asInt(type), ownerTransfer, false);
    }

    /* ==================== kontragentlar ==================== */

    public List<AdContractor> contractors() {
        return listAll("contractors", "contractors", Map.of(), false,
                j -> new AdContractor(j.path("id").asLong(), j.path("name").asText(""), j.path("phoneNumber").asText("")));
    }

    public AdContractor createContractor(String name, String phone, String email, String description) {
        JsonNode j = http.postForm("contractor", contractorParams(name, phone, email, description), false).path("contractor");
        return new AdContractor(j.path("id").asLong(), j.path("name").asText(name), j.path("phoneNumber").asText(""));
    }

    public void updateContractor(long id, String name, String phone, String email, String description) {
        http.postForm("contractor/" + id, contractorParams(name, phone, email, description));
    }

    private Map<String, String> contractorParams(String name, String phone, String email, String description) {
        Map<String, String> p = new LinkedHashMap<>();
        p.put("name", cut(name, 210));
        p.put("phone_number", cut(phone == null ? "" : phone, 32));
        p.put("email", email == null ? "" : email.trim());
        p.put("description", cut(description == null ? "" : description, 510));
        return p;
    }

    /* ==================== tovar va xizmatlar ==================== */

    public List<AdUnit> units() {
        JsonNode j = http.get("warehouse/units", Map.of());
        List<AdUnit> out = new ArrayList<>();
        for (JsonNode u : j.path("units"))
            out.add(new AdUnit(u.path("id").asLong(), u.path("name").asText(""), u.path("symbol").asText("")));
        return out;
    }

    public List<AdProduct> products() {
        return listAll("warehouse/products", "products", Map.of(), false,
                j -> new AdProduct(j.path("id").asLong(), j.path("name").asText(""), j.path("sku").asText(""), j.path("type").asInt(1), batch(j)));
    }

    /** params — Adesk form maydonlari (type, name, sku, unit/unit_name, with_initial_batch, initial_batch_*). */
    public AdProduct createProduct(Map<String, String> params) {
        JsonNode j = http.postForm("warehouse/product", params, false).path("product");
        return new AdProduct(j.path("id").asLong(), j.path("name").asText(params.get("name")), j.path("sku").asText(""), j.path("type").asInt(1));
    }

    private static AdBatch batch(JsonNode product) {
        JsonNode b = product.path("initialBatch");
        if (!b.isObject() || b.path("quantity").asText("").isBlank()) return null;
        JsonNode le = b.path("legalEntity");
        long legal = le.isObject() ? le.path("id").asLong() : le.asLong();
        String date = b.path("date").asText("");
        LocalDate day = null;
        try { if (date.length() >= 10) day = LocalDate.parse(date.substring(0, 10)); } catch (java.time.DateTimeException ignore) { /* sanasi noma'lum — davr boshi qo'yiladi */ }
        return new AdBatch(day, new BigDecimal(b.path("quantity").asText()), new BigDecimal(b.path("price").asText("0").isBlank() ? "0" : b.path("price").asText("0")), legal > 0 ? legal : null);
    }

    /** Mavjud tovarning boshlang'ich partiyasi (initial_batch_* maydonlari); qaytadi — Adesk javobidagi partiya (yo'q bo'lsa null). */
    public AdBatch updateBatch(long id, Map<String, String> params) {
        JsonNode p = http.postForm("warehouse/product/" + id, params).path("product");
        if (!p.isObject()) throw new IllegalStateException("Adesk javobida tovar yo'q");
        return batch(p);
    }

    public void updateProduct(long id, Map<String, String> params) {
        http.postForm("warehouse/product/" + id, params);
    }

    /**
     * «Списать в себестоимость» (warehouse/expenses): date, legal_entity, project, products (JSON: product_id, price, quantity).
     * price: xizmatda — xarajat summasi; tovarda — sotuv narxi (Выручка'ga tushadi), shuning uchun tovarga 0 yuboriladi, tannarx partiyadan olinadi.
     * Izoh va kontragent maydoni yo'q — nusxani keyin topib bo'lmaydi, shuning uchun yaratish qayta yuborilmaydi.
     */
    public long createExpense(Map<String, String> params) { return createExpenseNode(params).path("id").asLong(); }

    /** Javobdagi yozuvning o'zi — 🟰 sinovi Adesk summani qanday saqlaganini shundan ko'radi. */
    public JsonNode createExpenseNode(Map<String, String> params) { return http.postForm("warehouse/expenses", params, false).path("shipment"); }

    public void updateExpense(long id, Map<String, String> params) { http.postForm("warehouse/expenses/" + id, params); }

    public void removeExpense(long id) { http.postForm("warehouse/expenses/" + id + "/remove", Map.of()); }

    /* ==================== operatsiyalar ==================== */

    /** v2 to'plamli yaratish. Har elementda importedId bo'lishi shart — javob shu kalit bo'yicha moslanadi. importedId → Adesk id. */
    public Map<String, Long> createTransactions(List<ObjectNode> txs) {
        ObjectNode body = http.om.createObjectNode();
        ArrayNode arr = body.putArray("transactions");
        txs.forEach(arr::add);
        body.put("applyImportRules", false);
        body.put("applyImportAutomation", false);
        JsonNode j = http.postJson("transactions/create", body, false);
        Map<String, Long> out = new LinkedHashMap<>();
        JsonNode list = j.path("data").path("transactions");
        for (int i = 0; i < list.size(); i++) {
            JsonNode t = list.get(i);
            String imp = t.path("importedId").asText("");
            if (imp.isBlank() && i < txs.size()) imp = txs.get(i).path("importedId").asText("");
            out.put(imp, t.path("id").asLong());
        }
        return out;
    }

    public void updateTransactions(List<ObjectNode> txs) {
        ObjectNode body = http.om.createObjectNode();
        ArrayNode arr = body.putArray("transactions");
        txs.forEach(arr::add);
        http.postJson("transactions/update", body);
    }

    public void removeTransactions(Collection<Long> ids) {
        if (ids.isEmpty()) return;
        ObjectNode body = http.om.createObjectNode();
        ArrayNode arr = body.putArray("transactionsIds");
        ids.forEach(arr::add);
        http.postJson("transactions/remove", body);
    }

    /**
     * v1 «Перевод между счетами» (ikki hisob orasida). Javobda leg operatsiyalari id'si yo'q — chaqiruvchi ularni ro'yxatdan topadi.
     * importedId yo'q, shuning uchun so'rov tarmoq xatosida qayta yuborilmaydi (dublikat perevod xavfi). Perevod id (0 — noma'lum).
     */
    public long createTransfer(long fromAccount, long toAccount, BigDecimal amount, LocalDate date, String description) {
        Map<String, String> p = new LinkedHashMap<>();
        p.put("amount", amount.setScale(2, java.math.RoundingMode.HALF_UP).toPlainString());
        p.put("from_bank_account", String.valueOf(fromAccount));
        p.put("to_bank_account", String.valueOf(toAccount));
        p.put("date", date.format(ISO));
        if (description != null && !description.isBlank()) p.put("description", cut(description, 510));
        return http.postForm("transfer", p, false).path("transfer").path("id").asLong(0);
    }

    /**
     * Bitta operatsiya id bo'yicha. Adesk o'chirilganiga aniq «Не удается найти запрашиваемый объект» (success:false) beradi —
     * shunda empty. Boshqa har qanday xato — exception (o'chirilgan deb hisoblanmaydi).
     */
    public Optional<AdTx> transaction(long id) {
        try {
            JsonNode t = http.get("transaction/" + id, Map.of()).path("transaction");
            if (t.isMissingNode() || t.isNull() || t.path("id").asLong(0) != id)
                throw new IllegalStateException("Adesk javobida operatsiya #" + id + " yo'q");
            return Optional.of(tx(t));
        } catch (AdeskHttp.AdeskException e) {
            if (!e.fatal && e.getMessage() != null && e.getMessage().contains("Не удается найти")) return Optional.empty();
            throw e;
        }
    }

    /** Davrdagi fakt operatsiyalar (rejalashtirilganlarsiz). */
    public List<AdTx> transactions(LocalDate from, LocalDate to) {
        Map<String, String> p = new LinkedHashMap<>();
        p.put("range", "custom");
        p.put("range_start", from.format(ISO));
        p.put("range_end", to.format(ISO));
        p.put("status", "completed");
        return listAll("transactions", "transactions", p, false, this::tx);
    }

    private AdTx tx(JsonNode j) {
        LocalDate d = date(j.path("dateIso").asText(""));
        if (d == null) d = date(j.path("date").asText(""));
        return new AdTx(j.path("id").asLong(), j.path("type").asInt(0), dec(j.path("amount")), d,
                idOf(j.path("bankAccount")), idOf(j.path("category")), idOf(j.path("contractor")),
                j.path("description").asText(""), j.path("isTransfer").asBoolean(false),
                j.path("isPlanned").asBoolean(false), j.path("importedId").asText(""),
                j.path("category").path("name").asText(""), j.path("contractor").path("name").asText(""),
                idOf(j.path("project")), j.path("bankAccount").path("name").asText(""), idOf(j.path("pairedTransactionId")),
                j.path("isCommitment").isBoolean() ? j.path("isCommitment").asBoolean() : null, accrual(j));
    }

    private static LocalDate accrual(JsonNode j) {
        LocalDate d = date(j.path("relatedDateIso").asText(""));
        return d != null ? d : date(j.path("relatedDate").asText(""));
    }

    /** Davrdagi fakt operatsiyalar soni (bitta so'rov); javobda son bo'lmasa -1. */
    public long countTransactions(LocalDate from, LocalDate to) {
        Map<String, String> p = new LinkedHashMap<>();
        p.put("range", "custom");
        p.put("range_start", from.format(ISO));
        p.put("range_end", to.format(ISO));
        p.put("status", "completed");
        p.put("start", "0");
        p.put("length", "1");
        return http.get("transactions", p).path("recordsFiltered").asLong(-1);
    }

    public record AdProject(long id, String name) {}

    /** Proyektlar (arxivdagilar ham). */
    public List<AdProject> projects() {
        return listAll("projects", "projects", Map.of("status", "all"), false,
                j -> new AdProject(j.path("id").asLong(), j.path("name").asText("")));
    }

    /* ==================== majburiyatlar (начисления / отгрузки) ==================== */

    public long createCommitment(Map<String, String> params) {
        return http.postForm("commitment", params, false).path("commitment").path("id").asLong();
    }

    public void removeCommitment(long id) {
        http.postForm("commitment/" + id + "/remove", Map.of());
    }

    public List<AdCommit> commitments(LocalDate from, LocalDate to) {
        Map<String, String> p = new LinkedHashMap<>();
        p.put("range", "custom");
        p.put("range_start", from.format(ISO));
        p.put("range_end", to.format(ISO));
        return listAll("commitments", "commitments", p, true,
                j -> new AdCommit(j.path("id").asLong(), commitType(j.path("type")), dec(j.path("amount")),
                        date(j.path("date").asText("")), idOf(j.path("contractor")), j.path("description").asText(""),
                        j.path("isShipment").asBoolean(true), idOf(j.path("project"))));
    }

    /** Adesk type'ni matn qaytaradi («in»/«out»): 1 — kirim (priyomka), 2 — chiqim (otgruzka). Son deb o'qilsa hamma yozuv 0 bo'lardi. */
    private static int commitType(JsonNode n) {
        String t = n.asText("");
        return "out".equalsIgnoreCase(t) ? 2 : "in".equalsIgnoreCase(t) ? 1 : n.asInt(0);
    }

    /* ==================== yordamchilar ==================== */

    /** Sahifalab o'qish (start/length). Sahifalash qo'llab-quvvatlanmasa takroriy id'lar bo'yicha to'xtaydi. */
    private <T> List<T> listAll(String path, String field, Map<String, String> params, boolean post, Function<JsonNode, T> map) {
        List<T> out = new ArrayList<>();
        Set<Long> seen = new HashSet<>();
        long total = -1;
        for (int page = 0; page < 2000; page++) {
            Map<String, String> p = new LinkedHashMap<>(params);
            p.put("start", String.valueOf(page * PAGE));
            p.put("length", String.valueOf(PAGE));
            JsonNode j = post ? http.postForm(path, p) : http.get(path, p);
            JsonNode arr = j.path(field);
            int fresh = 0;
            for (JsonNode x : arr) {
                long id = x.path("id").asLong();
                if (seen.add(id)) { out.add(map.apply(x)); fresh++; }
            }
            total = j.path("recordsFiltered").asLong(total);
            // «100 dan kam = oxirgi sahifa» deb bo'lmaydi: Adesk perevod juftini bitta sahifaga jamlaydi — sahifalar 99/101 bo'ladi
            // (2026-10-09: 99 / 2952 da to'xtab, Adesk → MoySklad va solishtirish yiqildi). Oxiri — jami son yoki bo'sh sahifa.
            if (arr.size() == 0 || fresh == 0) break;
            if (total >= 0 && out.size() >= total) break;
        }
        // Himoya: ro'yxat chala o'qilsa (sahifalash ishlamasa) — «yo'q» deb qayta yaratish dublikat beradi
        // jonli ro'yxatda sahifalash vaqtida 1–2 ta yozuv siljishi mumkin (2026-10-06: 8760/8761 yuklashni to'xtatdi) — kichik farq kechiriladi
        if (total > 0 && out.size() < total - Math.max(5, total / 100))
            throw new IllegalStateException("Adesk ro'yxati (" + path + ") to'liq o'qilmadi: " + out.size() + " / " + total);
        return out;
    }

    static Long idOf(JsonNode n) {
        if (n == null || n.isMissingNode() || n.isNull()) return null;
        if (n.isNumber()) return n.asLong();
        JsonNode id = n.path("id");
        return id.isNumber() || id.isTextual() && !id.asText().isBlank() ? id.asLong() : null;
    }

    static BigDecimal dec(JsonNode n) {
        if (n == null || n.isMissingNode() || n.isNull()) return BigDecimal.ZERO;
        try { return new BigDecimal(n.asText("0").trim().replace(" ", "").replace(',', '.')); }
        catch (Exception e) { return BigDecimal.ZERO; }
    }

    /** «2026-09-05», «2026.09.05», «05.09.2026» yoki «05.09.2026 12:00» → sana. */
    static LocalDate date(String s) {
        if (s == null || s.isBlank()) return null;
        String t = s.trim();
        if (t.length() > 10) t = t.substring(0, 10);
        try {
            if (t.matches("\\d{4}[-.]\\d{2}[-.]\\d{2}")) return LocalDate.parse(t.replace('.', '-'));
            if (t.matches("\\d{2}\\.\\d{2}\\.\\d{4}")) return LocalDate.parse(t, RU);
        } catch (Exception ignored) { }
        return null;
    }

    static String cut(String s, int max) {
        if (s == null) return "";
        String t = s.trim();
        return t.length() <= max ? t : t.substring(0, max);
    }
}
