package uz.kassa.service.adesk;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import uz.kassa.domain.AdeskLink;
import uz.kassa.repo.AdeskLinkRepo;
import uz.kassa.service.adesk.AdeskClient.*;
import uz.kassa.service.adesk.AdeskMsReader.*;
import uz.kassa.webapp.ExcelReportService.SheetDef;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;

import static uz.kassa.bot.TextUtil.esc;
import static uz.kassa.bot.TextUtil.fmtTiyin;
import static uz.kassa.domain.AdeskLink.*;

/**
 * 📒 Solishtirish (docs/ADESK.md §7 — 6-bosqich «tekshiruv»): Adesk'dagi ma'lumot MoySklad bilan bir xilmi?
 *  1) har hisob qoldig'i davr oxiriga (MoySklad: joriy qoldiq − keyingi harakat; Adesk: joriy qoldiq − keyingi operatsiyalar);
 *  2) pul harakati (ДДС) statyalar bo'yicha kirim/chiqim;
 *  3) hujjatlar soni: pul hujjatlari, otgruzka/priyomkalar, kontragentlar, tovarlar; Adesk'da qo'lda kiritilganlar; xatolar.
 * Hamma raqam tiyinda hisoblanadi. Natija — Telegram matni (kirill, avtomatik hisobot qatlami) + Excel varaqlari.
 */
@Service
@RequiredArgsConstructor
public class AdeskCheckService {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(AdeskCheckService.class);

    private final AdeskConfig cfg;
    private final AdeskClient ad;
    private final AdeskMsReader msr;
    private final AdeskLinkRepo repo;
    /** B5: statyalar jadvali (bo'lmasa — faqat bot bog'lanishlari). */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private uz.kassa.repo.AdeskCatMapRepo catMap;

    private static final String RULE = "━━━━━━━━━━━━━━━━━━━━";
    private static final DateTimeFormatter DF = DateTimeFormatter.ofPattern("dd.MM.yyyy");
    private static final DateTimeFormatter DT = DateTimeFormatter.ofPattern("dd.MM HH:mm");
    private static final int SHOW = 8;
    private static final DateTimeFormatter DM = DateTimeFormatter.ofPattern("dd.MM");
    private static final DateTimeFormatter MY = DateTimeFormatter.ofPattern("MM.yyyy");
    /** B8: P&L oy qiymatlari shu farqgacha (1 сўм, yaxlitlash) teng hisoblanadi. */
    static final long PNL_TOL = 100;
    /** 2026-11-30 user: Себестоимость farqi shu ulushgacha (0,5%) — ℹ️ (summasi bilan), kattasi — ⚠️. */
    static final double COST_TOL_PCT = 0.5;
    /** B8: davr boshidan oldingi Adesk operatsiyalari shuncha kun orqagacha qidiriladi. */
    static final int PRE_DAYS = 366;

    /** issues — B8: xodim xatolari (AdeskStaffNotifier hujjat muallifiga va SuperAdmin'ga yuboradi). */
    public record Result(String html, List<SheetDef> sheets, boolean equal, String shortLine, List<StaffIssue> issues) {
        public Result(String html, List<SheetDef> sheets, boolean equal, String shortLine) { this(html, sheets, equal, shortLine, List.of()); }
    }

