package uz.kassa.service.adesk;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import uz.kassa.config.AppProps;
import uz.kassa.service.SettingsService;

import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * 📒 Adesk integratsiyasi sozlamalari (settings jadvali; standart qiymatlar kodda, docs/ADESK.md §6).
 * Hamma summalar Adesk'ka bazaviy valyutada (UZS) yuboriladi.
 */
@Component
@RequiredArgsConstructor
public class AdeskConfig {

    public static final String ENABLED   = "adesk.enabled";
    public static final String TOKEN     = "adesk.token";
    /** Davr boshi (yyyy-MM-dd) — shu sanadan boshlab hujjatlar o'tkaziladi, boshlang'ich qoldiqlar shu sanaga. */
    public static final String START     = "adesk.start";
    /** Davr oxiri (yyyy-MM-dd); bo'sh — bugungacha (doimiy sinxron). Birinchi bosqich: faqat sentabr. */
    public static final String END       = "adesk.end";
    public static final String CURRENCY  = "adesk.currency";
    /** Ombor boshlang'ich partiyalari qaysi yuridik shaxs balansida (MoySklad organization id). */
    public static final String STOCK_ORG = "adesk.stockOrg";
    public static final String CAT_INCOME   = "adesk.cat.income";
    public static final String CAT_TRANSFER = "adesk.cat.transfer";
    /** Adesk'da qo'lda kiritilgan operatsiyalarni MoySklad'ga yozish (1 — yoqiq). Standart: o'chiq. */
    public static final String REVERSE   = "adesk.reverse";
    /**
     * MoySklad'da kiritilgan perevodlarni (chiqim «Перемещение» + kirim, bir kunda) Adesk'da bitta «Перевод между счетами»
     * qilish (1 — yoqiq). Standart: O'CHIQ — user talabi (2026-10-09): mavjud raqam/hujjat/hisobot o'zidan o'zgarmasin.
     */
    public static final String TR_CONVERT = "adesk.trConvert";
    /** B7 (E8): chakana savdo (retaildemand / retailsalesreturn) Adesk majburiyatlariga. Standart o'chiq. */
    public static final String RETAIL = "adesk.retail";
    /** B8: xodim xatosi voqealari navbati (kunlik hisobotda yuboriladi) va oxirgi yuborilgan kun. */
    public static final String STAFF_QUEUE = "adesk.staffQueue", STAFF_SENT = "adesk.staffSent";
    /** B7: bot yaratgan/topgan Adesk «Розничный покупатель» kontragenti id (MoySklad'da shu nomli kontragent bog'lanmagan bo'lsa). */
    public static final String RETAIL_BUYER = "adesk.retailBuyer";
    /** Hisoblar bog'lash jadvali (JSON {msKey: adeskId, 0 — yangi yaratiladi}) va uning tasdiqlangani (1). */
    /** Adesk «проект» (operatsiyalar shu proyektga yoziladi; nom bo'yicha topiladi). «-» — proyektsiz. */
    public static final String PROJECT = "adesk.project";
    /** Hamma firma bitta (asosiy) yuridik shaxs ostida (standart: ha — Adesk tarifi 3 ta yuridik shaxsga ruxsat beradi). */
    public static final String SINGLE_LE = "adesk.singleLe";
    public static final String ACC_MAP = "adesk.accMap";
    public static final String ACC_CONFIRMED = "adesk.accConfirmed";
    /** Uzilgan MoySklad hisoblari (vergulli msKey): Adesk'ka umuman o'tmaydi, hisob ham yaratilmaydi. */
    public static final String ACC_OFF = "adesk.accOff";
    /** Adesk statyalari (vergulli id) — majburiyat hisobida, kontragentsiz operatsiyani rad etadi: o'z firmaga chiqimda ham kontragent qo'yiladi. */
    public static final String NEED_CTR = "adesk.catNeedCtr";
    /** Kunlik solishtirish hisoboti vaqti (HH:mm) va chatlari (vergulli; bo'sh — SuperAdmin/buxgalterlarga). */
    public static final String REPORT_TIME  = "adesk.report.time";
    public static final String REPORT_CHATS = "adesk.report.chats";
    public static final String REPORT_SENT  = "adesk.report.sent";
    /** Adesk → MoySklad tezkor tekshiruv oralig'i, daqiqa (faqat Adesk'da qo'lda kiritilganlar; standart 2). */
    public static final String REVERSE_INTERVAL = "adesk.reverseInterval";
    /** Oddiy (inkremental) sinxron oralig'i, daqiqa. */
    public static final String INTERVAL  = "adesk.interval";
    /** Adesk API'ga soniyasiga nechta so'rov. */
    public static final String RPS       = "adesk.rps";
    /** Inkremental kursorlar: adesk.cur.<tur> (bot vaqti, ISO). */
    public static final String CURSOR    = "adesk.cur.";
    public static final String FENCE_OFF = "adesk.fenceOff";
    /**
     * B3 (E12): yurish holati «RUNNING|vaqt» (boshida), «OK|vaqt» (muvaffaqiyat), «FAILED|vaqt» (xato) yoki «STOPPED|vaqt» (⏹).
     * Bot yonganda RUNNING qolgan bo'lsa — yurish server o'chishi bilan uzilgan: darhol to'liq sinxron (catch-up).
     */
    public static final String RUN_STATE = "adesk.run.state";
    /** Oxirgi muvaffaqiyatli TO'LIQ sinxron vaqti (ISO, bot vaqti): 24 soatdan eski bo'lsa bot yonganda to'liq sinxron. */
    public static final String LAST_FULL_OK = "adesk.lastFullOk";
    /** Yurituvchining «tirik» belgisi (ISO, 5 daqiqada bir): server qancha o'chiq bo'lganini bilish uchun. */
    public static final String HEARTBEAT = "adesk.heartbeat";
    /**
     * B4 (E2): boshlang'ich qoldiq muzlatilgan (1): openings() qayta hisoblamaydi — qiymatlar adesk_link (ACCOUNT) hash'ida;
     * har to'liq sinxronda MoySklad qoldig'idagi farq «Корректировка остатков» operatsiyasi bo'lib yoziladi.
     */
    public static final String OPENING_FROZEN = "adesk.openingFrozen";
    /** «🧊 Muzlatish» ekranidagi tasdiqlanmagan qiymatlar: «hisobKaliti=tiyin;…». */
    public static final String OPENING_DRAFT = "adesk.openingDraft";
    /** Ma'lum korrektirovkalar (sana va raqami bilan yoziladi): «hisobKaliti|yyyy-MM-dd|raqam|±tiyin;…». */
    public static final String KNOWN_ADJ = "adesk.knownAdj";
    /** Korrektirovka statyasi nomi (Adesk'da kirim va chiqim; P&L'dan tashqari bo'lishi kerak). */
    public static final String CAT_ADJUST = "adesk.cat.adjust";
    /**
     * Statyani P&L'dan chiqaradigan Adesk API maydoni (yaratishda yuboriladi), masalan «pnl_section=exclude». Bo'sh — yuborilmaydi
     * (Adesk'da statya qo'lda belgilanadi). Adesk v1 hujjati bu maydonni tasdiqlamagan — shuning uchun sozlama.
     */
    public static final String PNL_EXCLUDE = "adesk.pnlExcludeParam";

