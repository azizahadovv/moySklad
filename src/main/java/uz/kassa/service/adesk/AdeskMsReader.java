package uz.kassa.service.adesk;

import com.fasterxml.jackson.databind.JsonNode;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import uz.kassa.service.moysklad.MoySkladClient;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.*;

/**
 * 📒 Adesk integratsiyasi uchun MoySklad'dan o'qish (docs/ADESK.md §3). Hamma so'rov {@link MoySkladClient}
 * (umumiy tezlik darvozasi) orqali. Vaqtlar: MoySklad — Moskva, bu yerdan chiqadigan sana/vaqt — bot (Toshkent).
 * Summalar TIYINDA; valyutadagi hujjat kurs bo'yicha bazaviy valyutaga o'giriladi.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class AdeskMsReader {

    private final MoySkladClient ms;

    public static final String CASH = "CASH";
    static final String TRANSFER = "Перемещение собственных средств";
    public static final List<String> MONEY_ENTITIES = List.of("cashin", "cashout", "paymentin", "paymentout");
    /** Tovar hujjatlari va Adesk majburiyat yo'nalishi: in — kontragentdan oldik (to'lashimiz kerak), out — berdik. */
    public static final Map<String, String> GOODS_ENTITIES = new LinkedHashMap<>();
    static {
        GOODS_ENTITIES.put("supply", "in");
        GOODS_ENTITIES.put("demand", "out");
        GOODS_ENTITIES.put("salesreturn", "in");
        GOODS_ENTITIES.put("purchasereturn", "out");
    }
    /** B7 (E8): chakana savdo — faqat adesk.retail yoqiq bo'lsa o'qiladi. */
    public static final Map<String, String> RETAIL_ENTITIES = new LinkedHashMap<>();
    /** Barcha tovar hujjatlari (yo'nalishni aniqlash, kursorlarni tozalash uchun). */
    public static final Map<String, String> ALL_GOODS = new LinkedHashMap<>();
    static {
        RETAIL_ENTITIES.put("retaildemand", "out");
        RETAIL_ENTITIES.put("retailsalesreturn", "in");
        ALL_GOODS.putAll(GOODS_ENTITIES);
        ALL_GOODS.putAll(RETAIL_ENTITIES);
    }

    /** Sinxron o'qiydigan tovar hujjatlari: chakana — sozlama yoqiq bo'lsa. */
    public static Map<String, String> goodsEntities(boolean retail) { return retail ? ALL_GOODS : GOODS_ENTITIES; }

    /* ==================== obyektlar ==================== */

    public record MsOrg(String id, String name, String legalTitle, String inn, String shortName) {}

    /** Pul hisobi. key = "<orgId>:CASH" (tashkilot kassasi) yoki "<orgId>:<accountId>". isDefault — tashkilotning asosiy hisobi (р/с). */
    public record MsAccount(String key, String orgId, String accountId, String rawName, String bankName, String number, boolean cash, boolean isDefault) {}

    public record MsMoneyDoc(String id, String entity, String number, LocalDate date, LocalDateTime updated,
                             long sumTiyin, long origTiyin, String currencyIso, double rate, String orgId, String accountKey,
                             String agentId, String agentType, String expenseItemId, String description, String purpose,
                             boolean applicable) {
        /** Kirim: boshqa o'z firmamizdan kelgan (agent — boshqa tashkilot) yoki «Перемещение собственных средств» maqsadli = o'tkazma. */
        public boolean incomeTransfer() {
            if (!income()) return false;
            return purpose.startsWith(TRANSFER) || description.startsWith(TRANSFER)
                    || ("organization".equals(agentType) && !agentId.isEmpty() && !agentId.equals(orgId));
        }
        public boolean income() { return entity.equals("cashin") || entity.equals("paymentin"); }
        public long signedTiyin() { return income() ? sumTiyin : -sumTiyin; }
    }

    public record MsCounterparty(String id, String name, String phone, String email, String inn, String code, boolean archived, String address, String comment) {}

    public record MsProduct(String id, String type, String name, String code, String article, String uomId, String supplierId) {
        public boolean service() { return "service".equals(type); }
    }

    /** Pozitsiya: narx — chegirmadan keyin, bitta birlik uchun (tiyin). */
    public record MsPos(String assortmentId, String assortmentType, double quantity, long priceTiyin) {}

    /** state — MoySklad hujjat statusi nomi («Карз перечисление», «Накд», «Клик» …), bo'lmasa bo'sh. */
    /**
     * sumTiyin va pozitsiya narxlari — ASOSIY valyutada (so'm). Valyutadagi hujjat (2026-10-10: 109 ta, asosan USD priyomka
     * so'm deb ketgan edi) hujjatning o'z kursi bilan o'giriladi: currencyIso — hujjat valyutasi (asosiy bo'lsa bo'sh),
     * rate — kurs, origTiyin — hujjat valyutasidagi summa.
     */
    public record MsGoodsDoc(String id, String entity, String number, LocalDate date, long sumTiyin, String orgId,
                             String agentId, String agentType, String description, boolean applicable, List<MsPos> positions,
                             String state, String currencyIso, double rate, long origTiyin, LocalDateTime updated) {
        /** updated — MoySklad'da oxirgi o'zgarish (bot vaqti); 🤖 MCP diagnozi «sinxron navbatda» ni shundan biladi. */
        public MsGoodsDoc(String id, String entity, String number, LocalDate date, long sumTiyin, String orgId,
                          String agentId, String agentType, String description, boolean applicable, List<MsPos> positions,
                          String state, String currencyIso, double rate, long origTiyin) {
            this(id, entity, number, date, sumTiyin, orgId, agentId, agentType, description, applicable, positions, state, currencyIso, rate, origTiyin, null);
        }
        public MsGoodsDoc(String id, String entity, String number, LocalDate date, long sumTiyin, String orgId,
                          String agentId, String agentType, String description, boolean applicable, List<MsPos> positions) {
            this(id, entity, number, date, sumTiyin, orgId, agentId, agentType, description, applicable, positions, "");
        }
        public MsGoodsDoc(String id, String entity, String number, LocalDate date, long sumTiyin, String orgId,
                          String agentId, String agentType, String description, boolean applicable, List<MsPos> positions, String state) {
            this(id, entity, number, date, sumTiyin, orgId, agentId, agentType, description, applicable, positions, state, "", 1, sumTiyin);
        }
    }

    /** Kontragentning joriy balansi (tiyin; manfiy — bizga qarzdor). */
    public record MsBalance(String id, String name, long tiyin) {}

    public record MsStock(String productId, double qty, long costTiyin) {}

    /** MoySklad kunlik pul harakati: day — MoySklad (Moskva) sanasi, credit — kirim, debit — chiqim (tiyin). */
    public record MoneyDay(LocalDate day, long creditTiyin, long debitTiyin) {}
    public record MoneyPlot(List<MoneyDay> days, String raw) {}

    /**
     * 2026-12-04 (🤖 sinov): «Движение денежных средств» (report/money/plotseries) — bitta yuridik shaxs, kunma-kun. Kassa/hisob
     * korrektirovkasi JSON API'da yo'q; agar bu hisobot uni hisoblasa, «kun harakati − hujjatlar» qoldig'i korrektirovka kunini beradi.
     * Kunlar MoySklad vaqti (Moskva) bo'yicha; summalar tiyin deb olinadi (byaccount kabi) — raw bilan tekshiriladi. O'qilmasa — exception.
     */
    public MoneyPlot moneyPlot(String orgId, LocalDate from, LocalDate to) {
        String url = "report/money/plotseries?momentFrom=" + enc(from + " 00:00:00") + "&momentTo=" + enc(to + " 23:59:59")
                + "&interval=day&filter=" + enc("organization=" + ms.href("organization/" + orgId));
        JsonNode root = ms.fetchJsonQuiet(url);
        if (root == null) throw new IllegalStateException("MoySklad pul harakati hisoboti o'qilmadi (ruxsat yo'q yoki bo'sh javob)");
        List<MoneyDay> days = new ArrayList<>();
        for (JsonNode s : root.path("series")) {
            String d = s.path("date").asText("");
            if (d.length() < 10) continue;
            days.add(new MoneyDay(LocalDate.parse(d.substring(0, 10)), Math.round(s.path("credit").asDouble(0)), Math.round(s.path("debit").asDouble(0))));
        }
        String raw = root.toString();
        return new MoneyPlot(days, raw.length() > 1500 ? raw.substring(0, 1499) + "…" : raw);
    }

    /* ==================== ma'lumotnomalar ==================== */

    public List<MsOrg> orgs() {
        List<MsOrg> out = new ArrayList<>();
        for (JsonNode r : ms.listAll("entity/organization?limit=100", 5)) {
            String name = r.path("name").asText("");
            out.add(new MsOrg(r.path("id").asText(), name, r.path("legalTitle").asText(""), r.path("inn").asText(""), shortName(name)));
        }
        return out;
    }

    /** Har tashkilot: kassa (CASH) + uning hisoblari. Nomi — MoySklad'dagi «accountNumber» (bot boshqa joylarda ham shunday ataydi). */
    public List<MsAccount> accounts(List<MsOrg> orgs) {
        List<MsAccount> out = new ArrayList<>();
        for (MsOrg o : orgs) {
            out.add(new MsAccount(o.id() + ":" + CASH, o.id(), null, "Касса", "", "", true, false));
            for (JsonNode a : ms.listAll("entity/organization/" + o.id() + "/accounts?limit=100", 3)) {
                String num = a.path("accountNumber").asText("").trim();
                String id = a.path("id").asText();
                String digits = num.replaceAll("\\D", "");
                out.add(new MsAccount(o.id() + ":" + id, o.id(), id, num.isEmpty() ? id : num,
                        a.path("bankName").asText("").trim(), digits.length() >= 16 ? digits : "", looksCash(num),
                        a.path("isDefault").asBoolean(false)));
            }
        }
        return out;
    }

    /** Joriy qoldiqlar (Деньги → Остатки), kalit "<orgId>:CASH" / "<orgId>:<accountId>", TIYIN. */
    public Map<String, Long> balancesTiyin() {
        Map<String, Long> out = new LinkedHashMap<>();
        JsonNode root = ms.fetchJson("report/money/byaccount");
        if (root == null) throw new IllegalStateException("MoySklad pul qoldiqlari hisoboti o'qilmadi (ruxsat yo'q)");
        for (JsonNode r : root.path("rows")) {
            String org = ms.idOf(r.path("organization"));
            String acc = r.path("account").isMissingNode() || r.path("account").isNull() ? "" : ms.idOf(r.path("account"));
            out.merge(org + ":" + (acc.isEmpty() ? CASH : acc), Math.round(r.path("balance").asDouble(0)), Long::sum);
        }
        return out;
    }

    /** Qoldiqlar va davr boshidan bugungacha pul hujjatlari — bir-biriga mos surat. stable=false — 3 urinishda ham harakat to'xtamadi. */
    public record MoneySnap(Map<String, Long> balances, List<MsMoneyDoc> docs, boolean stable) {}

    /**
     * MoySklad jonli: qoldiqlar va hujjatlar alohida so'rovlarda o'qiladi, oradagi soniyalarda yangi hujjat tushsa
     * «qoldiq − harakat» hisobi o'sha hujjat summasiga siljiydi (2026-10-05 mashqida 1 320 000 farq shundan chiqdi).
     * Shuning uchun: qoldiq → hujjatlar → qoldiq; ikki qoldiq teng bo'lsa surat izchil, aks holda qayta (3 martagacha).
     */
    public MoneySnap moneySnapshot(LocalDate from, LocalDate to, Map<String, String> currencies) {
        Map<String, Long> b1 = balancesTiyin();
        for (int attempt = 1; ; attempt++) {
            List<MsMoneyDoc> docs = moneyDocs(from, to, null, currencies);
            Map<String, Long> b2 = balancesTiyin();
            if (b1.equals(b2)) return new MoneySnap(b2, docs, true);
            if (attempt >= 3) {
                log.info("MoySklad pul qoldiqlari o'qish davomida o'zgardi (3 urinish) — oxirgi surat olindi");
                return new MoneySnap(b2, docs, false);
            }
            b1 = b2;
        }
    }

    public Map<String, String> expenseItems() {
        Map<String, String> out = new LinkedHashMap<>();
        for (JsonNode r : ms.listAll("entity/expenseitem?limit=1000", 5)) out.put(r.path("id").asText(), r.path("name").asText(""));
        return out;
    }

    public Map<String, String> employees() {
        Map<String, String> out = new LinkedHashMap<>();
        for (JsonNode r : ms.listAll("entity/employee?limit=1000", 5)) out.put(r.path("id").asText(), r.path("name").asText(""));
        return out;
    }

    public Map<String, String> uoms() {
        Map<String, String> out = new LinkedHashMap<>();
        for (JsonNode r : ms.listAll("entity/uom?limit=1000", 5)) out.put(r.path("id").asText(), r.path("name").asText(""));
        return out;
    }

    /** Valyutalar: id → ISO; bazaviy valyuta "BASE" kaliti ostida (id). */
    public Map<String, String> currencies() {
        Map<String, String> out = new LinkedHashMap<>();
        for (JsonNode r : ms.listAll("entity/currency?limit=100", 2)) {
            out.put(r.path("id").asText(), r.path("isoCode").asText(""));
            if (r.path("default").asBoolean(false)) out.put("BASE", r.path("id").asText());
        }
        return out;
    }

    /* ==================== kontragent / tovar ==================== */

    /** Hamma kontragentlar yoki updatedFrom (bot vaqti) dan keyin o'zgarganlar. */
    public List<MsCounterparty> counterparties(LocalDateTime updatedFrom) {
        String q = "entity/counterparty?limit=1000" + (updatedFrom == null ? "" : "&filter=" + enc("updated>=" + ms.filterTime(updatedFrom)));
        List<MsCounterparty> out = new ArrayList<>();
        for (JsonNode r : ms.listAll(q, 200)) out.add(cp(r));
        return out;
    }

    /** Obyektlar soni (meta.size) — masalan "entity/counterparty". */
    public int count(String path) {
        JsonNode r = ms.fetchJson(path + (path.contains("?") ? "&" : "?") + "limit=1");
        return r == null ? 0 : r.path("meta").path("size").asInt(0);
    }

    public MsCounterparty counterparty(String id) {
        JsonNode r = ms.fetchJson("entity/counterparty/" + id);
        return r == null || r.path("id").asText("").isEmpty() ? null : cp(r);
    }

    private MsCounterparty cp(JsonNode r) {
        return new MsCounterparty(r.path("id").asText(), r.path("name").asText(""), r.path("phone").asText(""),
                r.path("email").asText(""), r.path("inn").asText(""), r.path("code").asText(""), r.path("archived").asBoolean(false),
                r.path("actualAddress").asText(r.path("legalAddress").asText("")).trim(), r.path("description").asText("").trim());
    }

    public List<MsProduct> products(LocalDateTime updatedFrom) {
        List<MsProduct> out = new ArrayList<>();
        String f = updatedFrom == null ? "" : "&filter=" + enc("updated>=" + ms.filterTime(updatedFrom));
        for (String e : List.of("product", "service"))
            for (JsonNode r : ms.listAll("entity/" + e + "?limit=1000" + f, 200))
                out.add(new MsProduct(r.path("id").asText(), e, r.path("name").asText(""), r.path("code").asText(""),
                        r.path("article").asText(""), ms.idOf(r.path("uom")), ms.idOf(r.path("supplier"))));
        return out;
    }

    public MsProduct product(String type, String id) {
        JsonNode r = ms.fetchJson("entity/" + type + "/" + id);
        if (r == null || r.path("id").asText("").isEmpty()) return null;
        return new MsProduct(r.path("id").asText(), type, r.path("name").asText(""), r.path("code").asText(""),
                r.path("article").asText(""), ms.idOf(r.path("uom")), ms.idOf(r.path("supplier")));
    }

    /** Sana boshidagi (00:00, bot vaqti) ombor qoldig'i: faqat musbat qoldiqli tovarlar, tannarx bilan. Manfiylar soni — negOut[0]. */
    public List<MsStock> stockAt(LocalDate date, int[] negOut) {
        String moment = ms.filterTime(date.atStartOfDay());
        List<MsStock> out = new ArrayList<>();
        int neg = 0;
        for (JsonNode r : ms.listAll("report/stock/all?limit=1000&filter=" + enc("moment=" + moment), 200)) {
            if (!"product".equals(r.path("meta").path("type").asText(""))) continue;
            double q = r.path("stock").asDouble(0);
            if (q < 0) { neg++; continue; }
            if (q == 0) continue;
            out.add(new MsStock(ms.idOf(r), q, Math.round(r.path("price").asDouble(0))));
        }
        if (negOut != null && negOut.length > 0) negOut[0] = neg;
        return out;
    }

    /** Sana boshidagi qoldiq soni, manfiylari bilan (tovar id → son) — ➖ minuslar hisobi uchun. */
    public Map<String, Double> stockQty(LocalDate date) {
        Map<String, Double> out = new HashMap<>();
        for (JsonNode r : ms.listAll("report/stock/all?limit=1000&filter=" + enc("moment=" + ms.filterTime(date.atStartOfDay())), 200))
            if ("product".equals(r.path("meta").path("type").asText(""))) out.put(ms.idOf(r), r.path("stock").asDouble(0));
        return out;
    }

    /* ==================== hujjatlar ==================== */

    /**
     * Pul hujjatlari: sana [from, to] (bot vaqti, kun bo'yicha), ixtiyoriy updatedFrom. to == null — yuqori chegarasiz.
     * Biror tur 403 (ruxsat yo'q) bo'lsa — qolganlari o'qiladi va {@link MsPartialRead} (o'qilganlari + yiqilgan turlar) tashlanadi;
     * chaqiruvchi faqat o'sha turni to'xtatadi. 401 — {@link uz.kassa.service.moysklad.MsAuthException}, hammasi to'xtaydi.
     */
    public List<MsMoneyDoc> moneyDocs(LocalDate from, LocalDate to, LocalDateTime updatedFrom, Map<String, String> currencies) {
        List<MsMoneyDoc> out = new ArrayList<>();
        Set<String> forbidden = new LinkedHashSet<>();
        for (String e : MONEY_ENTITIES) {
            try { out.addAll(moneyDocs(e, from, to, updatedFrom, currencies)); }
            catch (uz.kassa.service.moysklad.MsAuthException ex) {
                if (!ex.forbidden()) throw ex;
                forbidden.add(e);
            }
        }
        if (!forbidden.isEmpty()) throw new MsPartialRead(out, forbidden);
        return out;
    }

    /**
     * 2026-12-03 (7-band): davr boshidan oldinga ko'chirilgan (moment &lt; start) va updatedFrom dan keyin o'zgargan pul hujjatlari —
     * inkremental yurish ularni Adesk'dan oladi (avval faqat kunlik to'liq yurishda). 403 bo'lgan tur o'tkazib yuboriladi.
     */
    public List<MsMoneyDoc> moneyMovedBefore(LocalDate start, LocalDateTime updatedFrom, Map<String, String> currencies) {
        List<MsMoneyDoc> out = new ArrayList<>();
        String base = currencies == null ? "" : currencies.getOrDefault("BASE", "");
        for (String e : MONEY_ENTITIES) {
            try {
                for (JsonNode r : ms.listAll("entity/" + e + "?limit=1000&filter=" + enc(movedFilter(start, updatedFrom)), 20))
                    out.add(toMoney(r, e, currencies == null ? Map.of() : currencies, base, start));
            } catch (uz.kassa.service.moysklad.MsAuthException ex) {
                if (!ex.forbidden()) throw ex;
            }
        }
        return out;
    }

    /** 2026-12-03 (7-band): davr boshidan oldinga ko'chirilgan va updatedFrom dan keyin o'zgargan tovar hujjatlari id'lari. */
    public List<String> goodsMovedBefore(String entity, LocalDate start, LocalDateTime updatedFrom) {
        List<String> out = new ArrayList<>();
        try {
            for (JsonNode r : ms.listAll("entity/" + entity + "?limit=1000&filter=" + enc(movedFilter(start, updatedFrom)), 20))
                out.add(r.path("id").asText());
        } catch (uz.kassa.service.moysklad.MsAuthException ex) {
            if (!ex.forbidden()) throw ex;
        }
        return out;
    }

    private String movedFilter(LocalDate start, LocalDateTime updatedFrom) {
        return "moment<" + ms.filterTime(start.atStartOfDay()) + ";updated>=" + ms.filterTime(updatedFrom);
    }

    /** «Взаиморасчеты» hisoboti: hamma kontragentlarning joriy balansi. */
    public List<MsBalance> counterpartyBalances() {
        List<MsBalance> out = new ArrayList<>();
        for (JsonNode r : ms.listAll("report/counterparty?limit=1000", 200))
            out.add(new MsBalance(ms.idOf(r.path("counterparty")), r.path("counterparty").path("name").asText(""), Math.round(r.path("balance").asDouble(0))));
        return out;
    }

    /** «Корректировка взаиморасчетов»: sumTiyin ISHORALI (manfiy — kontragentning bizga qarzi oshadi). to == null — chegarasiz. */
    public List<MsMoneyDoc> debtCorrections(LocalDate from, LocalDate to, Map<String, String> currencies) {
        return moneyDocs("counterpartyadjustment", from, to, null, currencies);
    }

    /** Bitta tur pul hujjatlari (masalan 403 dan keyin orqada qolgan tur o'z kursoridan o'qilganda). */
    public List<MsMoneyDoc> moneyDocs(String entity, LocalDate from, LocalDate to, LocalDateTime updatedFrom, Map<String, String> currencies) {
        List<MsMoneyDoc> out = new ArrayList<>();
        String base = currencies.getOrDefault("BASE", "");
        for (JsonNode r : ms.listAll("entity/" + entity + "?limit=1000&filter=" + enc(period(from, to, updatedFrom)), 400))
            out.add(toMoney(r, entity, currencies, base, from));
        return out;
    }

    private MsMoneyDoc toMoney(JsonNode r, String e, Map<String, String> currencies, String base, LocalDate fallback) {
        String org = ms.idOf(r.path("organization"));
        String acc = r.path("organizationAccount").isMissingNode() ? "" : ms.idOf(r.path("organizationAccount"));
        String cur = ms.idOf(r.path("rate").path("currency"));
        double rate = r.path("rate").path("value").asDouble(0);
        long orig = Math.round(r.path("sum").asDouble(0));
        boolean foreign = !cur.isEmpty() && !base.isEmpty() && !cur.equals(base);
        long sum = foreign && rate > 0 ? Math.round(orig * rate) : orig;
        LocalDateTime m = ms.dtOf(r, "moment");
        return new MsMoneyDoc(r.path("id").asText(), e, r.path("name").asText(""),
                m == null ? fallback : m.toLocalDate(), ms.dtOf(r, "updated"), sum, orig,
                foreign ? currencies.getOrDefault(cur, "") : "", foreign ? rate : 1,
                org, org + ":" + (acc.isEmpty() ? CASH : acc),
                ms.idOf(r.path("agent")), r.path("agent").path("meta").path("type").asText(""),
                r.path("expenseItem").isMissingNode() ? "" : ms.idOf(r.path("expenseItem")),
                r.path("description").asText("").trim(), r.path("paymentPurpose").asText("").trim(),
                r.path("applicable").asBoolean(true));
    }

    /**
     * 🤖 Bitta pul hujjati id bo'yicha (korzinadagi ham: MoySklad uni applicable=false qiladi). Topilmasa — bo'sh.
     * Ro'yxat bilan bir xil o'girish (toMoney) — natija moneyDocs dagidek.
     */
    public Optional<MsMoneyDoc> moneyDoc(String entity, String id) {
        JsonNode r = fetchOne("entity/" + entity + "/" + id);
        if (r == null) return Optional.empty();
        Map<String, String> cur = currencies();
        return Optional.of(toMoney(r, entity, cur, cur.getOrDefault("BASE", ""), null));
    }

    /** 🤖 Bitta tovar hujjati (pozitsiyalari bilan) id bo'yicha; korzinadagi — applicable=false. */
    public Optional<MsGoodsDoc> goodsDoc(String entity, String id) {
        JsonNode r = fetchOne("entity/" + entity + "/" + id + "?expand=positions,state");
        return r == null ? Optional.empty() : Optional.of(toGoods(r, entity, null, null, true));
    }

    /** Hujjat havolasi: raqam bo'yicha qidiruvda (raqam takrorlanishi mumkin: 14729, FK-1-321, 16044 2025/2026). */
    public record MsDocRef(String entity, String id, String number, LocalDate date) {}

    /** 🤖 Raqam bo'yicha hujjatlar (korzinadagilar ro'yxatda bo'lmaydi). */
    public List<MsDocRef> findByNumber(String entity, String number) {
        List<MsDocRef> out = new ArrayList<>();
        for (JsonNode r : ms.listAll("entity/" + entity + "?filter=" + enc("name=" + number) + "&limit=20", 1)) {
            LocalDateTime m = ms.dtOf(r, "moment");
            out.add(new MsDocRef(entity, r.path("id").asText(), r.path("name").asText(""), m == null ? null : m.toLocalDate()));
        }
        return out;
    }

    /**
     * id bo'yicha bitta hujjat. Faqat haqiqiy 404 — null («hujjat yo'q»). Ruxsat yo'q (401/403 → fetchJson null) yoki boshqa
     * xato — exception: o'qilmagan hujjat «o'chirilgan» deb hisoblanmasin (aks holda tirik hujjatning Adesk yozuvi o'chirilardi).
     */
    private JsonNode fetchOne(String path) {
        JsonNode r;
        try {
            r = ms.fetchJson(path);
        } catch (Exception e) {
            if (String.valueOf(e.getMessage()).contains("HTTP 404")) return null;
            throw e;
        }
        if (r == null) throw new IllegalStateException("MoySklad hujjatni o'qishga ruxsat bermadi (" + path + ")");
        return r.has("id") ? r : null;
    }

    /**
     * B8: MoySklad «Прибыльность» (report/profit/byproduct) [from, to] — {Выручка, Себестоимость} tiyinda:
     * Выручка = sellSum − returnSum, Себестоимость = sellCostSum − returnCostSum (2026-11-30 user). Kunlar — Toshkent bo'yicha.
     */
    public long[] profit(LocalDate from, LocalDate to) {
        String q = "report/profit/byproduct?limit=1000&momentFrom=" + enc(ms.filterTime(from.atStartOfDay()))
                + "&momentTo=" + enc(ms.filterTime(to.plusDays(1).atStartOfDay()));
        double sell = 0, sellCost = 0, ret = 0, retCost = 0;
        for (JsonNode r : ms.listAll(q, 50)) {
            sell += r.path("sellSum").asDouble(0);
            sellCost += r.path("sellCostSum").asDouble(0);
            ret += r.path("returnSum").asDouble(0);
            retCost += r.path("returnCostSum").asDouble(0);
        }
        return new long[]{Math.round(sell - ret), Math.round(sellCost - retCost)};
    }

    /** Qaytarilgan tovarning bitta birlik tannarxi (tovar id → tiyin), [from, to] uchun o'rtacha; tannarxsizlari yo'q. */
    public Map<String, Long> returnCosts(LocalDate from, LocalDate to) {
        String q = "report/profit/byproduct?limit=1000&momentFrom=" + enc(ms.filterTime(from.atStartOfDay()))
                + "&momentTo=" + enc(ms.filterTime(to.plusDays(1).atStartOfDay()));
        Map<String, Long> out = new HashMap<>();
        for (JsonNode r : ms.listAll(q, 50)) {
            double qty = r.path("returnQuantity").asDouble(0), cost = r.path("returnCostSum").asDouble(0);
            if (qty > 0 && cost > 0) out.put(ms.idOf(r.path("assortment")), Math.round(cost / qty));
        }
        return out;
    }

    /** Arxivdagi tovarlar: qoldiq hisobotida ko'rinmasligi mumkin. */
    public Set<String> archivedProducts() {
        Set<String> out = new HashSet<>();
        for (JsonNode r : ms.listAll("entity/product?limit=1000&filter=" + enc("archived=true"), 200)) out.add(r.path("id").asText());
        return out;
    }

    /** Tovar hujjatlari (pozitsiyalari bilan): supply / demand / salesreturn / purchasereturn. */
    public List<MsGoodsDoc> goodsDocs(String entity, LocalDate from, LocalDate to, LocalDateTime updatedFrom) {
        List<MsGoodsDoc> out = new ArrayList<>();
        Map<String, String>[] cache = new Map[1];
        for (JsonNode r : ms.listAll("entity/" + entity + "?limit=100&expand=positions,state&filter=" + enc(period(from, to, updatedFrom)), 2000))
            out.add(toGoods(r, entity, from, cache, true));
        return out;
    }

    /** Tovar hujjati JSON → MsGoodsDoc. cache — valyutalar (bir marta o'qiladi); null — shu chaqiruvning o'zida o'qiladi. */
    @SuppressWarnings("unchecked")
    private MsGoodsDoc toGoods(JsonNode r, String entity, LocalDate fallback, Map<String, String>[] cache, boolean withPositions) {
        if (cache == null) cache = new Map[1];
        // valyuta: pul hujjatlaridagidek hujjatning o'z kursi bilan asosiy valyutaga (so'm) o'giriladi
        String cur = ms.idOf(r.path("rate").path("currency"));
        double rate = r.path("rate").path("value").asDouble(0);
        if (cache[0] == null && !cur.isEmpty()) cache[0] = currencies();
        Map<String, String> currencies = cache[0];
        String base = currencies == null ? "" : currencies.getOrDefault("BASE", "");
        boolean foreign = !cur.isEmpty() && !base.isEmpty() && !cur.equals(base);
        // kurs kiritilmagan (MoySklad'da deyarli bo'lmaydi) — butun sinxron to'xtamaydi: o'girilmaydi, izohda «kurs yo'q»
        double k = foreign && rate > 0 ? rate : 1;
        String iso = !foreign ? "" : currencies.getOrDefault(cur, "?") + (rate > 0 ? "" : " (kurs yo'q)");
        JsonNode pos = r.path("positions");
        List<JsonNode> rows = new ArrayList<>();
        pos.path("rows").forEach(rows::add);
        // 2026-12-03: yengil o'qish (faqat summa) pozitsiyalarni alohida so'ramaydi — N+1 (3 oyda ~6 000 so'rov) solishtirishni to'xtatardi
        if (withPositions && pos.path("meta").path("size").asInt(rows.size()) > rows.size())   // 1000+ pozitsiya — alohida o'qiladi
            rows = ms.listAll("entity/" + entity + "/" + r.path("id").asText() + "/positions?limit=1000", 20);
        List<MsPos> ps = new ArrayList<>();
        for (JsonNode p : rows) {
            double disc = p.path("discount").asDouble(0);
            long price = Math.round(p.path("price").asDouble(0) * (1 - disc / 100.0) * k);
            ps.add(new MsPos(ms.idOf(p.path("assortment")), p.path("assortment").path("meta").path("type").asText(""),
                    p.path("quantity").asDouble(0), price));
        }
        LocalDateTime m = ms.dtOf(r, "moment");
        long orig = Math.round(r.path("sum").asDouble(0));
        return new MsGoodsDoc(r.path("id").asText(), entity, r.path("name").asText(""), m == null ? fallback : m.toLocalDate(),
                Math.round(orig * k), ms.idOf(r.path("organization")), ms.idOf(r.path("agent")),
                r.path("agent").path("meta").path("type").asText(""), r.path("description").asText("").trim(),
                r.path("applicable").asBoolean(true), ps, r.path("state").path("name").asText("").trim(), iso, k, orig,
                ms.dtOf(r, "updated"));
    }

    /** 🤖 Tovar hujjatlari pozitsiyalarisiz (solishtirish uchun: 1000 tadan, tez). */
    @SuppressWarnings("unchecked")
    public List<MsGoodsDoc> goodsDocsLite(String entity, LocalDate from, LocalDate to) {
        List<MsGoodsDoc> out = new ArrayList<>();
        Map<String, String>[] cache = new Map[1];
        for (JsonNode r : ms.listAll("entity/" + entity + "?limit=1000&filter=" + enc(period(from, to, null)), 400))
            out.add(toGoods(r, entity, from, cache, false));
        return out;
    }

    /** Davrdagi o'tkazilgan hujjatlar soni (solishtirish va Adesk'ka o'tmaydigan списание/оприходование uchun). */
    /**
     * 2026-12-04: Adesk'ka o'tadigan hujjatlar soni — bot qoidasi bilan bir xil: проведён va summa > 0 (sinxron: !applicable || sum <= 0 —
     * o'tmaydi). Avval solishtirish «проведён» sonidan SKIP bog'lanishlarni ayirardi — проведён emas hujjatlar ikki marta ayirilardi.
     */
    public int countTransferable(String entity, LocalDate from, LocalDate to) {
        JsonNode r = ms.fetchJson("entity/" + entity + "?limit=1&filter=" + enc(period(from, to, null) + ";applicable=true;sum>0"));
        return r == null ? 0 : r.path("meta").path("size").asInt(0);
    }

    public int countDocs(String entity, LocalDate from, LocalDate to) {
        JsonNode r = ms.fetchJson("entity/" + entity + "?limit=1&filter=" + enc(period(from, to, null) + ";applicable=true"));
        return r == null ? 0 : r.path("meta").path("size").asInt(0);
    }

    /** MoySklad filtri: moment kun oralig'i (bot vaqti → Moskva) va ixtiyoriy updated>=. */
    private String period(LocalDate from, LocalDate to, LocalDateTime updatedFrom) {
        StringBuilder f = new StringBuilder("moment>=" + ms.filterTime(from.atStartOfDay()));
        if (to != null) f.append(";moment<=").append(ms.filterTime(to.atTime(LocalTime.of(23, 59, 59))));
        if (updatedFrom != null) f.append(";updated>=").append(ms.filterTime(updatedFrom));
        return f.toString();
    }

    /* ==================== yordamchilar ==================== */

    /** «001 NSB New Star Bukhara МЧЖ 302037932» → «001 NSB». */
    static String shortName(String name) {
        String[] t = name.replace("\"", "").replace("'", "").trim().split("\\s+");
        if (t.length >= 2) return t[0] + " " + t[1];
        return name.trim();
    }

    /** Hisob nomidan naqd ekanini taxmin qilish («Kassa 1 Naqd UZS», «Касса Доллар USD»). */
    static boolean looksCash(String name) {
        String n = name.toLowerCase();
        return n.contains("naqd") || n.contains("касса") || n.contains("kassa") || n.contains("налич") || n.contains("нақд");
    }

    private static String enc(String s) { return URLEncoder.encode(s, StandardCharsets.UTF_8); }
}