    public Result check() {
        LocalDate from = cfg.start(), to = cfg.effectiveEnd(), today = cfg.today();
        Map<String, String> cur = msr.currencies();
        List<MsOrg> orgs = msr.orgs();
        Map<String, MsOrg> orgById = new HashMap<>();
        orgs.forEach(o -> orgById.put(o.id(), o));
        List<MsAccount> accs = msr.accounts(orgs);
        AdeskMsReader.MoneySnap snap = msr.moneySnapshot(from, today, cur);   // qoldiq va hujjatlar bir suratda
        Map<String, Long> bal = snap.balances();
        List<MsMoneyDoc> docs = snap.docs().stream().filter(d -> d.applicable() && d.sumTiyin() > 0).toList();
        Map<String, String> expense = msr.expenseItems();

        List<AdAccount> adAccs = ad.bankAccounts();
        Map<Long, AdAccount> adAccById = new HashMap<>();
        adAccs.forEach(a -> adAccById.put(a.id(), a));
        List<AdTx> adTx = ad.transactions(from, today);
        Map<Long, String> catName = new HashMap<>();
        List<AdCategory> adCats = ad.categories();
        adCats.forEach(c -> catName.put(c.id(), c.name()));
        List<String> pnlWarn = pnlWarnings(adCats, Set.of(cfg.catAdjust(), cfg.catTransfer()));   // B4/B6.3
        Map<Long, List<String>> botCat = catMap == null ? botCategoryNames(repo.findByKind(CATEGORY))
                : withTable(botCategoryNames(repo.findByKind(CATEGORY)), catMap.findAll());

        Map<String, AdeskLink> accLinks = new HashMap<>();
        repo.findByKind(ACCOUNT).forEach(l -> accLinks.put(l.getMsKey(), l));
        Set<Long> moneyIds = new HashSet<>();
        Map<Long, AdeskLink> moneyByAd = new HashMap<>();
        for (AdeskLink l : repo.findByKind(MONEY)) if (AdeskSyncService.linked(l)) { moneyIds.add(l.getAdeskId()); moneyByAd.putIfAbsent(l.getAdeskId(), l); }
        Map<String, MsMoneyDoc> docById = new HashMap<>();
        docs.forEach(d -> docById.put(d.id(), d));
        List<AdeskLink> adjLinks = repo.findByKind(ADJUST);
        Set<Long> botIds = botWrittenIds(repo.findByKind(MONEY), adjLinks);   // B4: korrektirovka «qo'lda» emas

        boolean equal = true;
        List<StaffIssue> issues = new ArrayList<>();
        StringBuilder sb = new StringBuilder();
        sb.append("📒 <b>ADESK ↔ MOYSKLAD</b>\n");
        sb.append("Давр: ").append(from.format(DF)).append(" – ").append(to.format(DF))
          .append(" · текширув ").append(LocalDateTime.now(cfg.zone()).format(DT)).append("\n\n");

        /* ---------- 1. hisoblar qoldig'i ---------- */
        Map<String, Long> msAfter = new HashMap<>();
        for (MsMoneyDoc d : docs) if (d.date().isAfter(to)) msAfter.merge(d.accountKey(), d.signedTiyin(), Long::sum);
        Map<Long, Long> adAfter = new HashMap<>();
        for (AdTx t : adTx) if (t.date() != null && t.date().isAfter(to) && t.accountId() != null) adAfter.merge(t.accountId(), t.signedTiyin(), Long::sum);
        Map<String, Integer> nameCnt = new HashMap<>();
        for (MsAccount a : accs) if (a.accountId() != null) nameCnt.merge(AdeskSyncService.norm(a.rawName()), 1, Integer::sum);

        List<Object[]> accRows = new ArrayList<>();
        List<String> accBad = new ArrayList<>();
        int accOk = 0;
        long msTotal = 0, adTotal = 0;
        Set<Long> linkedAcc = new HashSet<>();
        Map<Long, String> linkedName = new LinkedHashMap<>();   // Adesk hisob id → MoySklad nomi (manfiy kunlar uchun)
        Map<Long, String> adToMsKey = new HashMap<>();          // Adesk hisob id → MoySklad hisob kaliti (MoySklad kunlik qoldig'i uchun)
        for (MsAccount a : accs) {
            String name = AdeskSyncService.accountName(a, orgById.get(a.orgId()), nameCnt);
            long ms = bal.getOrDefault(a.key(), 0L) - msAfter.getOrDefault(a.key(), 0L);
            AdeskLink l = accLinks.get(a.key());
            AdAccount aa = l != null && l.getAdeskId() != null ? adAccById.get(l.getAdeskId()) : null;
            if (aa == null) {
                accRows.add(new Object[]{name, som(ms), "", som(ms), "Adesk'да йўқ"});
                accBad.add("• " + esc(name) + " — Adesk'да йўқ (MoySklad <b>" + fmtTiyin(ms) + "</b>)");
                msTotal += ms;
                continue;
            }
            linkedAcc.add(aa.id());
            linkedName.put(aa.id(), name);
            adToMsKey.put(aa.id(), a.key());
            long adv = AdeskSyncService.tiyin(aa.amount()) - adAfter.getOrDefault(aa.id(), 0L);
            msTotal += ms; adTotal += adv;
            accRows.add(new Object[]{name, som(ms), som(adv), som(ms - adv), ms == adv ? "тенг" : "фарқ"});
            if (ms == adv) accOk++;
            else accBad.add("• " + esc(name) + " — MoySklad <b>" + fmtTiyin(ms) + "</b> · Adesk <b>" + fmtTiyin(adv) + "</b> · фарқ " + sign(ms - adv));
        }
        List<String> adExtra = new ArrayList<>();
        for (AdAccount a : adAccs)
            if (!linkedAcc.contains(a.id()) && !"closed".equalsIgnoreCase(a.status())) {
                long adv = AdeskSyncService.tiyin(a.amount()) - adAfter.getOrDefault(a.id(), 0L);
                accRows.add(new Object[]{a.name(), "", som(adv), som(-adv), "MoySklad'да йўқ (Adesk'да ортиқча)"});
                adExtra.add(a.name());
                adTotal += adv;
            }
        sb.append("<b>Ҳисоблар қолдиғи</b> (").append(to.format(DF)).append(" ҳолатига)\n");
        sb.append("✅ тенг: ").append(accOk).append(" та");
        if (!accBad.isEmpty()) sb.append(" · ⚠️ фарқ: ").append(accBad.size()).append(" та");
        sb.append("\nЖами: MoySklad <b>").append(fmtTiyin(msTotal)).append("</b> · Adesk <b>").append(fmtTiyin(adTotal)).append("</b> сўм\n");
        accBad.stream().limit(SHOW).forEach(x -> sb.append(x).append("\n"));
        if (accBad.size() > SHOW) sb.append("   … яна ").append(accBad.size() - SHOW).append(" та (Excel'да)\n");
        if (!adExtra.isEmpty()) sb.append("⚠️ Adesk'да ортиқча ҳисоблар: ").append(adExtra.size()).append(" та — ")
                .append(esc(String.join(", ", adExtra.stream().limit(5).toList()))).append(adExtra.size() > 5 ? " …" : "").append("\n");
        if (!accBad.isEmpty() || !adExtra.isEmpty()) equal = false;
        // 2026-12-03: muzlatilmagan boshlang'ich qoldiq davr ichidagi korrektirovkani yutib yuborishi mumkin (264 479 = 54 845 000 − 54 580 521)
        if (!cfg.openingFrozen())
            sb.append("⚠️ 🧊 Бошланғич қолдиқ музлатилмаган — давр ичидаги корректировка бошланғич қолдиққа сингиб кетган бўлиши мумкин. ")
              .append("🧊 Музлатиш экранида MoySklad 01.09 «Начальный остаток» билан солиштиринг.\n");
        // 2026-12-03 (user): korrektirovka singib ketgani uchun Adesk'da qoldiq minusga tushgan — kunma-kun ko'rsatiladi
        // 2026-12-04: MoySklad'ning o'z kunlik qoldig'i bilan solishtiriladi — o'sha kunlar MoySklad'da ham manfiy bo'lsa, bu farq emas
        Map<String, Map<LocalDate, Long>> msMoves = new HashMap<>();
        for (MsMoneyDoc d : docs) msMoves.computeIfAbsent(d.accountKey(), k -> new HashMap<>()).merge(d.date(), d.signedTiyin(), Long::sum);
        for (AdeskLink l : adjLinks)   // MoySklad korrektirovkalari (Adesk'ka o'z sanasi bilan yozilgan)
            if (AdeskSyncService.linked(l) && l.getAccountKey() != null && l.getDocDate() != null && l.getSumTiyin() != null)
                msMoves.computeIfAbsent(l.getAccountKey(), k -> new HashMap<>()).merge(l.getDocDate(), l.getSumTiyin(), Long::sum);
        List<String> negDiff = new ArrayList<>(), negSame = new ArrayList<>();
        for (NegRun n : negativeDays(adAccById, linkedName, adTx, from, to)) {
            String key = adToMsKey.get(n.adId());
            Map<LocalDate, Long> msNeg = key == null ? null : msNegativeDays(bal.getOrDefault(key, 0L), msMoves.getOrDefault(key, Map.of()), from, to, today);
            if (msNeg != null && msNeg.equals(n.days())) negSame.add(n.text());
            else negDiff.add(n.text() + " · MoySklad'да " + (msNeg == null || msNeg.isEmpty() ? "манфий эмас" : "бошқа кунлар (" + msNeg.size() + " кун)"));
        }
        if (!negDiff.isEmpty()) {
            sb.append("⚠️ Adesk'да манфий қолдиқ кунлари: ").append(negDiff.size()).append(" та ҳисоб — MoySklad кунлик қолдиғидан фарқ қилади ")
              .append("(бошланғич қолдиқ ёки корректировка санаси). 🧊 да MoySklad 01.09 қолдиғи ва корректировкани текширинг:\n");
            negDiff.stream().limit(SHOW).forEach(x -> sb.append(x).append("\n"));
            if (negDiff.size() > SHOW) sb.append("   … яна ").append(negDiff.size() - SHOW).append(" та\n");
        }
        if (!negSame.isEmpty()) {
            sb.append("ℹ️ Манфий қолдиқ кунлари (MoySklad'да ҳам худди шундай): ").append(negSame.size()).append(" та ҳисоб\n");
            negSame.stream().limit(SHOW).forEach(x -> sb.append(x).append("\n"));
            if (negSame.size() > SHOW) sb.append("   … яна ").append(negSame.size() - SHOW).append(" та\n");
        }

        /* ---------- 2. pul harakati statyalar bo'yicha ---------- */
        Map<String, long[]> byCat = new TreeMap<>();   // "Кирим · X" → [ms, ad] (davr jami — nomlar to'plami uchun)
        Map<java.time.YearMonth, Map<String, long[]>> byMonth = new TreeMap<>();   // B8: oy → "Кирим · X" → [ms, ad]
        long msIn = 0, msOut = 0, adIn = 0, adOut = 0;
        for (MsMoneyDoc d : docs) {
            if (d.date().isAfter(to)) continue;
            String c;
            if (d.income()) {
                boolean tr = d.incomeTransfer();
                c = "Кирим · " + (tr ? cfg.catTransfer() : cfg.catIncome());
                msIn += d.sumTiyin();
            } else {
                c = "Чиқим · " + msCatName(d, expense);   // B5: MoySklad ДДС statyasi (avvalgi «firma emas → Прочие расходы» olib tashlandi)
                msOut += d.sumTiyin();
            }
            byCat.computeIfAbsent(c, k -> new long[2])[0] += d.sumTiyin();
            cell(byMonth, d.date(), c)[0] += d.sumTiyin();
        }
        // B4: MoySklad korrektirovkalari (bot ADJUST bo'lib Adesk'ka yozgan) — MoySklad ДДС'ida ham bor
        addCorrections(byCat, adjLinks, to, cfg.catAdjust());
        for (AdeskLink l : adjLinks)
            if (AdeskSyncService.linked(l) && l.getSumTiyin() != null && l.getDocDate() != null && !l.getDocDate().isAfter(to))
                cell(byMonth, l.getDocDate(), (l.getSumTiyin() > 0 ? "Кирим · " : "Чиқим · ") + cfg.catAdjust())[0] += Math.abs(l.getSumTiyin());
        for (AdeskLink l : adjLinks)
            if (AdeskSyncService.linked(l) && l.getSumTiyin() != null && l.getDocDate() != null && !l.getDocDate().isAfter(to)) {
                if (l.getSumTiyin() > 0) msIn += l.getSumTiyin(); else msOut -= l.getSumTiyin();
            }
        Set<String> msInNames = new HashSet<>(), msOutNames = new HashSet<>();
        for (String k : byCat.keySet()) (k.startsWith("Кирим · ") ? msInNames : msOutNames).add(k.substring(k.indexOf(" · ") + 3));
        int manual = 0;
        long manualSum = 0;
        List<Object[]> manualRows = new ArrayList<>();
        for (AdTx t : adTx) {
            if (t.date() == null || t.date().isAfter(to) || t.planned()) continue;
            long v = Math.abs(t.signedTiyin());
            AdeskLink ml = moneyByAd.get(t.id());
            String n = t.income() ? linkedInName(t, ml, ml == null ? null : docById.get(ml.getMsKey()), cfg.catIncome(), cfg.catTransfer())
                    : linkedCatName(t, ml, expense);   // B5.3: bog'langan — MoySklad statyasi bo'yicha
            if (n == null) n = adCatName(t, botCat, catName, cfg.catTransfer(), t.income() ? msInNames : msOutNames);
            String c = (t.income() ? "Кирим · " : "Чиқим · ") + n;
            byCat.computeIfAbsent(c, k -> new long[2])[1] += v;
            cell(byMonth, t.date(), c)[1] += v;
            if (t.income()) adIn += v; else adOut += v;
            if (!botIds.contains(t.id())) {
                manual++; manualSum += t.signedTiyin();
                manualRows.add(new Object[]{t.id(), t.date() == null ? "" : t.date().format(DF), t.income() ? "кирим" : "чиқим",
                        som(Math.abs(t.signedTiyin())), t.transfer() ? "Перевод (Adesk)" : n, t.contractorName(), t.description()});
            }
        }
        List<Object[]> catRows = new ArrayList<>();
        List<String> catBad = new ArrayList<>();
        for (var m : byMonth.entrySet())   // B8: statyalar bo'yicha oy jamlari
            for (var e : m.getValue().entrySet()) {
                long[] v = e.getValue();
                String mon = m.getKey().format(MY);
                catRows.add(new Object[]{mon, e.getKey(), som(v[0]), som(v[1]), som(v[0] - v[1]), v[0] == v[1] ? "тенг" : "фарқ"});
                if (v[0] != v[1]) catBad.add("• " + mon + " · " + esc(e.getKey()) + ": " + fmtTiyin(v[0]) + " · " + fmtTiyin(v[1]) + " · фарқ " + sign(v[0] - v[1]));
            }
        sb.append(RULE).append("\n<b>Пул ҳаракати (ДДС)</b>\n");
        sb.append("Кирим: MoySklad <b>").append(fmtTiyin(msIn)).append("</b> · Adesk <b>").append(fmtTiyin(adIn)).append("</b> ").append(msIn == adIn ? "✅" : "⚠️").append("\n");
        sb.append("Чиқим: MoySklad <b>").append(fmtTiyin(msOut)).append("</b> · Adesk <b>").append(fmtTiyin(adOut)).append("</b> ").append(msOut == adOut ? "✅" : "⚠️").append("\n");
        if (!catBad.isEmpty()) {
            sb.append("⚠️ Статьялар бўйича фарқ (ой жамлари): ").append(catBad.size()).append(" та\n");
            catBad.stream().limit(SHOW).forEach(x -> sb.append(x).append("\n"));
            equal = false;
        }
        int adCatChanged = adeskCatChanged(adTx.stream().filter(t -> t.date() != null && !t.date().isAfter(to)).toList(), moneyByAd);
        if (adCatChanged > 0)   // B5.3: faqat ma'lumot — farq emas
            sb.append("ℹ️ Adesk'да статьяси ўзгартирилган: ").append(adCatChanged).append(" та\n");
        if (!today.isAfter(to) && !today.isBefore(from)) {
            long tin = 0, tout = 0;
            for (MsMoneyDoc d : docs) if (d.date().equals(today)) { if (d.income()) tin += d.sumTiyin(); else tout += d.sumTiyin(); }
            sb.append("Бугун: кирим <b>").append(fmtTiyin(tin)).append("</b> · чиқим <b>").append(fmtTiyin(tout)).append("</b> сўм\n");
        }
        Map<String, AdeskLink> moneyLinks = new HashMap<>();
        for (AdeskLink l : repo.findByKind(MONEY)) moneyLinks.put(l.getMsKey(), l);
        Map<Long, AdTx> adById = new HashMap<>();
        adTx.forEach(t -> adById.put(t.id(), t));
        List<Object[]> dayRows = new ArrayList<>();
        List<String> dayBad = daily(docs, adjLinks, adTx, moneyLinks, moneyByAd, docById, adById, botIds, to, dayRows);
        if (!dayBad.isEmpty()) {
            sb.append("⚠️ Кунма-кун фарқ: ").append(dayBad.size()).append(" кун\n");
            dayBad.stream().limit(SHOW).forEach(x -> sb.append(x).append("\n"));
            if (dayBad.size() > SHOW) sb.append("   … яна ").append(dayBad.size() - SHOW).append(" кун (Excel: «Кунма-кун»)\n");
            equal = false;
        }

        /* ---------- 3. hujjatlar va ma'lumotnomalar ---------- */
        long msDocs = docs.stream().filter(d -> !d.date().isAfter(to)).count();
        long adLinked = adTx.stream().filter(t -> t.date() != null && !t.date().isAfter(to) && moneyIds.contains(t.id())).count();
        sb.append(RULE).append("\n<b>Ҳужжатлар</b>\n");
        sb.append(line("Пул ҳужжатлари", msDocs, adLinked));
        if (msDocs != adLinked) equal = false;
        if (manual > 0) {
            sb.append("⚠️ Adesk'да қўлда киритилган (MoySklad'да йўқ): ").append(manual).append(" та · <b>").append(fmtTiyin(manualSum)).append("</b>\n");
            equal = false;
        }

        List<AdCommit> commits = ad.commitments(from, to);
        Map<String, String> ge = AdeskMsReader.goodsEntities(cfg.retail());   // B7: chakana — sozlama yoqiq bo'lsa
        long msOutDocs = 0, msInDocs = 0;
        List<String> unread = new ArrayList<>();
        Map<String, Long> msByType = new LinkedHashMap<>();   // tur → MoySklad'dagi Adesk'ka o'tadigan hujjatlar soni
        Map<String, Boolean> outByType = new LinkedHashMap<>();
        for (var e : ge.entrySet()) {
            String dir = cfg.returnsNegative() && AdeskSyncService.customerReturn(e.getKey()) ? "out" : e.getValue();   // manfiy otgruzka
            outByType.put(e.getKey(), "out".equals(dir));
            long n;
            // 2026-12-04: bot qoidasi bilan (проведён va summa > 0) — SKIP bog'lanishlarni ayirish проведён emaslarni ikki marta ayirardi
            try { n = msr.countTransferable(e.getKey(), from, to); }
            catch (uz.kassa.service.moysklad.MsAuthException ex) {
                if (!ex.forbidden()) throw ex;   // 401 — hisobot to'xtaydi (token)
                unread.add(AdeskSyncService.ruName(e.getKey()));   // 403 — shu tur ko'rsatiladi, hisobot yuboriladi
                continue;
            }
            msByType.put(e.getKey(), n);
            if ("out".equals(dir)) msOutDocs += n; else msInDocs += n;
        }
        // Adesk pul operatsiyasi asosida o'zi yaratgan yozuvlar (isShipment=false) hujjat emas — sanalmaydi
        Set<Long> commitIds = new HashSet<>();
        for (AdeskLink l : repo.findByKind(COMMIT)) if (AdeskSyncService.linked(l)) commitIds.add(l.getAdeskId());
        // 2026-12-03: «Faqat summa» qaytarishi pozitsiyasiz — Adesk isShipment=false beradi; bot bog'lagan bo'lsa hujjat (sanog'i va
        // «ℹ️ Возврат покупателя» qatori). P&L zaxira Выручка'si esa avvalgidek faqat isShipment=true dan (goods): Adesk ОПиУ
        // bunday qaytarishni Выручка'dan ayirishi tasdiqlanmagan — tasdiqlanmasdan hisob «teng» qilib qo'yilmaydi.
        List<AdCommit> docCommits = commits.stream().filter(c -> (c.shipment() || commitIds.contains(c.id()))
                && AdeskSyncService.goodsHead(c.description()) != null).toList();
        List<AdCommit> goods = commits.stream().filter(c -> c.shipment() && AdeskSyncService.goodsHead(c.description()) != null).toList();
        long adOutC = docCommits.stream().filter(c -> c.type() == 2).count();
        long adInC = docCommits.stream().filter(c -> c.type() == 1).count();
        // Adesk yozuvlari tur bo'yicha (izoh boshi «MS <tur> №…») — son farq qilsa qaysi turda ekani ko'rsatiladi
        Map<String, Long> adByType = new LinkedHashMap<>();
        for (AdCommit c : docCommits) {
            String head = AdeskSyncService.goodsHead(c.description()), type = "?";
            for (String ent : AdeskMsReader.ALL_GOODS.keySet())
                if (head.startsWith("MS " + AdeskSyncService.ruName(ent) + " №")) { type = ent; break; }
            adByType.merge((c.type() == 2 ? "out:" : "in:") + type, 1L, Long::sum);
        }
        // bo'sh hujjatlar (0 so'm) Adesk'ka o'tmaydi — MoySklad sanog'iga allaqachon kirmaydi (summa > 0), bu yerda faqat ma'lumot uchun
        Set<String> outTypes = new HashSet<>();
        for (var e : AdeskMsReader.ALL_GOODS.entrySet())
            if ("out".equals(e.getValue()) || cfg.returnsNegative() && AdeskSyncService.customerReturn(e.getKey())) outTypes.add(e.getKey());
        long emptyDocs = 0, errOut = 0, errIn = 0;
        for (AdeskLink l : repo.findByKind(COMMIT)) {
            if (l.getDocDate() == null || l.getDocDate().isBefore(from) || l.getDocDate().isAfter(to)) continue;
            boolean out = outTypes.contains(l.getMsType());
            if (SKIP.equals(l.getStatus())) { if (l.getError() != null && l.getError().startsWith("бўш ҳужжат")) emptyDocs++; }
            else if (ERROR.equals(l.getStatus())) { if (out) errOut++; else errIn++; }
        }
        sb.append(line(cfg.retail() ? "Отгрузка + розница + возврат поставщику" : "Отгрузка + возврат поставщику", msOutDocs, adOutC).replace("\n", errOut > 0 ? " (хато " + errOut + ")\n" : "\n"));
        if (msOutDocs != adOutC) sb.append(typeBreakdown(msByType, adByType, outByType, true));
        sb.append(line(cfg.retail() ? "Приёмка + возврат покупателя (+ розница)" : "Приёмка + возврат покупателя", msInDocs, adInC).replace("\n", errIn > 0 ? " (хато " + errIn + ")\n" : "\n"));
        if (msInDocs != adInC) sb.append(typeBreakdown(msByType, adByType, outByType, false));
        if (!unread.isEmpty()) {
            sb.append("⚠️ MoySklad ruxsat bermadi (403) — ўқилмади: ").append(esc(String.join(", ", unread))).append("\n");
            equal = false;
        }
        if (emptyDocs > 0)
            sb.append("ℹ️ Бўш ҳужжатлар (0 сўм, позициясиз): ").append(emptyDocs).append(" та — ўтказилмайди\n");
        if (msOutDocs != adOutC || msInDocs != adInC) equal = false;

        /* bog'lanmagan начислениялар: 2026-11-04 da shu tekshiruv yo'qligi sabab 4 384 ta takror (Выручка +3,94 mlrd) bir oy ko'rinmadi */
        List<AdCommit> orphans = AdeskCleanupService.orphans(commits, commitIds);
        List<Object[]> orphanRows = new ArrayList<>();
        long orphanOut = 0, orphanIn = 0;
        for (AdCommit c : orphans) {
            long v = AdeskSyncService.tiyin(c.amount());
            if (c.type() == 2) orphanOut += v; else orphanIn += v;
            orphanRows.add(new Object[]{c.id(), c.date() == null ? "" : c.date().format(DF), c.type() == 2 ? "отгрузка" : "приёмка", som(v),
                    c.projectId() == null ? "йўқ" : "бор", c.description()});
        }
        if (!orphans.isEmpty()) {
            sb.append("⚠️ Adesk'да боғланмаган начислениялар: <b>").append(orphans.size()).append("</b> та · отгрузка <b>")
              .append(fmtTiyin(orphanOut)).append("</b> · приёмка <b>").append(fmtTiyin(orphanIn)).append("</b> сўм (📒 Adesk → 🧹 Ortiqcha yozuvlar)\n");
            equal = false;
        }
        long retN = 0, retSum = 0;
        for (AdCommit c : docCommits)
            if (commitIds.contains(c.id()) && c.description().startsWith("MS Возврат покупателя")) { retN++; retSum += AdeskSyncService.tiyin(c.amount()); }
        if (retN > 0)
            sb.append("ℹ️ Возврат покупателя: ").append(retN).append(" та · <b>").append(fmtTiyin(Math.abs(retSum))).append("</b> сўм — ")
              .append(cfg.returnsNegative() ? "Adesk'да манфий ёзув (Adesk ОПиУ Выручка'дан айирмайди)\n" : "MoySklad тушумдан айиради, Adesk айирмайди\n");

        /* ---------- B8: P&L (метод начисления) — Выручка ва Себестоимость ойма-ой ---------- */
        List<Object[]> pnlRows = new ArrayList<>(), revRows = new ArrayList<>();
        List<String> pnlBad = new ArrayList<>(), pnlInfo = new ArrayList<>();
        boolean costCompared = false, revByReturns = false;   // revByReturns — Выручка farqi faqat qaytarishlar (ℹ️) bo'lgan oy bor
        try {
            Optional<AdeskClient.Pnl> ap;
            String apErr = null;
            try { ap = ad.pnl(from, to); }   // hujjatsiz yo'l: har qanday xato — zaxira yo'l (hisobot yiqilmaydi)
            catch (RuntimeException ex) { ap = Optional.empty(); apErr = String.valueOf(ex.getMessage()); }
            Map<java.time.YearMonth, Long> adRev = new TreeMap<>();
            Map<java.time.YearMonth, Long> adCost = null;
            if (ap != null && ap.isPresent()) {
                AdeskClient.Pnl p = ap.get();
                for (int i = 0; i < p.periods().size(); i++) adRev.put(p.periods().get(i), p.revenue().get(i));
                long back = 0;   // ↩️ qaytgan tovar tannarxini yopuvchi yozuv Выручка'da turadi, lekin sotuv emas
                for (AdeskLink l : repo.findByKind(AdeskLink.STOCK))
                    if (l.getMsKey().startsWith(AdeskStockDocService.RETOUT) && AdeskSyncService.linked(l) && l.getDocDate() != null && !l.getDocDate().isBefore(from) && !l.getDocDate().isAfter(to)) {
                        adRev.merge(java.time.YearMonth.from(l.getDocDate()), -l.getSumTiyin(), Long::sum);
                        back += l.getSumTiyin();
                    }
                if (back != 0) pnlInfo.add("ℹ️ Adesk Выручка'сидан қайтган товар таннархи чиқарилди: " + fmtTiyin(back) + " сўм");
                if (p.materialCost() != null) {
                    adCost = new TreeMap<>();
                    for (int i = 0; i < p.periods().size(); i++) adCost.put(p.periods().get(i), p.materialCost().get(i));
                    // 🧰 xizmat xarajatlari ham shu qatorga tushadi, MoySklad Себестоимость'ida esa yo'q — solishtirishdan chiqariladi
                    long svc = 0;
                    List<AdeskLink> extra = new ArrayList<>(repo.findByKind(AdeskLink.SVCCOST));
                    extra.addAll(repo.findByKind(AdeskLink.LEVEL));   // 🟰 tenglik yozuvlari ham MoySklad'da yo'q
                    for (AdeskLink l : repo.findByKind(AdeskLink.STOCK)) if (AdeskStockDocService.expense(l.getMsKey()) || l.getMsKey().startsWith(AdeskStockDocService.RETOUT)) extra.add(l);   // 📦 списание va ↩️ qaytgan tovar ham
                    for (AdeskLink l : extra)
                        if (AdeskSyncService.linked(l) && l.getDocDate() != null && !l.getDocDate().isBefore(from) && !l.getDocDate().isAfter(to)) {
                            adCost.merge(java.time.YearMonth.from(l.getDocDate()), -l.getSumTiyin(), Long::sum);
                            svc += l.getSumTiyin();
                        }
                    if (svc != 0) pnlInfo.add("ℹ️ Adesk Себестоимость'дан хизмат харажатлари, списание ва қайтган товар чиқарилди: " + fmtTiyin(svc) + " сўм");
                } else pnlInfo.add("ℹ️ Adesk P&L: Себестоимость топилмади" + (ad.pnlNote() == null ? "" : " — " + ad.pnlNote()));
            } else {   // zaxira: Adesk Выручка — «out» majburiyatlar (yetkazuvchiga qaytarish — tushum emas, chiqariladi)
                for (AdCommit c : goods) {
                    String head = AdeskSyncService.goodsHead(c.description());
                    if (c.type() == 2 && head != null && !head.startsWith("MS Возврат поставщику") && c.date() != null
                            && !c.date().isBefore(from) && !c.date().isAfter(to))
                        adRev.merge(java.time.YearMonth.from(c.date()), AdeskSyncService.tiyin(c.amount()), Long::sum);
                }
                String why = apErr != null ? apErr : ad.pnlNote();
                pnlInfo.add("ℹ️ Adesk P&L ҳисоботи ўқилмади" + (why == null || why.isBlank() ? "" : " (" + why + ")")
                        + " — Выручка начислениялардан (отгрузка), Себестоимость солиштирилмади");
            }
            List<String> retailParts = new ArrayList<>();
            boolean retailUnread = false, costSkipped = false;
            Set<java.time.YearMonth> revDiff = new TreeSet<>();
            for (java.time.YearMonth m = java.time.YearMonth.from(from); !m.isAfter(java.time.YearMonth.from(to)); m = m.plusMonths(1)) {
                LocalDate a = m.atDay(1).isBefore(from) ? from : m.atDay(1), b = m.atEndOfMonth().isAfter(to) ? to : m.atEndOfMonth();
                long[] mp = msr.profit(a, b);
                if (mp == null) mp = new long[2];
                long retail = 0;
                if (!cfg.retail()) {   // chakana Adesk'ka o'tmaydi — MoySklad Выручка'sidan ayiriladi
                    try { retail = retailRevenue(a, b); }
                    catch (uz.kassa.service.moysklad.MsAuthException ex) { if (!ex.forbidden()) throw ex; retailUnread = true; }
                    if (retail != 0) retailParts.add(m.format(MY) + " " + fmtTiyin(retail));
                }
                // 2026-12-03 (user): MS Выручка hujjatlardan — o'tkazilgan otgruzkalar − xaridor qaytarishlari (chakana — faqat Adesk'ka
                // o'tsa). «Прибыльность» hisoboti (mp[0]) sentabrda hujjatlardan 40 so'm ko'p ko'rsatdi; «Прибыли и убытки» ekrani esa
                // hujjatlarga tiyinigacha teng (01.12 tekshiruvi). mp[1] (Себестоимость) avvalgidek hisobotdan.
                long returns = docSum("salesreturn", a, b);
                long msRev = docSum("demand", a, b) - returns
                        + (cfg.retail() ? docSum("retaildemand", a, b) - docSum("retailsalesreturn", a, b) : 0);
                long adR = adRev.getOrDefault(m, 0L);
                Long adC = adCost == null ? null : adCost.getOrDefault(m, 0L);
                boolean revOk = Math.abs(msRev - adR) <= PNL_TOL, costOk = true;
                String mon = m.format(MY), revState = revOk ? "тенг" : "фарқ", revWhy = "";
                // Adesk xaridor qaytarishini Выручка'dan ayirmasa — farq «Возврат покупателя» summasiga teng bo'lsa, sababi
                // yoziladi, lekin farq yashirilmaydi (xavfsiz variant, 2026-11-30)
                boolean byReturns = !revOk && returns > 0 && Math.abs((adR - msRev) - returns) <= PNL_TOL;
                if (byReturns) { revWhy = " — сабаби: возвратлар"; revState = "фарқ (возвратлар)"; }
                // 2026-12-04 (user): Adesk'da qaytarish turi yo'q — farq aynan qaytarishlarga teng bo'lsa ⚠️ emas, ℹ️ izoh (sozlama)
                if (byReturns && cfg.pnlReturnsExplained()) {
                    revOk = true;
                    revByReturns = true;
                    revState = "тенг (возвратлардан ташқари)";
                    pnlInfo.add("ℹ️ " + mon + " · Выручка: Adesk = MS + возвратлар " + fmtTiyin(returns)
                            + " (Adesk ОПиУ возвратни Выручка'дан айирмайди)");
                }
                String costState;
                if (adC == null) costState = "солиштирилмади";
                else if (retail != 0) { costState = "чакана таннархи ажратилмайди"; costSkipped = true; }
                else {
                    long diff = mp[1] - adC;
                    costCompared = true;
                    if (Math.abs(diff) <= PNL_TOL) costState = "тенг";
                    else if (Math.abs(diff) * 100.0 <= COST_TOL_PCT * Math.max(Math.abs(mp[1]), Math.abs(adC))) {
                        costState = "фарқ 0,5% дан кам";
                        pnlInfo.add("ℹ️ " + mon + " · Себестоимость фарқи " + sign(diff) + " (0,5% дан кам)");
                    } else { costOk = false; costState = "фарқ"; }
                }
                if (!revOk) revDiff.add(m);
                if (!revOk) pnlBad.add("• " + mon + " · Выручка: MS <b>" + fmtTiyin(msRev) + "</b> · Adesk <b>" + fmtTiyin(adR) + "</b> · фарқ " + sign(msRev - adR) + revWhy);
                if (!costOk) pnlBad.add("• " + mon + " · Себестоимость: MS <b>" + fmtTiyin(mp[1]) + "</b> · Adesk <b>" + fmtTiyin(adC) + "</b> · фарқ " + sign(mp[1] - adC));
                pnlRows.add(new Object[]{mon, som(msRev), som(adR), som(mp[1]), adC == null ? "" : som(adC), retail == 0 ? "" : som(retail),
                        revState, costState});
            }
            if (!revDiff.isEmpty()) pnlInfo.addAll(revenueBreakdown(revDiff, goods, from, to, revRows));
            if (!retailParts.isEmpty()) pnlInfo.add("ℹ️ Чакана (Adesk'ка ўтмайди): " + String.join(" · ", retailParts) + " — MS Выручка'дан айирилди");
            if (costSkipped) pnlInfo.add("ℹ️ Чакана бор ойларда себестоимость солиштирилмади — чакана таннархи ажратилмайди");
            if (retailUnread) pnlInfo.add("⚠️ Чакана ўқилмади (403) — MS Выручка'да чакана қолган бўлиши мумкин");
        } catch (RuntimeException ex) {   // P&L hisobotni yiqitmaydi: ko'rsatiladi, «teng» deyilmaydi
            pnlBad.clear();
            pnlInfo.add("⚠️ P&L ўқилмади — " + ex.getMessage());
            equal = false;
        }
        sb.append(RULE).append("\n<b>P&amp;L</b> (метод начисления)\n");
        // «тенг» deyilmaydi, agar farq faqat qaytarishlar bo'lsa — sarlavha pastdagi ℹ️ qatorlariga zid bo'lmasin
        if (pnlBad.isEmpty()) sb.append(revByReturns ? "✅ Выручка: фарқ фақат возвратлар (пастда)" + (costCompared ? " · себестоимость тенг\n" : "\n")
                : costCompared ? "✅ Выручка ва себестоимость тенг\n" : "✅ Выручка тенг\n");
        else {
            sb.append("⚠️ Фарқ: ").append(pnlBad.size()).append(" та\n");
            pnlBad.stream().limit(SHOW).forEach(x -> sb.append(x).append("\n"));
            equal = false;
        }
        pnlInfo.forEach(x -> sb.append(esc(x)).append("\n"));

        long msCp = msr.count("entity/counterparty");
        long adCp = repo.countByKindAndStatus(CONTRACTOR, OK);
        long msPr = msr.count("entity/product") + msr.count("entity/service");
        long adPr = repo.countByKindAndStatus(PRODUCT, OK);
        sb.append(line("Контрагентлар", msCp, adCp, adCp >= msCp));
        sb.append(line("Товар ва хизматлар", msPr, adPr, adPr >= msPr));
        if (adCp < msCp || adPr < msPr) equal = false;

        int loss = msr.countDocs("loss", from, to), enter = msr.countDocs("enter", from, to);
        if (loss + enter > 0)
            sb.append("ℹ️ Списание ").append(loss).append(" та · оприходование ").append(enter).append(cfg.stockDocs() ? " та — Adesk'га ўтказилади (📦 Ombor hujjatlari)\n" : " та — ўтказилмайди (💳 Eski qarzlar → 📦 Ombor hujjatlari ўчиқ)\n");

        List<AdeskLink> errs = repo.findByStatusOrderByUpdatedAtDesc(ERROR);
        if (!errs.isEmpty()) {
            sb.append("⚠️ Хатолар: ").append(errs.size()).append(" та (📒 Adesk → ⚠️ Хатолар)\n");
            equal = false;
        }

        pnlWarn.forEach(w -> sb.append(esc(w)).append("\n"));

        List<Object[]> errRows = new ArrayList<>();
        for (AdeskLink l : errs) errRows.add(new Object[]{l.getKind(), l.getMsType(), l.getName(), l.getDocDate() == null ? "" : l.getDocDate().format(DF),
                l.getSumTiyin() == null ? "" : som(l.getSumTiyin()), l.getError(), msLink(l)});

        /* ---------- ўтказмалар жуфти: ҳар ой кирим ва чиқим ўтказмаси суммалари бўйича жуфтлаштирилади ---------- */
        Map<String, List<MsMoneyDoc>> trIn = new TreeMap<>(), trOut = new TreeMap<>();
        for (MsMoneyDoc d : docs) {
            if (d.date().isAfter(to)) continue;
            String ym = d.date().toString().substring(0, 7);
            if (d.income()) { if (d.incomeTransfer()) trIn.computeIfAbsent(ym, k -> new ArrayList<>()).add(d); }
            else {
                String n = expense.getOrDefault(d.expenseItemId(), "");
                if (AdeskSyncService.norm(n).equals(AdeskSyncService.norm(cfg.catTransfer())) && "organization".equals(d.agentType()))
                    trOut.computeIfAbsent(ym, k -> new ArrayList<>()).add(d);
            }
        }
        List<Object[]> trRows = new ArrayList<>();
        Set<String> months = new TreeSet<>(trIn.keySet());
        months.addAll(trOut.keySet());
        for (String ym : months) {
            Map<Long, Deque<MsMoneyDoc>> pool = new HashMap<>();
            for (MsMoneyDoc d : trOut.getOrDefault(ym, List.of())) pool.computeIfAbsent(d.sumTiyin(), k -> new ArrayDeque<>()).add(d);
            for (MsMoneyDoc d : trIn.getOrDefault(ym, List.of())) {
                Deque<MsMoneyDoc> q = pool.get(d.sumTiyin());
                if (q != null && !q.isEmpty()) q.poll();
                else {
                    trRows.add(new Object[]{ym, "Кирим — чиқим жуфти йўқ", d.date().format(DF), ruDoc(d.entity()), d.number(), som(d.sumTiyin()),
                            d.description().isBlank() ? d.purpose() : d.description(),
                            "Чиқим томонини «Перемещение» қилинг (ёки кирим ўтказма эмас)", msLink(d.entity(), d.id())});
                    issues.add(new StaffIssue(StaffIssue.TR_UNPAIRED, d.entity(), d.id(), d.number(), d.date(),
                            "жуфтсиз перевод: кирим бор, чиқими йўқ (" + fmtTiyin(d.sumTiyin()) + " сўм)",
                            "Чиқим томонини «Перемещение» қилинг ёки кирим ўтказма эмаслигини белгиланг", false));
                }
            }
            for (Deque<MsMoneyDoc> q : pool.values()) for (MsMoneyDoc d : q) {
                trRows.add(new Object[]{ym, "Чиқим — кирим жуфти йўқ", d.date().format(DF), ruDoc(d.entity()), d.number(), som(d.sumTiyin()),
                        d.description(), "Қабул қилувчи фирма кирими киритилмаган ёки сумма фарқ қилади", msLink(d.entity(), d.id())});
                issues.add(new StaffIssue(StaffIssue.TR_UNPAIRED, d.entity(), d.id(), d.number(), d.date(),
                        "жуфтсиз перевод: чиқим бор, қабул қилувчи фирма кирими йўқ (" + fmtTiyin(d.sumTiyin()) + " сўм)",
                        "Қабул қилувчи фирмада кирим ҳужжатини киритинг (сумма ва сана бир хил)", false));
            }
        }
        if (!trRows.isEmpty()) equal = false;   // (xulosa matni quyida qayta yig'iladi)

        /* ---------- MoySklad'да бор, Adesk'га ўтмаган пул ҳужжатлари ---------- */
        List<Object[]> missRows = new ArrayList<>();
        for (MsMoneyDoc d : docs) {
            if (d.date().isAfter(to)) continue;
            AdeskLink l = moneyLinks.get(d.id());
            if (AdeskSyncService.linked(l) && !ERROR.equals(l.getStatus())) continue;
            missRows.add(new Object[]{d.date().format(DF), ruDoc(d.entity()), d.number(), som(d.sumTiyin()),
                    l == null ? "ҳали юборилмаган" : "хато: " + l.getError(), msLink(d.entity(), d.id())});
        }

        /* ---------- ўтказилмайдиган (бўш) товар ҳужжатлари ---------- */
        List<Object[]> skipRows = new ArrayList<>();
        for (AdeskLink l : repo.findByKind(COMMIT))
            if (SKIP.equals(l.getStatus()) && l.getDocDate() != null && !l.getDocDate().isBefore(from) && !l.getDocDate().isAfter(to))
                skipRows.add(new Object[]{l.getDocDate().format(DF), ruDoc(l.getMsType()), l.getName(), l.getSumTiyin() == null ? "" : som(l.getSumTiyin()),
                        l.getError(), msLink(l)});

        try { staffIssues(issues, docs, expense, moneyLinks, adTx, botIds, moneyIds, linkedAcc, adAccs, adAccById, from, to); }
        catch (RuntimeException e) {   // B8: xodim xatolarini aniqlash hisobotni yiqitmaydi
            if (e instanceof AdeskHttp.AdeskException ae && ae.fatal) throw e;
            log.warn("Adesk: xodim xatolari aniqlanmadi: {}", e.toString());
        }
        List<Object[]> staffRows = new ArrayList<>();
        for (StaffIssue i : issues)
            staffRows.add(new Object[]{i.type(), i.number(), i.date() == null ? "" : i.date().format(DF), i.entity() == null ? "Adesk" : ruDoc(i.entity()),
                    i.what(), i.todo(), i.msDoc() ? msLink(i.entity(), i.msId()) : ""});
        List<SheetDef> sheets = List.of(
                new SheetDef("Ҳисоблар", new String[]{"Ҳисоб", "MoySklad", "Adesk", "Фарқ", "Ҳолат"}, accRows),
                new SheetDef("ДДС статьялар", new String[]{"Ой", "Статья", "MoySklad", "Adesk", "Фарқ", "Ҳолат"}, catRows),
                new SheetDef("P&L", new String[]{"Ой", "Выручка MoySklad", "Выручка Adesk", "Себестоимость MoySklad", "Себестоимость Adesk", "Чакана (айирилган)",
                        "Выручка", "Себестоимость"}, pnlRows),
                new SheetDef("Выручка тафсилоти", new String[]{"Ой", "Сабаб", "Ҳужжат", "№", "MS сана", "MS сумма", "Adesk #", "Adesk сана", "Adesk сумма"}, revRows),
                new SheetDef("Кунма-кун", new String[]{"Сана", "Кирим MoySklad", "Кирим Adesk", "Чиқим MoySklad", "Чиқим Adesk", "Ҳужжатлар", "Белги"}, dayRows),
                new SheetDef("Ўтказма фарқи", new String[]{"Ой", "Муаммо", "Сана", "Ҳужжат", "№", "Сумма", "Изоҳ", "Нима қилиш керак", "MoySklad ҳавола"}, trRows),
                new SheetDef("Ўтмаган ҳужжатлар", new String[]{"Сана", "Ҳужжат", "№", "Сумма", "Сабаб", "MoySklad ҳавола"}, missRows),
                new SheetDef("Хатолар", new String[]{"Тур", "Ҳужжат", "Номи/№", "Сана", "Сумма", "Сабаб", "MoySklad ҳавола"}, errRows),
                new SheetDef("Бўш ҳужжатлар", new String[]{"Сана", "Ҳужжат", "№", "Сумма", "Сабаб", "MoySklad ҳавола"}, skipRows),
                new SheetDef("Adesk қўлда", new String[]{"Adesk ID", "Сана", "Тур", "Сумма", "Статья", "Контрагент", "Изоҳ"}, manualRows),
                new SheetDef("Боғланмаган начислениялар", new String[]{"Adesk ID", "Сана", "Тур", "Сумма", "Проект", "Изоҳ"}, orphanRows),
                new SheetDef("Ходим хатолари", new String[]{"Тур", "№", "Сана", "Ҳужжат", "Нима", "Нима қилиш керак", "MoySklad ҳавола"}, staffRows));
        String shortLine = (equal ? "✅ тенг" : "⚠️ фарқ") + " · ҳисоблар " + accOk + "/" + (accOk + accBad.size())
                + " · ҳужжатлар " + adLinked + "/" + msDocs + (errs.isEmpty() ? "" : " · хато " + errs.size());
        String extra = "";
        if (!trRows.isEmpty()) extra += "\n⚠️ Ўтказмада жуфти йўқ ҳужжатлар: " + trRows.size() + " та (Excel: «Ўтказма фарқи»)";
        if (!missRows.isEmpty()) extra += "\n⚠️ Adesk'га ўтмаган пул ҳужжатлари: " + missRows.size() + " та (Excel: «Ўтмаган ҳужжатлар»)";
        // B8: xulosa eng oxirida — perevod juftlari va boshqa tekshiruvlardan keyin (avval «✅ тўғри» deb chiqib, keyin farq qo'shilardi)
        String verdict = "\n\n" + (equal ? "✅ <b>Интеграция тўғри: ҳамма кўрсаткичлар тенг" + (revByReturns ? " (Выручка — возвратлардан ташқари)" : "")
                + ".</b>" : "⚠️ <b>Фарқлар бор — батафсил Excel'да.</b>");
        String body = fit(sb.toString().stripTrailing() + extra, 4000 - verdict.length());
        return new Result(body + verdict, sheets, equal, shortLine, issues);
    }