    /** B5: MoySklad'da o'zgargan statyalar (kunlik hisobot uchun, yuborilgach tozalanadi): «msId|№|sana|eski|yangi» qatorlari. */
    public static final String CAT_CHANGES = "adesk.catChanges";

    /**
     * 2026-12-04 (🤖 avtomat 📝): «off» (asl — korrektirovka aniqlangan kun bilan), «preview» (faqat eslatma: nima qilardi), «on»
     * (MoySklad audit'idan sana va raqam olib 📝 ro'yxatiga yozadi). AUTO_ADJ_FROM — oxirgi tugagan korrektirovka bosqichi boshlangan
     * vaqt (audit oynasi shundan), AUTO_ADJ_LOG — o'sha bosqich eslatmalari (MCP adesk_ms_corrections ko'rsatadi).
     */
    public static final String AUTO_ADJ = "adesk.autoAdj", AUTO_ADJ_FROM = "adesk.autoAdjFrom", AUTO_ADJ_LOG = "adesk.autoAdjLog";

    /**
     * 2026-12-04 (user: «sodda va ishlaydigan yechim»): Adesk ОПиУ xaridor qaytarishini Выручка'dan ayirmaydi (Adesk'da qaytarish turi
     * yo'q, manfiy otgruzka rad etiladi). 🧮 da Выручка farqi aynan o'sha oy qaytarishlariga teng bo'lsa — ⚠️ emas, ℹ️ izoh. «0» — avvalgi ⚠️.
     */
    public static final String PNL_RETURNS_OK = "adesk.pnlReturnsOk";