    /**
     * Deploy'dan keyin (sentabr +38 337 760): Выручка farqi bor oylar uchun hujjatlar bo'yicha tafsilot — xaridor qaytarishlari, Adesk'da
     * ortiqcha otgruzka (bog'lanmagan yoki MoySklad'da o'tkazilmagan), MoySklad'da bor Adesk'da yo'q, boshqa oyga tushgan, summa farqi.
     */
    private List<String> revenueBreakdown(Set<java.time.YearMonth> months, List<AdCommit> goods, LocalDate from, LocalDate to, List<Object[]> rows) {
        List<String> shipE = new ArrayList<>(List.of("demand")), retE = new ArrayList<>(List.of("salesreturn"));
        if (cfg.retail()) { shipE.add("retaildemand"); retE.add("retailsalesreturn"); }
        Map<String, MsGoodsDoc> ship = new LinkedHashMap<>();
        for (String e : shipE) for (MsGoodsDoc d : msr.goodsDocsLite(e, from, to)) if (d.applicable() && d.sumTiyin() > 0) ship.put(d.id(), d);
        List<MsGoodsDoc> rets = new ArrayList<>();
        for (String e : retE) for (MsGoodsDoc d : msr.goodsDocsLite(e, from, to)) if (d.applicable() && d.sumTiyin() > 0) rets.add(d);
        Map<Long, String> msOf = new HashMap<>();
        Map<String, Long> adOf = new HashMap<>();
        for (AdeskLink l : repo.findByKind(COMMIT))
            if (AdeskSyncService.linked(l)) { msOf.put(l.getAdeskId(), l.getMsKey()); adOf.put(l.getMsKey(), l.getAdeskId()); }
        Map<Long, AdCommit> byId = new HashMap<>();
        goods.forEach(c -> byId.put(c.id(), c));
        List<String> out = new ArrayList<>();
        for (java.time.YearMonth m : months) {
            String mon = m.format(MY);
            long retSum = 0, extraN = 0, extraS = 0, missN = 0, missS = 0, shiftN = 0, shiftS = 0, amtN = 0, amtS = 0;
            for (MsGoodsDoc d : rets)
                if (java.time.YearMonth.from(d.date()).equals(m)) {
                    retSum += d.sumTiyin();
                    rows.add(new Object[]{mon, "возврат покупателя", ruDoc(d.entity()), d.number(), d.date().format(DF), som(d.sumTiyin()), "", "", ""});
                }
            for (AdCommit c : goods) {
                String head = AdeskSyncService.goodsHead(c.description());
                if (c.type() != 2 || head == null || c.date() == null || !java.time.YearMonth.from(c.date()).equals(m)) continue;
                if (head.startsWith("MS Возврат") || head.startsWith("MS Розничный возврат")) continue;   // qaytarishlar yuqorida
                long av = AdeskSyncService.tiyin(c.amount());
                String msKey = msOf.get(c.id());
                MsGoodsDoc d = msKey == null ? null : ship.get(msKey);
                if (d == null) {
                    extraN++; extraS += av;
                    rows.add(new Object[]{mon, msKey == null ? "Adesk'да ортиқча (боғланмаган)" : "Adesk'да ортиқча (MoySklad'да ўтказилмаган/ўчирилган)",
                            "", head, "", "", c.id(), c.date().format(DF), som(av)});
                } else if (java.time.YearMonth.from(d.date()).equals(m) && av != d.sumTiyin()) {
                    amtN++; amtS += av - d.sumTiyin();
                    rows.add(new Object[]{mon, "сумма фарқи", ruDoc(d.entity()), d.number(), d.date().format(DF), som(d.sumTiyin()), c.id(), c.date().format(DF), som(av)});
                }
            }
            for (MsGoodsDoc d : ship.values()) {
                if (!java.time.YearMonth.from(d.date()).equals(m)) continue;
                Long aid = adOf.get(d.id());
                AdCommit c = aid == null ? null : byId.get(aid);
                if (c == null) {
                    missN++; missS += d.sumTiyin();
                    rows.add(new Object[]{mon, "MoySklad'да бор, Adesk'да йўқ", ruDoc(d.entity()), d.number(), d.date().format(DF), som(d.sumTiyin()),
                            aid == null ? "" : aid, "", ""});
                } else if (c.date() != null && !java.time.YearMonth.from(c.date()).equals(m)) {
                    shiftN++; shiftS += d.sumTiyin();
                    rows.add(new Object[]{mon, "Adesk'да бошқа ойда", ruDoc(d.entity()), d.number(), d.date().format(DF), som(d.sumTiyin()), c.id(),
                            c.date().format(DF), som(AdeskSyncService.tiyin(c.amount()))});
                }
            }
            List<String> parts = new ArrayList<>();
            if (retSum != 0) parts.add("возвратлар " + fmtTiyin(retSum));
            if (extraN > 0) parts.add("Adesk'да ортиқча " + extraN + " та " + fmtTiyin(extraS));
            if (missN > 0) parts.add("Adesk'да йўқ " + missN + " та " + fmtTiyin(missS));
            if (shiftN > 0) parts.add("бошқа ойда " + shiftN + " та " + fmtTiyin(shiftS));
            if (amtN > 0) parts.add("сумма фарқи " + amtN + " та " + sign(amtS));
            out.add("ℹ️ " + mon + " тафсилот: " + (parts.isEmpty() ? "ҳужжатлар тенг — farq MS ҳисоботида (Прибыльность) ёки чакана" : String.join(" · ", parts))
                    + " (Excel «Выручка тафсилоти»)");
        }
        return out;
    }

    /** Chakana Выручка'si: retaildemand − retailsalesreturn (o'tkazilganlari). */
    private long retailRevenue(LocalDate a, LocalDate b) {
        long s = 0;
        for (MsGoodsDoc d : msr.goodsDocsLite("retaildemand", a, b)) if (d.applicable()) s += d.sumTiyin();
        for (MsGoodsDoc d : msr.goodsDocsLite("retailsalesreturn", a, b)) if (d.applicable()) s -= d.sumTiyin();
        return s;
    }

    /** Uzun matn qator chegarasida kesiladi (HTML teg o'rtasidan emas), oxiriga «…». */
    static String fit(String s, int max) {
        if (s.length() <= max) return s;
        int cut = s.lastIndexOf('\n', Math.max(0, max - 2));
        return (cut <= 0 ? "" : s.substring(0, cut)) + "\n…";
    }

    private static long[] cell(Map<java.time.YearMonth, Map<String, long[]>> byMonth, LocalDate d, String key) {
        return byMonth.computeIfAbsent(java.time.YearMonth.from(d), k -> new TreeMap<>()).computeIfAbsent(key, k -> new long[2]);
    }

    /**
     * B8 (E11.1): kunma-kun kirim/chiqim — davr jamlari bilan bir xil qoidalar (MoySklad hujjatlari + korrektirovkalar ↔ Adesk
     * operatsiyalari, `to` gacha). Faqat farqli kunlar; hujjatlar bog'lanish bo'yicha nomlanadi; bir kun +X va yaqin kun −X —
     * «сана силжиган».
     */
    static List<String> daily(List<MsMoneyDoc> docs, List<AdeskLink> adjLinks, List<AdTx> adTx, Map<String, AdeskLink> moneyLinks,
                              Map<Long, AdeskLink> moneyByAd, Map<String, MsMoneyDoc> docById, Map<Long, AdTx> adById, Set<Long> botIds,
                              LocalDate to, List<Object[]> rows) {
        Map<LocalDate, long[]> day = new TreeMap<>();   // [msIn, msOut, adIn, adOut]
        Map<LocalDate, List<String>> refs = new HashMap<>();
        for (MsMoneyDoc d : docs) {
            if (d.date().isAfter(to)) continue;
            day.computeIfAbsent(d.date(), k -> new long[4])[d.income() ? 0 : 1] += d.sumTiyin();
            AdeskLink l = moneyLinks.get(d.id());
            AdTx t = AdeskSyncService.linked(l) ? adById.get(l.getAdeskId()) : null;
            String ref = null;
            if (t == null) ref = "№" + d.number() + " (Adesk'да йўқ)";
            else if (!d.date().equals(t.date())) ref = "№" + d.number() + " (Adesk'да " + (t.date() == null ? "?" : t.date().format(DM)) + ")";
            else if (Math.abs(t.signedTiyin()) != d.sumTiyin()) ref = "№" + d.number() + " (сумма " + fmtTiyin(d.sumTiyin()) + " · Adesk " + fmtTiyin(Math.abs(t.signedTiyin())) + ")";
            if (ref != null) refs.computeIfAbsent(d.date(), k -> new ArrayList<>()).add(ref);
        }
        for (AdeskLink l : adjLinks)
            if (AdeskSyncService.linked(l) && l.getSumTiyin() != null && l.getDocDate() != null && !l.getDocDate().isAfter(to))
                day.computeIfAbsent(l.getDocDate(), k -> new long[4])[l.getSumTiyin() > 0 ? 0 : 1] += Math.abs(l.getSumTiyin());
        for (AdTx t : adTx) {
            if (t.date() == null || t.date().isAfter(to) || t.planned()) continue;
            day.computeIfAbsent(t.date(), k -> new long[4])[t.income() ? 2 : 3] += Math.abs(t.signedTiyin());
            AdeskLink l = moneyByAd.get(t.id());
            MsMoneyDoc d = l == null ? null : docById.get(l.getMsKey());
            if (l == null && !botIds.contains(t.id())) refs.computeIfAbsent(t.date(), k -> new ArrayList<>()).add("Adesk #" + t.id() + " (қўлда)");
            else if (d != null && !d.date().equals(t.date()))
                refs.computeIfAbsent(t.date(), k -> new ArrayList<>()).add("Adesk #" + t.id() + " (MS №" + d.number() + " " + d.date().format(DM) + ")");
        }
        List<LocalDate> bad = new ArrayList<>();
        for (var e : day.entrySet()) { long[] v = e.getValue(); if (v[0] != v[2] || v[1] != v[3]) bad.add(e.getKey()); }
        Set<LocalDate> shifted = new HashSet<>();
        for (LocalDate a : bad) for (LocalDate b : bad) {
            if (!b.isAfter(a) || b.isAfter(a.plusDays(7))) continue;
            if (net(day.get(a)) != 0 && net(day.get(a)) == -net(day.get(b))) { shifted.add(a); shifted.add(b); }
        }
        List<String> out = new ArrayList<>();
        for (LocalDate d : bad) {
            long[] v = day.get(d);
            List<String> r = refs.getOrDefault(d, List.of());
            String mark = shifted.contains(d) ? "сана силжиган" : "";
            StringBuilder sb = new StringBuilder("• ").append(d.format(DM)).append(" —");
            if (v[0] != v[2]) sb.append(" кирим MS <b>").append(fmtTiyin(v[0])).append("</b> · Adesk <b>").append(fmtTiyin(v[2])).append("</b>");
            if (v[1] != v[3]) sb.append(" чиқим MS <b>").append(fmtTiyin(v[1])).append("</b> · Adesk <b>").append(fmtTiyin(v[3])).append("</b>");
            if (!r.isEmpty()) sb.append(" · ").append(esc(String.join(", ", r.stream().limit(4).toList()))).append(r.size() > 4 ? " …" : "");
            if (!mark.isEmpty()) sb.append(" · ").append(mark);
            out.add(sb.toString());
            rows.add(new Object[]{d.format(DF), som(v[0]), som(v[2]), som(v[1]), som(v[3]), String.join(", ", r), mark});
        }
        return out;
    }