    /** 2026-12-25 «💳 Eski qarzlar»: корректировка взаиморасчетов har sinxronda o'tadi (1) — standart o'chiq; tasdiqlangan boshlang'ich jami (tiyin). */
    public static final String DEBT_ADJ = "adesk.debtCorrections", DEBT_TOTAL = "adesk.debtOpeningTotal";

    public boolean debtCorrections() { return "1".equals(settings.get(DEBT_ADJ).orElse("0").trim()); }
    public void setDebtCorrections(boolean on) { settings.set(DEBT_ADJ, on ? "1" : "0"); }

    /** 2026-12-26 «🧰 Xizmat xarajatlari»: xizmat priyomkasi o'sha sanada себестоимость'ga yoziladi (1) — standart o'chiq. */
    public static final String SVC_COST = "adesk.serviceCosts";
    public boolean serviceCosts() { return "1".equals(settings.get(SVC_COST).orElse("0").trim()); }
    public void setServiceCosts(boolean on) { settings.set(SVC_COST, on ? "1" : "0"); }

    /** 2026-12-26 «📦 Ombor hujjatlari»: списание va оприходование har sinxronda o'tadi (1) — standart o'chiq. */
    public static final String STOCK_DOCS = "adesk.stockDocs";
    public boolean stockDocs() { return "1".equals(settings.get(STOCK_DOCS).orElse("0").trim()); }
    public void setStockDocs(boolean on) { settings.set(STOCK_DOCS, on ? "1" : "0"); }

    /** 2026-12-26 «➖ Minuslar»: MoySklad'da minusni yopgan kirim Adesk omborini oshirmaydi (1) — standart o'chiq. */
    public static final String STOCK_MINUS = "adesk.stockMinus";
    public boolean stockMinus() { return "1".equals(settings.get(STOCK_MINUS).orElse("0").trim()); }
    public void setStockMinus(boolean on) { settings.set(STOCK_MINUS, on ? "1" : "0"); }

    /** 2026-12-26 «↩️ Qaytgan tovar»: xaridor qaytargan va oy oxirida omborda qolgan tovar Adesk omboriga kiradi (1) — standart o'chiq. */
    public static final String STOCK_RETURNS = "adesk.stockReturns";
    public boolean stockReturns() { return "1".equals(settings.get(STOCK_RETURNS).orElse("0").trim()); }
    public void setStockReturns(boolean on) { settings.set(STOCK_RETURNS, on ? "1" : "0"); }

    /** 2026-12-26 «🏁 Boshlang'ich son»: davr boshidagi son MoySklad'dagiga tenglanadi (1) — standart o'chiq. */
    public static final String STOCK_BATCHES = "adesk.stockBatches";
    public boolean stockBatches() { return "1".equals(settings.get(STOCK_BATCHES).orElse("0").trim()); }
    public void setStockBatches(boolean on) { settings.set(STOCK_BATCHES, on ? "1" : "0"); }