    /** Kun farqi: (MS kirim − chiqim) − (Adesk kirim − chiqim). */
    private static long net(long[] v) { return (v[0] - v[1]) - (v[2] - v[3]); }

    /**
     * B8 (E13): holatdan aniqlanadigan xodim xatolari (har kuni qayta hisoblanadi — tuzatilmasa ertasi kuni yana). Voqealar
     * (MoySklad'da statya o'zgardi, Adesk hujjati MoySklad'da qaytarildi, korrektirovka) — yurishdan, AdeskRunner navbati orqali.
     */
    private void staffIssues(List<StaffIssue> out, List<MsMoneyDoc> docs, Map<String, String> expense, Map<String, AdeskLink> moneyLinks,
                             List<AdTx> adTx, Set<Long> botIds, Set<Long> moneyIds, Set<Long> linkedAcc, List<AdAccount> adAccs,
                             Map<Long, AdAccount> adAccById, LocalDate from, LocalDate to) {
        // «Перемещение», oluvchi o'z firmamiz emas (2026-11-29 user: «MS'da statyani to'g'rilang»)
        for (MsMoneyDoc d : docs) {
            if (d.income() || d.date().isAfter(to)) continue;
            String n = expense.getOrDefault(d.expenseItemId(), "");
            if (AdeskSyncService.norm(n).equals(AdeskSyncService.norm(cfg.catTransfer())) && !"organization".equals(d.agentType()))
                out.add(new StaffIssue(StaffIssue.TR_NONFIRM, d.entity(), d.id(), d.number(), d.date(),
                        "«Перемещение», олувчи ўз фирмамиз эмас (" + fmtTiyin(d.sumTiyin()) + " сўм)", "MoySklad'да статьяни тўғриланг", false));
        }
        // ehtimoliy dublikat (a): bir to'lov MoySklad'da ham kiritilgan, Adesk'da ham (Adesk'dan MoySklad'ga yozilgan)
        Map<String, List<MsMoneyDoc>> same = new LinkedHashMap<>();
        for (MsMoneyDoc d : docs)
            if (!d.date().isAfter(to))
                same.computeIfAbsent(d.date() + "|" + d.sumTiyin() + "|" + d.accountKey() + "|" + d.agentId() + "|" + d.income(), k -> new ArrayList<>()).add(d);
        for (List<MsMoneyDoc> g : same.values()) {
            if (g.size() < 2) continue;
            List<MsMoneyDoc> adSide = g.stream().filter(d -> adOrigin(d, moneyLinks.get(d.id()))).toList();
            if (adSide.isEmpty() || adSide.size() == g.size()) continue;   // bir xil manbadagi o'xshashlar — oddiy holat
            for (MsMoneyDoc d : g) {
                if (adSide.contains(d)) continue;
                out.add(new StaffIssue(StaffIssue.DUP, d.entity(), d.id(), d.number(), d.date(),
                        "эҳтимолий дубликат: Adesk'да киритилган №" + adSide.get(0).number() + " билан сана, сумма, ҳисоб ва контрагент бир хил",
                        "Бир тўлов икки марта киритилган бўлса — биттасини ўчиринг (Adesk'да киритилганини Adesk'да)", false));
            }
        }
        // ehtimoliy dublikat (b): Adesk'da qo'lda kiritilgan (MoySklad'ga yozilmagan) operatsiya bot yozgani bilan bir xil
        Map<String, AdTx> synced = new HashMap<>();
        for (AdTx t : adTx)
            if (moneyIds.contains(t.id()) && !t.transfer() && t.date() != null) synced.putIfAbsent(twinKey(t), t);
        for (AdTx t : adTx) {
            if (t.date() == null || t.date().isAfter(to) || t.planned() || t.transfer() || botIds.contains(t.id())) continue;
            AdTx twin = synced.get(twinKey(t));
            if (twin == null) continue;
            AdeskLink tl = null;
            for (AdeskLink l : moneyLinks.values()) if (Objects.equals(l.getAdeskId(), twin.id())) { tl = l; break; }
            out.add(new StaffIssue(StaffIssue.DUP, null, null, "Adesk #" + t.id(), t.date(),
                    "Adesk #" + t.id() + " қўлда киритилган — " + (tl != null && tl.getName() != null ? "MoySklad №" + tl.getName() : "Adesk #" + twin.id())
                            + " билан сана, сумма, ҳисоб ва контрагент бир хил",
                    "Бир тўлов икки марта киритилган бўлса — Adesk'дагисини ўчиринг", false));
        }
        // Adesk'da qo'lda ochilgan hisob va bog'lanmagan hisobdagi operatsiyalar
        for (AdAccount a : adAccs)
            if (!linkedAcc.contains(a.id()) && !"closed".equalsIgnoreCase(a.status()))
                out.add(new StaffIssue(StaffIssue.AD_NEW_ACC, null, null, a.name(), null, "Adesk'да қўлда очилган ҳисоб (MoySklad'да йўқ)",
                        "📒 Adesk → 🔗 Ҳисобларни боғлаш'да MoySklad ҳисобига боғланг ёки Adesk'да архивланг", false));
        // bog'lanmagan hisobdagi operatsiyalar — hisob bo'yicha bitta qator (yopiq/arxiv hisob — tegilmaydi)
        Map<Long, long[]> unlinked = new LinkedHashMap<>();   // hisob → [soni, summa]
        Map<Long, LocalDate> firstDay = new HashMap<>();
        for (AdTx t : adTx) {
            if (t.date() == null || t.date().isAfter(to) || t.planned() || t.accountId() == null || linkedAcc.contains(t.accountId())) continue;
            AdAccount a = adAccById.get(t.accountId());
            if (a != null && "closed".equalsIgnoreCase(a.status())) continue;
            long[] v = unlinked.computeIfAbsent(t.accountId(), k -> new long[2]);
            v[0]++;
            v[1] += Math.abs(t.signedTiyin());
            firstDay.merge(t.accountId(), t.date(), (x, y) -> x.isBefore(y) ? x : y);
        }
        for (var e : unlinked.entrySet()) {
            AdAccount a = adAccById.get(e.getKey());
            String name = a == null ? "#" + e.getKey() : a.name();
            out.add(new StaffIssue(StaffIssue.AD_UNLINKED_ACC, null, null, name, firstDay.get(e.getKey()),
                    "«" + name + "» (боғланмаган ҳисоб) Adesk операциялари: " + e.getValue()[0] + " та · " + fmtTiyin(e.getValue()[1]) + " сўм",
                    "Операцияларни MoySklad'га боғланган ҳисобга ўтказинг ёки ҳисобни боғланг", false));
        }
        // davr boshidan oldingi Adesk operatsiyalari; MoySklad hujjatini (raqam, summa, sana) takrorlasa — «дубликат» (2026-12-03)
        try {
            int lookups = 0;
            for (AdTx t : ad.transactions(from.minusDays(PRE_DAYS), from.minusDays(1))) {
                if (t.planned() || t.date() == null || !t.date().isBefore(from) || moneyIds.contains(t.id())) continue;
                String what = "Adesk операцияси давр бошидан (" + from.format(DF) + ") олдин · " + fmtTiyin(Math.abs(t.signedTiyin())) + " сўм";
                String todo = "Санасини текширинг ёки ўчиринг";
                Optional<MsMoneyDoc> twin = lookups++ < 10 ? AdeskDiffService.preStartTwin(msr, t) : Optional.empty();
                if (twin.isPresent()) {
                    MsMoneyDoc d = twin.get();
                    what += " — дубликат: MoySklad " + AdeskSyncService.ruName(d.entity()) + " №" + d.number() + " (" + d.date().format(DF)
                            + ") " + from.format(DF) + " бошланғич қолдиғида бор, Adesk'да икки марта ҳисобланган";
                    todo = "Adesk'да ўчиринг (adesk_fix_preview: remove_adesk_record #" + t.id() + ")";
                }
                out.add(new StaffIssue(StaffIssue.AD_BEFORE, null, null, "Adesk #" + t.id(), t.date(), what, todo, false));
            }
        } catch (AdeskHttp.AdeskException e) {
            if (e.fatal) throw e;   // davr oldidagi ro'yxat o'qilmadi — keyingi kuni
        }
    }