    /**
     * 2026-12-27 «🟰 Tenglik»: yangi оприходование, qarz korrektirovkasi va yaxlitlash farqining foyda tomoni o'zi yoziladi (1) — standart o'chiq.
     * LEVEL_FROM — shu sanadan boshlab hisoblanadi: undan oldingi farqlar Adesk'da qo'lda yozilgan, ikki marta yozilmasin.
     */
    public static final String LEVEL = "adesk.level", LEVEL_ROUND = "adesk.levelRound", LEVEL_FROM = "adesk.levelFrom", LEVEL_PRODUCT = "adesk.levelProduct";
    public boolean level() { return "1".equals(settings.get(LEVEL).orElse("0").trim()); }
    public void setLevel(boolean on) { settings.set(LEVEL, on ? "1" : "0"); }
    /** Tiyinlar farqi (oyiga bitta yozuv) — alohida: avval 🧮 hisobi qo'lda yozilgan summalar bilan solishtiriladi. */
    public boolean levelRound() { return level() && "1".equals(settings.get(LEVEL_ROUND).orElse("0").trim()); }
    public void setLevelRound(boolean on) { settings.set(LEVEL_ROUND, on ? "1" : "0"); }
    public LocalDate levelFrom() {
        LocalDate d = LocalDate.of(2026, 12, 27);
        try { d = settings.get(LEVEL_FROM).filter(s -> !s.isBlank()).map(s -> LocalDate.parse(s.trim())).orElse(d); }
        catch (java.time.DateTimeException ignore) { /* noto'g'ri yozilgan — standart sana */ }
        return d.isBefore(start()) ? start() : d;
    }
    /** Yozuv shu nomli Adesk xizmati bilan yoziladi. */
    public String levelProduct() { return settings.get(LEVEL_PRODUCT).filter(s -> !s.isBlank()).orElse("Kurs farqi").trim(); }

    /** 2026-12-26 «👤 To'lov egalari»: MoySklad'da egasi almashgan to'lov Adesk'da ham almashadi (1) — standart o'chiq, faqat ro'yxat. */
    public static final String PAY_AGENTS = "adesk.payAgents";
    public boolean payAgents() { return "1".equals(settings.get(PAY_AGENTS).orElse("0").trim()); }
    public void setPayAgents(boolean on) { settings.set(PAY_AGENTS, on ? "1" : "0"); }

    public boolean pnlReturnsExplained() { return !"0".equals(settings.get(PNL_RETURNS_OK).orElse("1").trim()); }

    public String autoAdj() {
        String v = settings.get(AUTO_ADJ).orElse("").trim();
        return "preview".equals(v) || "on".equals(v) ? v : "off";
    }

    public void setAutoAdj(String mode) { settings.set(AUTO_ADJ, "preview".equals(mode) || "on".equals(mode) ? mode : "off"); }

    public boolean openingFrozen() { return "1".equals(settings.get(OPENING_FROZEN).orElse("0").trim()); }

    public String catAdjust() { return cleanCat(settings.get(CAT_ADJUST).orElse(""), "Корректировка остатков"); }

    public java.util.Map<String, String> pnlExcludeParam() {
        java.util.Map<String, String> m = new java.util.LinkedHashMap<>();
        for (String p : settings.get(PNL_EXCLUDE).orElse("").split("[&;]")) {
            int eq = p.indexOf('=');
            if (eq > 0 && eq < p.length() - 1) m.put(p.substring(0, eq).trim(), p.substring(eq + 1).trim());
        }
        return m;
    }
    /** Oxirgi ishga tushish natijasi (matn) — panelda ko'rsatiladi. */
    public static final String LAST_RUN  = "adesk.lastRun";
    /** Oxirgi solishtirish qisqa natijasi. */
    public static final String LAST_CHECK = "adesk.lastCheck";

    /** 🤖 MCP (Claude orqali farqlarni topish va tuzatish): 1 — yoqiq; standart o'chiq — /mcp va /oauth 404. */
    public static final String MCP = "adesk.mcp";

    public static final String TRANSFER_PURPOSE = "Перемещение собственных средств";

    private final SettingsService settings;
    private final AppProps props;

    public ZoneId zone() { return props.zoneId(); }

    public LocalDate today() { return LocalDate.now(zone()); }

    /** Q12 verify_only (test bot): Adesk sinxroni (rejadagi tick) va 🤖 MCP tuzatishini bajarish o'chiq. */
    public boolean verifyOnly() { return props.isVerifyOnly(); }

    private volatile boolean hostChecked;
    private volatile String hostWhy;

    /**
     * B2.1 (E10): bu nusxa Adesk'ni boshqaradimi. null — ha; matn — yo'q (sababi panelda ko'rsatiladi, Adesk'ka so'rov ketmaydi).
     * 27–28.10 va 28.11 da kompyuterdagi nusxa haqiqiy token bilan ishlab minglab takror yaratgan. .env dagi ADESK_HOST host mashina
     * nomi bilan solishtiriladi; mashina nomi docker-compose ulagan /etc/hostname faylidan o'qiladi (konteyner hostname'i har qayta
     * yaratishda o'zgaradi va .env bilan birga ko'chirilgan nusxada ham bir xil bo'lib qoladi). Natija jarayon davomida o'zgarmaydi.
     */
    public String hostGuard() {
        if (hostChecked) return hostWhy;
        String want = props.getAdesk().getHost() == null ? "" : props.getAdesk().getHost().trim();
        String file = props.getAdesk().getHostFile();
        String here = "";
        try { here = java.nio.file.Files.readString(java.nio.file.Path.of(file)).trim(); } catch (Exception ignored) { }
        String why;
        if (here.isEmpty())
            why = "Server nomi o'qilmadi (" + file + " — docker-compose'da /etc/hostname ulanmagan). Adesk sinxroni o'chiq.";
        else if (want.isEmpty())
            why = "ADESK_HOST kiritilmagan — Adesk sinxroni o'chiq. Faqat Adesk'ni boshqaradigan serverdagi .env ga ADESK_HOST=" + here + " qo'shing.";
        else if (!want.equalsIgnoreCase(here))
            why = "Bu nusxa Adesk'ni boshqarmaydi: ADESK_HOST=" + want + ", bu mashina — " + here + ". Ikkinchi nusxa dublikat yaratmasligi uchun Adesk sinxroni o'chiq.";
        else why = null;
        hostWhy = why;
        hostChecked = true;
        return why;
    }

    public boolean enabled() { return "1".equals(settings.get(ENABLED).orElse("0").trim()); }
    public void setEnabled(boolean on) { settings.set(ENABLED, on ? "1" : "0"); }

    /** Amaldagi token: bot ichidan kiritilgani, bo'lmasa .env dagi ADESK_TOKEN. */
    public String token() {
        String t = settings.get(TOKEN).orElse("").trim();
        if (t.isBlank()) t = props.getAdesk().getToken() == null ? "" : props.getAdesk().getToken().trim();
        return t;
    }
    public boolean hasToken() { return !token().isBlank(); }

    public String baseUrl() {
        String b = props.getAdesk().getBaseUrl();
        b = b == null || b.isBlank() ? "https://api.adesk.ru" : b.trim();
        return b.endsWith("/") ? b.substring(0, b.length() - 1) : b;
    }

    public LocalDate start() { return dateOf(START, LocalDate.of(2026, 9, 1)); }

    /** Davr oxiri; null — oxiri yo'q (bugungacha). Standart: 30.09.2026 (birinchi bosqich — faqat sentabr). */
    public LocalDate end() {
        Optional<String> v = settings.get(END);
        if (v.isEmpty()) return LocalDate.of(2026, 9, 30);
        String t = v.get().trim();
        if (t.isEmpty() || t.equals("-")) return null;
        try { return LocalDate.parse(t); } catch (Exception e) { return LocalDate.of(2026, 9, 30); }
    }