    /**
     * 2026-12-03: Adesk'dagi kunlik qoldiq (boshlang'ich qoldiq + uning sanasidan keyingi operatsiyalar) har bog'langan hisob uchun; minusga
     * tushgan kunlar — «• nom — birinchi – oxirgi (N кун), энг паст −X (sana)». Davrdan oldingi operatsiyalar ham (boshlang'ich sanadan).
     */
    /** Adesk'dagi manfiy davr: days — kun → qoldiq (from−1 dan; MoySklad bilan solishtirish oynasi), text — hisobot qatori. */
    record NegRun(long adId, String text, Map<LocalDate, Long> days) {}

    /**
     * MoySklad'ning kunlik qoldig'i (kun oxiri): hozirgi qoldiq − shu kundan keyingi hujjatlar va korrektirovkalar. from−1 dan to gacha
     * manfiy kunlar → qoldiq. from−1 dan oldin hujjatlar o'qilmagan — u kunlar solishtirilmaydi.
     */
    static Map<LocalDate, Long> msNegativeDays(long current, Map<LocalDate, Long> moves, LocalDate from, LocalDate to, LocalDate today) {
        LocalDate last = moves.keySet().stream().max(Comparator.naturalOrder()).orElse(today);
        if (last.isBefore(today)) last = today;
        long bal = current;
        Map<LocalDate, Long> neg = new TreeMap<>();
        for (LocalDate d = last; !d.isBefore(from.minusDays(1)); d = d.minusDays(1)) {
            if (!d.isAfter(to) && bal < 0) neg.put(d, bal);   // bal — d kuni oxiridagi qoldiq
            bal -= moves.getOrDefault(d, 0L);                // d kuni harakati ayirilsa — oldingi kun oxiri
        }
        return neg;
    }