    /** Hujjatlar olinadigan oxirgi kun: davr oxiri yoki bugun (qaysi biri oldin bo'lsa). */
    public LocalDate effectiveEnd() {
        LocalDate e = end(), t = today();
        return e == null || e.isAfter(t) ? t : e;
    }

    /** Boshlang'ich qoldiq/partiya sanasi — davr boshidan bir kun oldin. */
    public LocalDate openingDate() { return start().minusDays(1); }

    public String currency() { return settings.get(CURRENCY).filter(s -> !s.isBlank()).orElse("UZS").trim().toUpperCase(); }

    public String stockOrg() { return settings.get(STOCK_ORG).orElse("").trim(); }

    public String catIncome() { return cleanCat(settings.get(CAT_INCOME).orElse(""), "Выручка"); }

    public String catTransfer() { return cleanCat(settings.get(CAT_TRANSFER).orElse(""), "Перемещение"); }

    /**
     * Statya nomi harf yoki raqam bilan boshlanadi. Emoji bilan boshlangan qiymat — kiritish paytida bosilgan menyu
     * tugmasi (2026-10-06: «📒 Adesk» kirim statyasi bo'lib saqlangan edi) — e'tiborsiz, standart nom ishlatiladi.
     */
    static String cleanCat(String v, String def) {
        String t = v == null ? "" : v.trim();
        return t.isEmpty() || !Character.isLetterOrDigit(t.codePointAt(0)) ? def : t;
    }

    /** 🛡 Nusxa himoyasi o'chirilganmi (baza qonuniy tiklanganda; standart yoqiq). */
    /** 2026-11-30 user: MCP egasi (bot foydalanuvchisi id) — ulanish so'rovi faqat unga boradi va faqat u tasdiqlaydi. Bo'sh — birinchi SuperAdmin. */
    public static final String MCP_OWNER = "mcp.owner";
    public Long mcpOwner() {
        try { return settings.get(MCP_OWNER).map(String::trim).filter(v -> !v.isEmpty()).map(Long::valueOf).orElse(null); }
        catch (NumberFormatException e) { return null; }
    }
    public void setMcpOwner(long userId) { settings.set(MCP_OWNER, String.valueOf(userId)); }

    public boolean mcpEnabled() { return "1".equals(settings.get(MCP).orElse("0").trim()); }
    public void setMcpEnabled(boolean on) { settings.set(MCP, on ? "1" : "0"); }

    public boolean fenceOff() { return "1".equals(settings.get(FENCE_OFF).orElse("0").trim()); }
    public void setFenceOff(boolean off) { settings.set(FENCE_OFF, off ? "1" : "0"); }

    public boolean reverse() { return "1".equals(settings.get(REVERSE).orElse("0").trim()); }

    /** SuperAdmin «🔗 Hisoblarni bog'lash» ekranida bog'lanishni tasdiqlaganmi (birinchi sinxron shundan keyin). */
    public String project() {
        String v = settings.get(PROJECT).orElse("").trim();
        return v.isEmpty() ? "Asosiy" : v;
    }

    public boolean singleLe() { return !"0".equals(settings.get(SINGLE_LE).orElse("1").trim()); }

    public java.util.Set<String> offAccounts() {
        java.util.Set<String> s = new java.util.HashSet<>();
        for (String k : settings.get(ACC_OFF).orElse("").split(",")) if (!k.isBlank()) s.add(k.trim());
        return s;
    }
    public void setOffAccounts(java.util.Collection<String> keys) { settings.set(ACC_OFF, String.join(",", keys)); }

    public java.util.Set<Long> needCtrCategories() {
        java.util.Set<Long> s = new java.util.HashSet<>();
        for (String k : settings.get(NEED_CTR).orElse("").split(","))
            try { if (!k.isBlank()) s.add(Long.parseLong(k.trim())); } catch (NumberFormatException ignored) {}
        return s;
    }
    public void addNeedCtrCategory(long catId) {
        java.util.Set<Long> s = new java.util.TreeSet<>(needCtrCategories());
        if (s.add(catId)) settings.set(NEED_CTR, String.join(",", s.stream().map(String::valueOf).toList()));
    }

    public boolean accountsConfirmed() { return "1".equals(settings.get(ACC_CONFIRMED).orElse("0").trim()); }
    public void setReverse(boolean on) { settings.set(REVERSE, on ? "1" : "0"); }

    /** B6.3 (E7): standart yoqiq — MoySklad perevodlari Adesk'da bitta «Перевод» (P&L «вывод»ga tushmaydi). «0» — o'chiq. */
    /**
     * Deploy'dan keyin (P&L: Adesk Выручка xaridor qaytarishiga ortiq): «Возврат покупателя» Adesk'ka manfiy «out» otgruzka bo'lib
     * yoziladi — qaytarish oyida Выручка kamayadi. Standart o'chiq (Adesk manfiy otgruzkani qabul qilishi real tokenda sinalmagan).
     */
    public static final String RETURNS_NEGATIVE = "adesk.returnsNegative";
    /** Rejimlar: off; price — son musbat, narx manfiy; sum — pozitsiyasiz, faqat manfiy summa. Eski «1» (manfiy son) Adesk rad etdi — off. */
    public static final String RET_OFF = "off", RET_PRICE = "price", RET_SUM = "sum";
    public String returnsMode() {
        String v = settings.get(RETURNS_NEGATIVE).orElse("").trim();
        return RET_PRICE.equals(v) || RET_SUM.equals(v) ? v : RET_OFF;
    }
    public boolean returnsNegative() { return !RET_OFF.equals(returnsMode()); }
    public void setReturnsMode(String mode) { settings.set(RETURNS_NEGATIVE, mode); }

    public boolean retail() { return "1".equals(settings.get(RETAIL).orElse("0").trim()); }
    public void setRetail(boolean on) { settings.set(RETAIL, on ? "1" : "0"); }

    public boolean trConvert() { return !"0".equals(settings.get(TR_CONVERT).orElse("1").trim()); }
    public void setTrConvert(boolean on) { settings.set(TR_CONVERT, on ? "1" : "0"); }

    public LocalTime reportTime() {
        try { return LocalTime.parse(settings.get(REPORT_TIME).orElse("21:00").trim()); }
        catch (Exception e) { return LocalTime.of(21, 0); }
    }

    public List<Long> reportChats() {
        List<Long> out = new ArrayList<>();
        for (String p : settings.get(REPORT_CHATS).orElse("").split(",")) {
            String t = p.trim();
            if (t.isEmpty()) continue;
            try { long v = Long.parseLong(t); if (!out.contains(v)) out.add(v); } catch (NumberFormatException ignored) { }
        }
        return out;
    }

    public int intervalMin() { return (int) longOf(INTERVAL, 10, 2, 240); }

    public int reverseIntervalMin() { return (int) longOf(REVERSE_INTERVAL, 2, 1, 60); }

    public int rps() { return (int) longOf(RPS, 4, 1, 20); }

    public Optional<String> get(String key) { return settings.get(key).filter(v -> !v.isBlank()); }

    public void set(String key, String value) { settings.set(key, value == null ? "" : value); }

    private LocalDate dateOf(String key, LocalDate def) {
        try { return settings.get(key).filter(s -> !s.isBlank()).map(s -> LocalDate.parse(s.trim())).orElse(def); }
        catch (Exception e) { return def; }
    }

    private long longOf(String key, long def, long min, long max) {
        try {
            long v = Long.parseLong(settings.get(key).orElse(String.valueOf(def)).trim().replaceAll("\\D", ""));
            return Math.max(min, Math.min(max, v));
        } catch (NumberFormatException e) { return def; }
    }
}