    private List<NegRun> negativeDays(Map<Long, AdAccount> adAccById, Map<Long, String> names, List<AdTx> adTx, LocalDate from, LocalDate to) {
        List<NegRun> out = new ArrayList<>();
        LocalDate earliest = null;
        for (Long id : names.keySet()) {
            AdAccount a = adAccById.get(id);
            if (a != null && a.initialDate() != null && a.initialDate().isBefore(from) && (earliest == null || a.initialDate().isBefore(earliest)))
                earliest = a.initialDate();
        }
        List<AdTx> all = new ArrayList<>(adTx);
        if (earliest != null) {
            try { all.addAll(ad.transactions(earliest, from.minusDays(1))); }
            catch (AdeskHttp.AdeskException e) { if (e.fatal) throw e; }
        }
        Map<Long, Map<LocalDate, Long>> byAcc = new HashMap<>();
        for (AdTx t : all)
            if (!t.planned() && t.accountId() != null && t.date() != null && names.containsKey(t.accountId()))
                byAcc.computeIfAbsent(t.accountId(), k -> new HashMap<>()).merge(t.date(), t.signedTiyin(), Long::sum);
        for (var e : names.entrySet()) {
            AdAccount a = adAccById.get(e.getKey());
            if (a == null) continue;
            LocalDate start = a.initialDate() == null ? from : a.initialDate();
            long bal = AdeskSyncService.tiyin(a.initialAmount() == null ? java.math.BigDecimal.ZERO : a.initialAmount());
            Map<LocalDate, Long> m = byAcc.getOrDefault(e.getKey(), Map.of());
            long min = 0;
            LocalDate minDay = null, first = null, last = null;
            int days = 0;
            Map<LocalDate, Long> window = new TreeMap<>();
            for (LocalDate d = start; !d.isAfter(to); d = d.plusDays(1)) {
                bal += m.getOrDefault(d, 0L);
                if (bal >= 0) continue;
                days++;
                if (first == null) first = d;
                last = d;
                if (minDay == null || bal < min) { min = bal; minDay = d; }
                if (!d.isBefore(from.minusDays(1))) window.put(d, bal);
            }
            if (first != null)
                out.add(new NegRun(e.getKey(), "• " + esc(e.getValue()) + " — " + first.format(DF) + " – " + last.format(DF) + " (" + days
                        + " кун), энг паст −" + fmtTiyin(-min) + " (" + minDay.format(DF) + ")", window));
        }
        return out;
    }

    /** O'tkazilgan, summasi musbat tovar hujjatlari yig'indisi [a, b] — Toshkent kuni bo'yicha (tiyin). */
    private long docSum(String entity, LocalDate a, LocalDate b) {
        long s = 0;
        for (MsGoodsDoc d : msr.goodsDocsLite(entity, a, b))
            if (d.applicable() && d.sumTiyin() > 0 && d.date() != null && !d.date().isBefore(a) && !d.date().isAfter(b)) s += d.sumTiyin();
        return s;
    }

    private static boolean adOrigin(MsMoneyDoc d, AdeskLink l) {
        return l != null && FROM_AD.equals(l.getOrigin()) || AdeskSyncService.adeskOrigin(d) != null;
    }

    private static String twinKey(AdTx t) {
        return t.date() + "|" + Math.abs(t.signedTiyin()) + "|" + t.accountId() + "|" + t.contractorId() + "|" + t.type();
    }

    /**
     * B4/B6.3: P&L'dan tashqarida bo'lishi kerak bo'lgan statyalar («Корректировка остатков», «Перемещение»). Adesk ro'yxatda
     * pnlSection bersa va u «exclude» emas — ogohlantirish matni; bermasa (noma'lum) — jim.
     */
    static List<String> pnlWarnings(Collection<AdCategory> cats, Set<String> names) {
        Set<String> want = new HashSet<>();
        names.forEach(n -> want.add(AdeskSyncService.norm(n)));
        Set<String> seen = new TreeSet<>();
        for (AdCategory c : cats) {
            String p = c.pnlSection() == null ? "" : c.pnlSection().trim();
            if (c.archived() || p.isEmpty() || p.equalsIgnoreCase("exclude") || !want.contains(AdeskSyncService.norm(c.name()))) continue;
            seen.add(c.name());
        }
        List<String> out = new ArrayList<>();
        for (String n : seen) out.add("⚠️ Adesk'да «" + n + "» статьяси ОПиУ'га киради — Adesk'да «Не учитывать в ОПиУ» белгиланг");
        return out;
    }

    /** Bot yozgan Adesk operatsiyalari: pul hujjatlari (MONEY) va korrektirovkalar (ADJUST, B4) — «qo'lda kiritilgan» emas. */
    static Set<Long> botWrittenIds(Collection<AdeskLink> money, Collection<AdeskLink> adjust) {
        Set<Long> s = new HashSet<>();
        for (AdeskLink l : money) if (AdeskSyncService.linked(l)) s.add(l.getAdeskId());
        for (AdeskLink l : adjust) if (AdeskSyncService.linked(l)) s.add(l.getAdeskId());
        return s;
    }

    /**
     * B4: MoySklad tomonidagi korrektirovkalar (ДДС hisobotida «Корректировки» qatori) — bot Adesk'ka yozgan ADJUST summalari
     * shu statya qatoriga qo'shiladi: ikki tomon bir xil qatorda teng chiqadi.
     */
    static void addCorrections(Map<String, long[]> byCat, Collection<AdeskLink> adjust, LocalDate to, String catName) {
        for (AdeskLink l : adjust) {
            if (!AdeskSyncService.linked(l) || l.getSumTiyin() == null || l.getDocDate() == null || l.getDocDate().isAfter(to)) continue;
            String row = (l.getSumTiyin() > 0 ? "Кирим · " : "Чиқим · ") + catName;
            byCat.computeIfAbsent(row, k -> new long[2])[0] += Math.abs(l.getSumTiyin());
        }
    }

    /** Bot bog'lagan Adesk statyalari: Adesk id → MoySklad tomonidagi nom(lar) («in:Выручка» → «Выручка»). */
    /** Bot MoySklad'dan yozgan, amaldagi bog'lanish (Adesk'da kiritilib MoySklad'ga yozilganlari — yo'q). */
    private static boolean fromMs(AdeskLink l) {
        return AdeskSyncService.linked(l) && !FROM_AD.equals(l.getOrigin());
    }

    /**
     * B5.3 (2026-11-29 user): bog'langan chiqim operatsiyasi ДДС statyalarida bog'lanishdagi ms_cat (MoySklad statyasi) bo'yicha
     * sanaladi — Adesk'da qo'lda o'zgartirilgan statya farq bo'lib chiqmaydi. null — Adesk statyasi bo'yicha (bog'lanmagan, kirim, perevod).
     */
    static String linkedCatName(AdTx t, AdeskLink l, Map<String, String> expense) {
        if (t.transfer() || t.income() || !fromMs(l) || l.getMsCat() == null) return null;
        String n = expense.get(l.getMsCat());
        return n == null || n.isBlank() ? "Прочие расходы" : n;   // msCatName bilan bir xil qoida
    }

    /** Kirim: bog'langan MoySklad hujjati bo'yicha (o'tkazma kirimi — «Перемещение», qolgani — kirim statyasi). */
    static String linkedInName(AdTx t, AdeskLink l, MsMoneyDoc d, String catIncome, String catTransfer) {
        if (t.transfer() || !t.income() || !fromMs(l) || d == null || !d.income()) return null;
        return d.incomeTransfer() ? catTransfer : catIncome;
    }

    /** Faqat ma'lumot: Adesk'da statyasi bot qo'yganidan boshqa bo'lgan bog'langan operatsiyalar. */
    static int adeskCatChanged(List<AdTx> txs, Map<Long, AdeskLink> links) {
        int n = 0;
        for (AdTx t : txs) {
            AdeskLink l = links.get(t.id());
            if (t.transfer() || t.planned() || !fromMs(l) || l.getAdCat() == null) continue;
            if (!Objects.equals(t.categoryId(), l.getAdCat())) n++;
        }
        return n;
    }

    /** B5: chiqim hujjatining MoySklad ДДС statyasi (firma bo'lmagan oluvchiga «Перемещение» ham — o'z nomi bilan). */
    static String msCatName(MsMoneyDoc d, Map<String, String> expense) {
        String n = expense.get(d.expenseItemId());
        return n == null || n.isBlank() ? "Прочие расходы" : n;
    }

    /**
     * B5: «🏷 Statyalar jadvali» — Adesk egasi tanlagan statyadagi operatsiyalar MoySklad nomi qatorida sanaladi
     * (jadval o'zgarishidan oldin yaratilganlari eski statyada qoladi — ular bot bog'lanishi orqali o'sha qatorga tushadi).
     */
    static Map<Long, List<String>> withTable(Map<Long, List<String>> bot, Collection<uz.kassa.domain.AdeskCatMap> table) {
        Map<Long, List<String>> m = new HashMap<>();
        bot.forEach((k, v) -> m.put(k, new ArrayList<>(v)));
        for (uz.kassa.domain.AdeskCatMap t : table) {
            if (t.getAdeskCategoryId() == null || t.getMsName() == null || t.getMsName().isBlank()) continue;
            List<String> names = m.computeIfAbsent(t.getAdeskCategoryId(), k -> new ArrayList<>());
            if (!names.contains(t.getMsName())) names.add(t.getMsName());
        }
        return m;
    }

    static Map<Long, List<String>> botCategoryNames(Collection<AdeskLink> links) {
        Map<Long, List<String>> m = new HashMap<>();
        for (AdeskLink l : links) {
            if (!AdeskSyncService.linked(l) || l.getMsKey() == null) continue;
            int i = l.getMsKey().indexOf(':');
            m.computeIfAbsent(l.getAdeskId(), k -> new ArrayList<>()).add(i < 0 ? l.getMsKey() : l.getMsKey().substring(i + 1));
        }
        return m;
    }

    /**
     * Adesk operatsiyasining ДДС qatori. Perevod legi — MoySklad tomonidagi kabi «Перемещение» (MoySklad'da chiqim «Перемещение» +
     * kirim). Adesk'dagi joriy nom MoySklad qatorlarida bo'lmasa — bot shu statyani bog'lagan nom (msNames — MoySklad tomonidagi
     * shu yo'nalish nomlari): 2026-11 da Adesk'da «Выручка» «Поступление от покупателей» deb qayta nomlangan, pul o'sha statyaga
     * tushishda davom etgan, lekin hisobot ikki qator bo'lib har kuni tushumga teng soxta farq (8,35 → 8,99 mlrd) ko'rsatgan.
     */
    static String adCatName(AdTx t, Map<Long, List<String>> botCat, Map<Long, String> adName, String transfer, Set<String> msNames) {
        if (t.transfer()) return transfer;
        String own = t.categoryName() == null || t.categoryName().isBlank() ? "Статьясиз" : t.categoryName();
        if (t.categoryId() == null) return own;
        own = adName.getOrDefault(t.categoryId(), own);
        if (msNames.contains(own)) return own;
        for (String b : botCat.getOrDefault(t.categoryId(), List.of())) if (msNames.contains(b)) return b;
        return own;
    }

    private static final String MS_APP = "https://online.moysklad.ru/app/#";

    /** MoySklad ҳужжатини очиш ҳаволаси. */
    static String msLink(String entity, String id) { return MS_APP + entity + "/edit?id=" + id; }

    static String msLink(AdeskLink l) {
        String e = l.getMsType() != null ? l.getMsType() : switch (l.getKind()) {
            case CONTRACTOR -> "counterparty";
            case PRODUCT -> "product";
            case EMPLOYEE -> "employee";
            case ORG, ORGC -> "organization";
            default -> null;
        };
        return e == null || l.getMsKey() == null || l.getMsKey().contains(":") ? "" : msLink(e, l.getMsKey());
    }

    private static String ruDoc(String entity) { return AdeskSyncService.ruName(entity); }

    /** Hujjat soni farq qilgan qator ostida: faqat farqli turlar, «   • Отгрузка: MoySklad N · Adesk M». */
    private static String typeBreakdown(Map<String, Long> ms, Map<String, Long> ad, Map<String, Boolean> outByType, boolean out) {
        String dir = out ? "out:" : "in:";
        Set<String> types = new LinkedHashSet<>();
        outByType.forEach((t, o) -> { if (o == out) types.add(t); });
        ad.keySet().forEach(k -> { if (k.startsWith(dir)) types.add(k.substring(dir.length())); });
        StringBuilder sb = new StringBuilder();
        for (String t : types) {
            long m = outByType.getOrDefault(t, !out) == out ? ms.getOrDefault(t, 0L) : 0L, a = ad.getOrDefault(dir + t, 0L);
            if (m != a) sb.append("   • ").append("?".equals(t) ? "бошқа" : AdeskSyncService.ruName(t)).append(": MoySklad ").append(m)
                    .append(" · Adesk ").append(a).append("\n");
        }
        return sb.toString();
    }

    private static String line(String title, long ms, long adv) { return line(title, ms, adv, ms == adv); }

    /** ok — tenglik sharti (kontragent/tovarda Adesk'da arxivdagilar ham bo'lishi mumkin — «≥»). */
    private static String line(String title, long ms, long adv, boolean ok) {
        return title + ": MoySklad " + ms + " · Adesk " + adv + " " + (ok ? "✅" : "⚠️") + "\n";
    }

    private static String sign(long v) { return (v > 0 ? "+" : v < 0 ? "−" : "") + fmtTiyin(Math.abs(v)); }

    private static double som(long tiyin) { return tiyin / 100.0; }
}
