package uz.kassa.service.adesk;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import uz.kassa.config.AppProps;
import uz.kassa.domain.AdeskLink;
import uz.kassa.repo.AdeskLinkRepo;
import uz.kassa.service.adesk.AdeskClient.AdTx;
import uz.kassa.service.moysklad.MoySkladClient;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.*;

import static uz.kassa.domain.AdeskLink.*;

/**
 * 📒 Adesk → MoySklad (docs/ADESK.md §5): Adesk'da QO'LDA kiritilgan (MoySklad'dan kelmagan) operatsiyalar.
 *
 * Standart holatda o'chiq ({@link AdeskConfig#reverse()}): bunday operatsiyalar faqat sanaladi va kunlik
 * solishtirishda «farq» sifatida ko'rsatiladi. Yoqilsa — har biri uchun MoySklad'da hujjat yaratiladi:
 * kassa hisobi → Приходный/Расходный ордер, bank/karta hisobi → Входящий/Исходящий платёж; kontragent bog'langan
 * bo'lmasa MoySklad'da yaratiladi; chiqim statyasi MoySklad'da bo'lmasa — xuddi shu nom bilan «Статья расходов»
 * yaratiladi (statyalar ikki tizimda bir xil bo'lsin). Adesk «перевод» — MoySklad'da chiqim + kirim jufti.
 * Adesk'da keyin tahrirlansa — MoySklad hujjati ham o'zgartiriladi, o'chirilsa — MoySklad korzinasiga o'tadi ({@link #syncEdits}).
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class AdeskReverseService {

    private final AdeskConfig cfg;
    private final MoySkladClient ms;
    private final AdeskLinkRepo repo;
    private final AppProps props;
    private final AdeskClient adc;

    private static final JsonNodeFactory JN = JsonNodeFactory.instance;
    /**
     * 2026-11-30 user: MoySklad'da o'zgargan Adesk-manbali hujjatlarni qaytarish ommaviy bo'lsa (Adesk-manbali bog'lanishlarning
     * 3% dan ko'pi VA kamida 5 ta) — Telegram tasdig'igacha hech narsa yozilmaydi (tasdiq kaliti {@link AdeskSyncService#MASS_OK}+MSFIX).
     */
    public static final String MS_FIX = "MSFIX";
    static final int MS_FIX_MIN = 5, MS_FIX_PCT = 3;
    private static final DateTimeFormatter DF_RU = DateTimeFormatter.ofPattern("dd.MM.yyyy");
    private static final DateTimeFormatter MS_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final DateTimeFormatter RU_DATE = DateTimeFormatter.ofPattern("dd.MM.yyyy");

    /** Bot o'zi yozgan operatsiya izohi: «… · MS Приходный ордер №07318» — bog'lanishi yo'qolgan bo'lsa ham MoySklad'ga qaytarilmaydi (dublikat). */
    private static final java.util.regex.Pattern BOT_MARK = java.util.regex.Pattern.compile("MS (Приходный ордер|Расходный ордер|Входящий платёж|Исходящий платёж|Приёмка|Отгрузка|Возврат[^№]*) №");

    /**
     * ↩️ Adesk → MoySklad o'chiq: oldingi urinishlardan qolgan «ad:» xatolari qayta yuborilmaydi — ⚠️ Xatolar ro'yxatida
     * qolib adashtirmasin (2026-10-27: 26.10 dagi 17001 lar o'chiq yo'nalishda «hali ham bor» bo'lib turgan). Yoqilsa — qayta urinadi.
     */
    public int clearStaleErrors() {
        int n = 0;
        for (AdeskLink l : repo.findByStatusOrderByUpdatedAtDesc(ERROR)) {
            if (!ADESK.equals(l.getKind())) continue;
            l.setStatus(SKIP);
            l.setError("↩️ Adesk → MoySklad o'chiq — yuborilmadi (oldingi xato: " + (l.getError() == null ? "" : l.getError().substring(0, Math.min(120, l.getError().length()))) + ")");
            l.setUpdatedAt(Instant.now());
            repo.save(l);
            n++;
        }
        if (n > 0) log.info("Adesk → MoySklad o'chiq: {} ta eski xato ro'yxatdan olindi", n);
        return n;
    }

    /**
     * [from, to] dagi «ad:» xatolari: Adesk'da o'chirilgan (ro'yxatda yo'q) yoki allaqachon MoySklad'ga yozilgan (bog'langan)
     * operatsiyaniki — qayta urinilmaydi, ro'yxatdan olinadi (2026-10-27: o'chirib qayta kiritilgan perevodning eski 17001 xatosi
     * yangisi yozilgandan keyin ham ko'rinib turgan). Hali yozilmaganlari keyin handle() da qayta urinadi.
     */
    public int clearResolved(List<AdTx> txs, LocalDate from, LocalDate to, Set<Long> linkedIds) {
        Set<Long> present = new HashSet<>();
        txs.forEach(t -> present.add(t.id()));
        int n = 0;
        for (AdeskLink l : repo.findByStatusOrderByUpdatedAtDesc(ERROR)) {
            if (!ADESK.equals(l.getKind()) || l.getAdeskId() == null || l.getDocDate() == null) continue;
            if (l.getDocDate().isBefore(from) || l.getDocDate().isAfter(to)) continue;
            boolean gone = !present.contains(l.getAdeskId()), done = linkedIds.contains(l.getAdeskId());
            if (!gone && !done) continue;
            l.setStatus(SKIP);
            l.setError(done ? "MoySklad'ga yozilgan" : "Adesk'da o'chirilgan");
            l.setUpdatedAt(Instant.now());
            repo.save(l);
            n++;
        }
        if (n > 0) log.info("Adesk → MoySklad: {} ta eski xato ro'yxatdan olindi (o'chirilgan/yozilgan)", n);
        return n;
    }

    public void handle(AdeskRun r, List<AdTx> manual) {
        if (!cfg.reverse()) clearStaleErrors();
        manual = manual.stream().filter(t -> t.description() == null || !BOT_MARK.matcher(t.description()).find()).toList();
        // B4.3: «Корректировка остатков» — MoySklad qoldig'idan kelgan operatsiya, MoySklad'ga qaytarilmaydi (aylana bo'lmasin)
        String adj = AdeskSyncService.norm(cfg.catAdjust());
        if (!adj.isEmpty())   // statyasiz (bo'sh nom) operatsiya korrektirovka emas
            manual = manual.stream().filter(t -> t.categoryName() == null || t.categoryName().isBlank()
                    || !AdeskSyncService.norm(t.categoryName()).equals(adj)).toList();
        List<AdTx> transfers = manual.stream().filter(AdTx::transfer).toList();
        List<AdTx> txs = manual.stream().filter(t -> !t.transfer()).toList();
        r.inc("ad.manual", txs.size());
        r.inc("ad.manualTransfer", transfers.size());
        if (txs.isEmpty() && transfers.isEmpty()) return;
        if (!cfg.reverse()) {
            r.note("Adesk'da qo'lda kiritilgan: " + txs.size() + " ta operatsiya, " + transfers.size() + " ta o'tkazma leg'i — MoySklad'da yo'q (Adesk → MoySklad o'chiq)");
            return;
        }
        Map<String, String> expenseByName = new HashMap<>();
        r.expenseItems.forEach((id, name) -> expenseByName.put(AdeskSyncService.norm(name), id));
        // Adesk «перевод» — ikki leg (chiqim va kirim): Adesk bergan juft id (pairedTransactionId) bo'yicha, u yo'q bo'lsa
        // sana va summa bo'yicha juftlanadi (bir kunda bir xil summali ikki perevod adashmasin), MoySklad'ga ikki hujjat bo'lib yoziladi
        List<AdTx> outs = new ArrayList<>(transfers.stream().filter(t -> !t.income()).toList());
        List<AdTx> ins = new ArrayList<>(transfers.stream().filter(AdTx::income).toList());
        for (AdTx o : outs) {
            if (r.stopped()) return;
            AdTx pair = pairOf(o, ins);
            if (pair == null) { fail(r, o, "perevodning kirim tomoni topilmadi (sana va summa bir xil bo'lishi kerak)"); continue; }
            ins.remove(pair);
            try {
                createTransferPair(r, o, pair, expenseByName);
                r.inc("ad.toMs", 2);
                r.inc("ad.transferToMs");
                cleared(o);
                cleared(pair);
            } catch (uz.kassa.service.moysklad.MsAuthException e) {
                if (!e.forbidden()) throw e;   // B1: 401 — yurish to'xtaydi; 403 — shu operatsiya xatosi
                fail(r, o, e.getMessage());
            } catch (Exception e) {
                fail(r, o, e.getMessage());
                if (uz.kassa.service.LogThrottle.allow("adesk.tr." + o.id() + "|" + e.getMessage(), 3_600_000L)) log.warn("Adesk o'tkazma #{} yozilmadi: {}", o.id(), e.getMessage());
            }
        }
        for (AdTx i : ins) fail(r, i, "perevodning chiqim tomoni topilmadi (sana va summa bir xil bo'lishi kerak)");
        for (AdTx t : txs) {
            if (r.stopped()) return;
            r.progress = "Adesk → MoySklad #" + t.id();
            try {
                String msId = createInMs(r, t, expenseByName);
                r.inc("ad.toMs");
                cleared(t);
                log.info("Adesk #{} MoySklad'ga yozildi: {}", t.id(), msId);
            } catch (uz.kassa.service.moysklad.MsAuthException e) {
                if (!e.forbidden()) throw e;   // B1: 401 — yurish to'xtaydi; 403 — shu operatsiya xatosi
                fail(r, t, e.getMessage());
            } catch (Exception e) {
                fail(r, t, e.getMessage());
                if (uz.kassa.service.LogThrottle.allow("adesk.tx." + t.id() + "|" + e.getMessage(), 3_600_000L)) log.warn("Adesk #{} MoySklad'ga yozilmadi: {}", t.id(), e.getMessage());
            }
        }
    }

    /** Perevod chiqim legining kirim jufti: avval Adesk juft id'si, keyin (juft id'si boshqa legga ishora qilmagan) sana + summa. */
    static AdTx pairOf(AdTx out, List<AdTx> ins) {
        if (out.pairedId() != null)
            for (AdTx i : ins) if (i.id() == out.pairedId()) return i;
        for (AdTx i : ins)
            if ((out.pairedId() == null || i.pairedId() == null) && (i.pairedId() == null || i.pairedId() == out.id())
                    && i.date().equals(out.date()) && i.amount().compareTo(out.amount()) == 0) return i;
        return null;
    }

    /**
     * MoySklad hujjat vaqti. Adesk faqat sanani beradi: bugungi operatsiya — yozilgan payt (MoySklad ro'yxatida o'z vaqtida,
     * qo'lda kiritilgandek ko'rinadi; 2026-10-09: 12:00 da turgani uchun «yozilmayapti» deb o'ylangan), o'tgan sana — kun o'rtasi.
     */
    private String msMoment(java.time.LocalDate date) {
        java.time.LocalDateTime at = date.equals(cfg.today())
                ? java.time.LocalDateTime.now(cfg.zone()).withNano(0)
                : date.atTime(LocalTime.NOON);
        return ms.toMoscow(at).format(MS_TIME);
    }

    /**
     * MoySklad izohi: «[Adesk #N] <shablon> · <Adesk'da yozilgan izoh> · <qo'shimcha>». Belgi doim boshida — hujjat Adesk'dan
     * kelganini sinxron shundan taniydi (Adesk'ka qayta ko'chirilmaydi). Foydalanuvchi izohi yo'qolmaydi (2026-10-09: perevodda
     * Adesk izohi «1» tushib qolgan edi).
     */
    static String msDesc(long adeskId, String head, String userText, String extra) {
        List<String> parts = new ArrayList<>();
        if (head != null && !head.isBlank()) parts.add(head);
        if (userText != null && !userText.isBlank()) parts.add(userText.trim().replaceAll("\\s+", " "));
        if (extra != null && !extra.isBlank()) parts.add(extra);
        String s = "[Adesk #" + adeskId + "]" + (parts.isEmpty() ? "" : " " + String.join(" · ", parts));
        return s.length() > 4000 ? s.substring(0, 4000) : s;
    }

    /** Yozilmagan operatsiya ⚠️ Xatolar ro'yxatiga (ADESK turi, «ad:<id>») — sababi bilan; keyingi urinishda yangilanadi. */
    private void fail(AdeskRun r, AdTx t, String msg) {
        r.inc("ad.toMsError");
        AdeskLink l = repo.findByKindAndMsKey(ADESK, "ad:" + t.id())
                .orElse(AdeskLink.builder().kind(ADESK).msKey("ad:" + t.id()).build());
        l.setAdeskId(t.id());
        l.setStatus(ERROR);
        l.setError(msg);
        l.setName((t.transfer() ? "Перевод" : t.income() ? "Кирим" : "Чиқим") + " · " + (t.accountName() == null ? "" : t.accountName()));
        l.setDocDate(t.date());
        l.setSumTiyin(t.signedTiyin());
        l.setUpdatedAt(Instant.now());
        repo.save(l);
    }

    /** Muvaffaqiyatli yozildi — oldingi xato yozuvi ro'yxatdan chiqadi. */
    private void cleared(AdTx t) {
        repo.findByKindAndMsKey(ADESK, "ad:" + t.id()).ifPresent(l -> {
            l.setStatus(SKIP);
            l.setError(null);
            l.setUpdatedAt(Instant.now());
            repo.save(l);
        });
    }

    private String createInMs(AdeskRun r, AdTx t, Map<String, String> expenseByName) {
        String key = keyOf(r, t);
        String entity = entityOf(t.income(), key);
        String ext = extCode(t);
        String existing = ms.findByExternalCode(entity, ext);   // B2.4: oldingi urinish yaratgan (javobi yo'qolgan) — qayta yaratilmaydi
        if (existing != null) {
            log.info("Adesk #{} MoySklad'da allaqachon bor ({} {}) — bog'landi, qayta yaratilmadi", t.id(), entity, existing);
            return linkAd(r, t, existing, entity, key);
        }
        ObjectNode b = opBody(r, t, key, expenseByName);
        b.put("moment", msMoment(t.date()));
        b.put("applicable", true);
        b.put("externalCode", ext);
        String cat = t.categoryName() == null ? "" : t.categoryName().trim();
        ObjectNode st = stateMeta(entity, t.income() && AdeskSyncService.norm(cat).equals(AdeskSyncService.norm(cfg.catTransfer())));
        if (st != null) b.set("state", st);

        JsonNode res;
        try {
            res = ms.postEntity("entity/" + entity, b.toString());
        } catch (RuntimeException e) {
            String late = lookupQuietly(entity, ext);   // javob yo'qoldimi (timeout/5xx) — hujjat yaratilgan bo'lishi mumkin
            if (late != null) {
                log.warn("Adesk #{}: MoySklad javobi yo'qoldi ({}), lekin hujjat yaratilgan — {} {} ga bog'landi", t.id(), e.getMessage(), entity, late);
                return linkAd(r, t, late, entity, key);
            }
            String held = heldByOwnDocument(r, t, entity, key);   // kod korzinadagi/eski o'z hujjatimizda band bo'lishi mumkin
            if (held != null) return held;
            throw e;
        }
        if (res == null) throw new IllegalStateException("MoySklad ruxsat bermadi (token huquqi)");
        String id = res.path("id").asText("");
        if (id.isEmpty()) throw new IllegalStateException("MoySklad javobida id yo'q");
        return linkAd(r, t, id, entity, key);
    }

    /** B2.4: MoySklad hujjatidagi Adesk belgisi — «adesk:&lt;Adesk operatsiya id&gt;» (perevodda har leg o'z id'si bilan). */
    static String extCode(AdTx t) { return "adesk:" + t.id(); }

    /** externalCode qidiruvi; uning o'zi yiqilsa (401 dan tashqari) — null: asl xato ko'rsatiladi. */
    private String lookupQuietly(String entity, String ext) {
        try { return ms.findByExternalCode(entity, ext); }
        catch (uz.kassa.service.moysklad.MsAuthException e) { if (!e.forbidden()) throw e; return null; }
        catch (Exception e) { return null; }
    }

    /** Adesk operatsiyasi ↔ MoySklad hujjati bog'lanishi (origin AD). Shu hujjatning eski qatori bo'lsa — o'sha yangilanadi (kind+msKey yagona). */
    private String linkAd(AdeskRun r, AdTx t, String id, String entity, String key) {
        AdeskLink l = r.hasLinks(MONEY) && r.links(MONEY).get(id) != null ? r.links(MONEY).get(id)
                : repo.findByKindAndMsKey(MONEY, id).orElse(AdeskLink.builder().kind(MONEY).msKey(id).build());
        l.setAdeskId(t.id()); l.setOrigin(FROM_AD); l.setStatus(OK); l.setError(null); l.setHash(fp(t));
        l.setName("Adesk #" + t.id()); l.setMsType(entity); l.setDocDate(t.date()); l.setSumTiyin(t.signedTiyin()); l.setAccountKey(key);
        l.setUpdatedAt(Instant.now());
        l = repo.save(l);
        if (r.hasLinks(MONEY)) r.links(MONEY).put(id, l);
        return id;
    }

    /**
     * 2026-11-29 (user qo'shimchasi): POST rad etildi va externalCode bo'yicha faol hujjat topilmadi — kod shu Adesk operatsiyasining
     * eski (bog'lanishi yopilgan) MoySklad hujjatida band bo'lishi mumkin. Shunday hujjat bog'lanishlardan topiladi:
     *  - faol — bog'lanadi, yangisi yaratilmaydi;
     *  - korzinada — yangisi yaratilmaydi, xato «№… ni korzinadan tiklang» (API orqali tiklash hujjatlashtirilmagan — tasdiqlanmagan
     *    yo'l ishlatilmaydi); tiklangach keyingi yurish uni externalCode bo'yicha topib bog'laydi.
     * null — bunday hujjat yo'q (asl xato ko'rsatiladi).
     */
    private String heldByOwnDocument(AdeskRun r, AdTx t, String entity, String key) {
        String ext = extCode(t);
        for (AdeskLink old : repo.findByKindAndAdeskId(MONEY, t.id())) {
            if (old.getMsKey() == null || !entity.equals(old.getMsType())) continue;
            JsonNode doc;
            try { doc = ms.fetchJson("entity/" + entity + "/" + old.getMsKey()); }
            catch (uz.kassa.service.moysklad.MsAuthException e) { if (!e.forbidden()) throw e; continue; }
            catch (Exception e) { continue; }   // 404 — hujjat yo'q
            if (doc == null || !doc.has("id")) continue;
            // faqat kodni HAQIQATAN band qilgan hujjat: kodi bo'shatilgan (freeCode) yoki boshqa kodli eski hujjat — sabab emas
            if (!ext.equals(doc.path("externalCode").asText("").trim())) continue;
            String no = doc.path("name").asText(old.getMsKey());
            if (!doc.path("deleted").asText("").isBlank())
                throw new IllegalStateException("MoySklad'da shu Adesk operatsiyasining hujjati №" + no + " (" + AdeskSyncService.ruName(entity)
                        + ") korzinada turibdi va «adesk:" + t.id() + "» kodini band qilgan — yangisi yaratilmadi. "
                        + "MoySklad'da uni korzinadan tiklang, keyingi yurishda bot o'zi bog'laydi");
            // o'tkazilmagan (masalan «❌ Adesk'da o'chirilgan» deb belgilangan) — tirik hujjat emas: bog'lanmaydi, asl xato ko'rsatiladi
            if (!doc.path("applicable").asBoolean(false)) continue;
            log.info("Adesk #{}: MoySklad'da o'z hujjati №{} ({}) faol — bog'landi, yangisi yaratilmadi", t.id(), no, entity);
            return linkAd(r, t, old.getMsKey(), entity, key);
        }
        return null;
    }

    /**
     * Tahrirda hujjat turi/firmasi o'zgarib eski hujjat korzinaga o'tadi va o'sha «adesk:N» kodi bilan yangisi yaratiladi: eski hujjat
     * kodni band qilmasligi uchun korzinaga o'tishdan OLDIN kodi «adesk:N~&lt;id boshi&gt;» ga almashtiriladi. Bo'lmasa ham davom etadi.
     */
    private void freeCode(AdeskLink l) {
        if (l.getAdeskId() == null || l.getMsKey() == null || l.getMsType() == null) return;
        try {
            ObjectNode b = JN.objectNode();
            b.put("externalCode", "adesk:" + l.getAdeskId() + "~" + l.getMsKey().substring(0, Math.min(8, l.getMsKey().length())));
            ms.putEntity("entity/" + l.getMsType() + "/" + l.getMsKey(), b.toString());
        } catch (uz.kassa.service.moysklad.MsAuthException e) {
            if (!e.forbidden()) throw e;
        } catch (Exception e) {
            log.info("Adesk #{}: eski hujjat {} kodi bo'shatilmadi ({}) — korzinaga o'tkaziladi", l.getAdeskId(), l.getMsKey(), e.getMessage());
        }
    }

    /** Adesk hisobi → MoySklad hisob kaliti («<orgId>:<acc|CASH>»); bog'lanmagan bo'lsa — tushunarli xato. */
    private static String keyOf(AdeskRun r, AdTx t) {
        String key = t.accountId() == null ? null : r.accountByAd.get(t.accountId());
        if (key == null) throw new IllegalStateException("«" + t.accountName() + "» hisobi MoySklad hisobiga bog'lanmagan — ⚙️ Sozlamalar → 🔗 Hisoblarni bog'lash");
        return key;
    }

    private static String orgOf(String key) { return key.substring(0, key.indexOf(':')); }

    /** Kassa — Приходный/Расходный ордер, bank/karta — Входящий/Исходящий платёж. */
    static String entityOf(boolean income, String key) {
        boolean cash = AdeskMsReader.CASH.equals(key.substring(key.indexOf(':') + 1));
        return income ? (cash ? "cashin" : "paymentin") : (cash ? "cashout" : "paymentout");
    }

    /** Oddiy operatsiya hujjati maydonlari (vaqt/holat/status'siz — yaratishda ham, tahrirda ham). */
    private ObjectNode opBody(AdeskRun r, AdTx t, String key, Map<String, String> expenseByName) {
        String orgId = orgOf(key);
        String accId = key.substring(key.indexOf(':') + 1);
        boolean cash = AdeskMsReader.CASH.equals(accId);
        long sum = Math.abs(t.signedTiyin());
        if (sum <= 0) throw new IllegalStateException("summa nol");
        ObjectNode b = JN.objectNode();
        b.set("organization", meta("organization", "organization/" + orgId));
        if (!cash) b.set("organizationAccount", meta("account", "organization/" + orgId + "/accounts/" + accId));
        b.set("agent", agent(r, t, orgId));
        b.put("sum", sum);
        String cat = t.categoryName() == null ? "" : t.categoryName().trim();
        b.put("description", msDesc(t.id(), null, t.description(), t.income() && !cat.isEmpty() ? "статья: " + cat : null));
        if (!t.income()) b.set("expenseItem", meta("expenseitem", "expenseitem/" + expenseId(r, t, cat, expenseByName)));
        else if (AdeskSyncService.norm(cat).equals(AdeskSyncService.norm(cfg.catTransfer()))) b.put("paymentPurpose", AdeskConfig.TRANSFER_PURPOSE + " (Adesk)");
        return b;
    }

    /** Adesk operatsiyasi izi (turi, summa, sana, hisob, statya, kontragent, izoh): o'zgarsa — MoySklad hujjati yangilanadi. */
    static String fp(AdTx t) {
        return "AD:" + AdeskSyncService.sha(String.valueOf(t.type()), t.amount() == null ? "" : t.amount().stripTrailingZeros().toPlainString(),
                String.valueOf(t.date()), String.valueOf(t.accountId()), String.valueOf(t.categoryId()), String.valueOf(t.contractorId()),
                t.description() == null ? "" : t.description().trim());
    }

    /**
     * Adesk perevodi → MoySklad'da ikki hujjat: chiqim (kassa — Расходный ордер, bank/karta — Исходящий платёж; statya «Перемещение»,
     * kontragent — qabul qiluvchi o'z firmamiz) va kirim (Приходный ордер / Входящий платёж; maqsad «Перемещение собственных средств …»,
     * kontragent — chiqim firmasi). Ikki leg ham bog'lanadi — keyingi sinxronda qayta Adesk'ga o'tmaydi.
     */
    private void createTransferPair(AdeskRun r, AdTx out, AdTx in, Map<String, String> expenseByName) {
        TrDocs d = trDocs(r, out, in, expenseByName);
        String moment = msMoment(out.date());
        String idO = postMoney(r, out, d.ko(), d.out(), moment, false);
        try {
            postMoney(r, in, d.ki(), d.in(), moment, true);
        } catch (RuntimeException e) {
            throw new IllegalStateException("chiqim yozildi (" + idO + "), kirim yozilmadi: " + e.getMessage() + " — MoySklad'da kirimni qo'lda kiriting", e);
        }
    }

    /** Perevod hujjatlari tanasi (vaqt/holat/status'siz): ko/ki — chiqim/kirim hisob kalitlari. */
    record TrDocs(String ko, String ki, ObjectNode out, ObjectNode in) {}

    private TrDocs trDocs(AdeskRun r, AdTx out, AdTx in, Map<String, String> expenseByName) {
        String ko = out.accountId() == null ? null : r.accountByAd.get(out.accountId());
        String ki = in.accountId() == null ? null : r.accountByAd.get(in.accountId());
        if (ko == null || ki == null)
            throw new IllegalStateException("«" + (ko == null ? out.accountName() : in.accountName())
                    + "» hisobi MoySklad hisobiga bog'lanmagan — ⚙️ Sozlamalar → 🔗 Hisoblarni bog'lash");
        String orgO = orgOf(ko);
        String nameO = r.orgs.stream().filter(o -> o.id().equals(orgO)).map(AdeskMsReader.MsOrg::name).findFirst().orElse("");
        long sum = Math.abs(out.signedTiyin());
        String expId = expenseId(r, out, cfg.catTransfer(), expenseByName);
        // MoySklad'ning o'zida kiritilgan perevod kabi (2026-10-09, 02558/04400 bilan solishtirildi): ikkala tomonda bir xil
        // «Перемещение собственных средств <jo'natuvchi firma> от dd.MM.yyyy», qarshi tomon hisobi (agentAccount) aniq, vaqt bir xil
        String purpose = AdeskConfig.TRANSFER_PURPOSE + " " + nameO + " от " + out.date().format(RU_DATE);
        return new TrDocs(ko, ki,
                moneyBody(ko, ki, sum, msDesc(out.id(), "Перемещение", out.description(), null), purpose, expId),
                moneyBody(ki, ko, sum, msDesc(in.id(), "Перемещение", in.description(), null), purpose, null));
    }

    /** MoySklad hujjat statusi (odatdagidek): kirim/chiqim turiga qarab; topilmasa null (status qo'yilmaydi). */
    private final Map<String, Map<String, String>> stateIds = new java.util.concurrent.ConcurrentHashMap<>();

    private ObjectNode stateMeta(String entity, boolean transfer) {
        String name = switch (entity) {
            case "paymentin" -> transfer ? "Перечисления" : "Тулов килинди";
            case "paymentout" -> "Пул кучирилди";
            case "cashin" -> "Олинди";
            case "cashout" -> "Туланди 100%";
            default -> null;
        };
        if (name == null) return null;
        try {
            Map<String, String> ids = stateIds.computeIfAbsent(entity, e -> {
                Map<String, String> m = new HashMap<>();
                JsonNode md = ms.fetchJson("entity/" + e + "/metadata");
                if (md != null) for (JsonNode s : md.path("states")) m.put(s.path("name").asText(), s.path("id").asText());
                return m;
            });
            String id = ids.get(name);
            return id == null ? null : meta("state", entity + "/metadata/states/" + id);
        } catch (Exception e) { return null; }
    }

    /**
     * Perevod legi hujjati tanasi. key — o'z hisobi, agentKey — qarshi tomon hisobi («<orgId>:<acc|CASH>»): agent shu firma;
     * to'lov hujjatida (kassa emas) agentAccount ham qo'yiladi.
     */
    private ObjectNode moneyBody(String key, String agentKey, long sum, String desc, String purpose, String expenseId) {
        String orgId = orgOf(key), accId = key.substring(key.indexOf(':') + 1);
        boolean cash = AdeskMsReader.CASH.equals(accId);
        String agentOrg = orgOf(agentKey), agentAcc = agentKey.substring(agentKey.indexOf(':') + 1);
        ObjectNode b = JN.objectNode();
        b.set("organization", meta("organization", "organization/" + orgId));
        if (!cash) b.set("organizationAccount", meta("account", "organization/" + orgId + "/accounts/" + accId));
        b.set("agent", meta("organization", "organization/" + agentOrg));
        // agentAccount HAR DOIM agent firmaning hisobi bo'lishi shart (aks holda 412/17001 «счет контрагента не принадлежит…»):
        // qarshi tomon bank hisobi — o'sha; kassa bo'lsa — o'z firma ichida hujjatning o'z hisobi (02588/07281), boshqa firmaning
        // kassasi bo'lsa — agent firmaning asosiy hisobi (MoySklad'dagi 67 ta firma-aro to'lovning hammasi shunday, 2026-10-27)
        if (!cash) {
            String aa = agentAccountId(orgId, accId, agentOrg, agentAcc);
            if (aa != null) b.set("agentAccount", meta("account", "organization/" + agentOrg + "/accounts/" + aa));
        }
        b.put("sum", sum);
        b.put("description", desc);
        if (purpose != null) b.put("paymentPurpose", purpose);
        if (expenseId != null) b.set("expenseItem", meta("expenseitem", "expenseitem/" + expenseId));
        return b;
    }

    /** Qarshi tomon (agent firma) hisobi id'si: bank — o'zi; kassa — o'z firmada hujjat hisobi, boshqa firmada asosiy hisob; yo'q — null. */
    String agentAccountId(String orgId, String accId, String agentOrg, String agentAcc) {
        if (!AdeskMsReader.CASH.equals(agentAcc)) return agentAcc;
        if (agentOrg.equals(orgId)) return accId;
        String d = defaultAccount(agentOrg);
        return d.isEmpty() ? null : d;
    }

    /** Firma hisoblari keshi: orgId → asosiy (isDefault, bo'lmasa birinchi) hisob id'si; hisobi yo'q — "". */
    private final Map<String, String> orgDefaultAcc = new java.util.concurrent.ConcurrentHashMap<>();

    private String defaultAccount(String orgId) {
        return orgDefaultAcc.computeIfAbsent(orgId, o -> {
            JsonNode j = ms.fetchJson("entity/organization/" + o + "/accounts?limit=100");
            String first = "";
            if (j != null) for (JsonNode a : j.path("rows")) {
                String id = a.path("id").asText("");
                if (id.isEmpty()) continue;
                if (a.path("isDefault").asBoolean(false)) return id;
                if (first.isEmpty()) first = id;
            }
            return first;
        });
    }

    /** MoySklad 17001 — agentAccount agentga tegishli emas. */
    static boolean agentAccountMismatch(String msg) {
        return msg != null && (msg.contains("17001") || msg.contains("счет контрагента не принадлежит"));
    }

    private String postMoney(AdeskRun r, AdTx t, String key, ObjectNode b, String moment, boolean income) {
        String entity = entityOf(income, key);
        String ext = extCode(t);
        String existing = ms.findByExternalCode(entity, ext);   // B2.4: oldingi urinish yaratgan leg — qayta yaratilmaydi
        if (existing != null) {
            log.info("Adesk perevod legi #{} MoySklad'da allaqachon bor ({} {}) — bog'landi", t.id(), entity, existing);
            return linkAd(r, t, existing, entity, key);
        }
        b.put("moment", moment);
        b.put("applicable", true);
        b.put("externalCode", ext);
        ObjectNode st = stateMeta(entity, true);
        if (st != null) b.set("state", st);
        JsonNode res;
        try {
            res = ms.postEntity("entity/" + entity, b.toString());
        } catch (RuntimeException e) {
            String late = lookupQuietly(entity, ext);   // javob yo'qolgan bo'lishi mumkin — qayta yuborishdan oldin tekshiriladi
            if (late != null) {
                log.warn("Adesk perevod legi #{}: MoySklad javobi yo'qoldi ({}), hujjat yaratilgan — {} ga bog'landi", t.id(), e.getMessage(), late);
                return linkAd(r, t, late, entity, key);
            }
            String held = heldByOwnDocument(r, t, entity, key);   // kod eski/korzinadagi o'z hujjatimizda band bo'lishi mumkin
            if (held != null) return held;
            if (!agentAccountMismatch(e.getMessage()) || !b.has("agentAccount")) throw e;
            // hisob boshqa firmaga ko'chirilgan/o'chirilgan bo'lishi mumkin: kesh yangilanadi va agent firmaning asosiy hisobi bilan bir marta qayta
            orgDefaultAcc.clear();
            String href = b.path("agent").path("meta").path("href").asText("");
            String agentOrg = href.substring(href.lastIndexOf('/') + 1);
            String d = defaultAccount(agentOrg);
            if (d.isEmpty()) b.remove("agentAccount");
            else b.set("agentAccount", meta("account", "organization/" + agentOrg + "/accounts/" + d));
            log.warn("MoySklad 17001 (Adesk #{}): agentAccount agent firmaning asosiy hisobiga almashtirildi, qayta yuborilmoqda", t.id());
            res = ms.postEntity("entity/" + entity, b.toString());
        }
        String id = res == null ? "" : res.path("id").asText("");
        if (id.isEmpty()) throw new IllegalStateException("MoySklad javobida id yo'q (token huquqi?)");
        AdeskLink l = repo.save(AdeskLink.builder().kind(MONEY).msKey(id).adeskId(t.id()).origin(FROM_AD).status(OK).hash(fp(t))
                .name("Adesk #" + t.id()).msType(entity).docDate(t.date()).sumTiyin(t.signedTiyin()).accountKey(key)
                .updatedAt(Instant.now()).build());
        if (r.hasLinks(MONEY)) r.links(MONEY).put(id, l);
        return id;
    }

    /* ==================== Adesk'da tahrirlangan / o'chirilgan → MoySklad ==================== */

    /**
     * Adesk'da kiritilib MoySklad'ga yozilgan operatsiyalar (origin AD), 2026-10-09 user talabi: Adesk'da tahrirlansa —
     * MoySklad hujjati ham o'sha hujjatning o'zida o'zgartiriladi (raqami saqlanadi); o'chirilsa — MoySklad «Корзина» siga o'tadi.
     * txs — Adesk'ning [from, to] dagi operatsiyalari. Ro'yxatda ko'rinmagani id bo'yicha alohida so'raladi: faqat Adesk aniq
     * «topilmadi» desa o'chirilgan hisoblanadi (chala ro'yxat hujjat o'chirmaydi). Hisob turi (kassa ↔ bank) yoki firma
     * o'zgarsa — eski hujjat korzinaga, bog'lanish uziladi va yangisi shu yurishning o'zida qayta yoziladi ({@link #handle}).
     * Chaqiruvchi bog'lanmagan (qo'lda) operatsiyalar ro'yxatini shundan KEYIN tuzishi kerak.
     */
    public void syncEdits(AdeskRun r, List<AdTx> txs, java.time.LocalDate from, java.time.LocalDate to) {
        if (!cfg.reverse()) return;
        Map<String, AdeskLink> L = r.hasLinks(MONEY) ? r.links(MONEY) : null;
        Collection<AdeskLink> all = L != null ? L.values() : repo.findByKind(MONEY);
        Map<Long, AdTx> byId = new HashMap<>();
        txs.forEach(t -> byId.put(t.id(), t));
        List<AdeskLink> ad = new ArrayList<>();
        for (AdeskLink l : all)
            if (FROM_AD.equals(l.getOrigin()) && AdeskSyncService.linked(l)
                    && (byId.containsKey(l.getAdeskId()) || l.getDocDate() != null && !l.getDocDate().isBefore(from) && !l.getDocDate().isAfter(to)))
                ad.add(l);
        if (ad.isEmpty()) return;
        Map<Long, AdeskLink> byAd = new HashMap<>();
        ad.forEach(l -> byAd.put(l.getAdeskId(), l));
        Map<String, String> expenseByName = new HashMap<>();
        r.expenseItems.forEach((id, name) -> expenseByName.put(AdeskSyncService.norm(name), id));
        // B6.1: to'liq yurishda MoySklad holati ham bor — perevod MoySklad'da o'zgartirilgan bo'lsa (manba Adesk) qaytariladi
        Map<String, AdeskMsReader.MsMoneyDoc> msById = new HashMap<>();
        if (r.full && r.allMoney != null) for (AdeskMsReader.MsMoneyDoc d : r.allMoney) msById.put(d.id(), d);

        // 1. ro'yxatda yo'qlari — id bo'yicha: o'chirilganmi yoki sanasi davrdan chiqib ketganmi
        int asked = 0;
        for (AdeskLink l : ad) {
            if (r.stopped()) return;
            if (byId.containsKey(l.getAdeskId())) continue;
            if (asked++ >= 30) { r.note("Adesk'da ko'rinmagan operatsiyalar ko'p — qolgani keyingi tekshiruvda"); break; }
            try {
                Optional<AdTx> t = adc.transaction(l.getAdeskId());
                if (t.isPresent()) byId.put(l.getAdeskId(), t.get());
                else trashDoc(r, L, l);
            } catch (AdeskHttp.AdeskException e) {
                if (e.fatal) throw e;   // boshqa xato — o'chirilgan deb HISOBLANMAYDI
            }
        }
        // 2. o'zgarganlari: Adesk'da tahrirlangani — darhol; faqat MoySklad'da o'zgargani — chegara va tasdiqdan keyin (2026-11-30)
        Set<Long> done = new HashSet<>();
        List<Object[]> msOnly = new ArrayList<>();   // {AdTx, AdeskLink, List<String> farq}
        for (AdeskLink l : ad) {
            if (r.stopped()) return;
            if (!AdeskSyncService.linked(l) || done.contains(l.getAdeskId())) continue;
            AdTx t = byId.get(l.getAdeskId());
            if (t == null) continue;
            String f = fp(t);
            List<String> drift = msDrift(r, t, l, msById);   // 2026-11-29 user: perevod ham, oddiy operatsiya ham
            boolean adeskSame = f.equals(l.getHash()) || l.getHash() == null && sameBasics(r, l, t);
            if (adeskSame && drift.isEmpty()) {
                if (l.getHash() == null) { l.setHash(f); save(L, l); }   // eski bog'lanish — iz yoziladi
                continue;
            }
            if (adeskSame) { msOnly.add(new Object[]{t, l, drift}); continue; }
            applyEdit(r, L, t, l, drift, byId, byAd, expenseByName, msById, done);
        }
        if (r.stopped()) return;
        int n = msOnly.size();
        long base = all.stream().filter(l -> FROM_AD.equals(l.getOrigin()) && AdeskSyncService.linked(l)).count();
        boolean mass = n >= MS_FIX_MIN && n * 100L > MS_FIX_PCT * base;
        String okKey = AdeskSyncService.MASS_OK + MS_FIX;
        if (mass && AdeskSyncService.approvedCount(cfg, MS_FIX) < n) {
            for (Object[] x : msOnly) {
                AdeskLink l = (AdeskLink) x[1];
                @SuppressWarnings("unchecked") List<String> d = (List<String>) x[2];
                r.msFixPending.add(new AdeskRun.MsFix(msNum(l, msById), AdeskSyncService.ruName(String.valueOf(l.getMsType())), d));
            }
            if (cfg.get(okKey).filter(v -> !v.isBlank()).isPresent()) cfg.set(okKey, "");   // kamroq songa berilgan eski tasdiq
            r.note("MoySklad'ni Adesk bo'yicha qaytarish to'xtatildi: " + n + " ta hujjat (Adesk'da kiritilgan " + base + " tadan) — Telegram'da tasdiq so'raldi");
            log.warn("Adesk → MoySklad: {} ta hujjatni qaytarish tasdiq kutmoqda (jami {})", n, base);
            return;
        }
        if (mass) {
            cfg.set(okKey, "");
            r.approvalsUsed.add(MS_FIX);
            r.note("Tasdiqlangan: MoySklad'da " + n + " ta hujjat Adesk bo'yicha qaytarilmoqda");
        } else if (r.full && cfg.get(okKey).filter(v -> !v.isBlank()).isPresent()) cfg.set(okKey, "");   // ishlatilmagan tasdiq — faqat o'z yurishi uchun
        for (Object[] x : msOnly) {
            if (r.stopped()) return;
            AdeskLink l = (AdeskLink) x[1];
            if (done.contains(l.getAdeskId())) continue;
            @SuppressWarnings("unchecked") List<String> d = (List<String>) x[2];
            applyEdit(r, L, (AdTx) x[0], l, d, byId, byAd, expenseByName, msById, done);
        }
    }

    private void applyEdit(AdeskRun r, Map<String, AdeskLink> L, AdTx t, AdeskLink l, List<String> drift, Map<Long, AdTx> byId,
                           Map<Long, AdeskLink> byAd, Map<String, String> expenseByName, Map<String, AdeskMsReader.MsMoneyDoc> msById,
                           Set<Long> done) {
            boolean msDrift = !drift.isEmpty();
            try {
                if (t.transfer()) {
                    AdTx p = t.pairedId() == null ? null : byId.get(t.pairedId());
                    if (p == null && t.pairedId() != null) p = adc.transaction(t.pairedId()).orElse(null);
                    if (p == null) throw new IllegalStateException("perevodning ikkinchi tomoni Adesk'da topilmadi");
                    AdTx out = t.income() ? p : t, in = t.income() ? t : p;
                    editTransfer(r, L, out, in, byAd.get(out.id()), byAd.get(in.id()), expenseByName, msById);
                    done.add(out.id()); done.add(in.id());
                    cleared(out); cleared(in);
                    if (msDrift) {
                        adInMs(r, l, msById, drift);
                        r.inc("tr.msFixed");
                        r.note("MoySklad'da o'zgartirilgan perevod Adesk bo'yicha qaytarildi: " + msNumber(byAd.get(out.id()), msById)
                                + " → " + msNumber(byAd.get(in.id()), msById) + " (" + String.join(", ", drift) + ")");
                    }
                } else {
                    editOp(r, L, t, l, expenseByName, msById);
                    cleared(t);
                    if (msDrift) {
                        adInMs(r, l, msById, drift);
                        r.inc("ad.msFixed");
                        r.note("MoySklad'da o'zgartirilgan (Adesk'da kiritilgan) hujjat Adesk bo'yicha qaytarildi: " + msNumber(l, msById)
                                + " (" + String.join(", ", drift) + ")");
                    }
                }
            } catch (AdeskHttp.AdeskException e) {
                if (e.fatal) throw e;
                fail(r, t, "Adesk'dagi o'zgarish MoySklad'ga o'tmadi: " + e.getMessage());
            } catch (uz.kassa.service.moysklad.MsAuthException e) {
                if (!e.forbidden()) throw e;   // B1: 401 — yurish to'xtaydi; 403 — shu operatsiya xatosi
                fail(r, t, "Adesk'dagi o'zgarish MoySklad'ga o'tmadi: " + e.getMessage());
            } catch (Exception e) {
                fail(r, t, "Adesk'dagi o'zgarish MoySklad'ga o'tmadi: " + e.getMessage());
                log.warn("Adesk #{} o'zgarishi MoySklad'ga o'tmadi: {}", t.id(), e.getMessage());
            }
    }

    /** Izi yo'q (eski) bog'lanish: summa, sana, hisob yozilgandagidek bo'lsa — o'zgarmagan deb hisoblanadi. */
    private static boolean sameBasics(AdeskRun r, AdeskLink l, AdTx t) {
        return Objects.equals(l.getSumTiyin(), t.signedTiyin()) && Objects.equals(l.getDocDate(), t.date())
                && t.accountId() != null && Objects.equals(l.getAccountKey(), r.accountByAd.get(t.accountId()));
    }

    /** Oddiy operatsiya tahriri: hujjat turi va firma o'sha bo'lsa — joyida (PUT), aks holda korzinaga + qayta yoziladi. */
    private void editOp(AdeskRun r, Map<String, AdeskLink> L, AdTx t, AdeskLink l, Map<String, String> expenseByName,
                        Map<String, AdeskMsReader.MsMoneyDoc> msById) {
        String key = keyOf(r, t);
        String entity = entityOf(t.income(), key);
        if (!entity.equals(l.getMsType()) || !orgOf(key).equals(orgOf(l.getAccountKey()))) {
            freeCode(l);   // yangi hujjat o'sha «adesk:N» kodi bilan yoziladi — eskisi kodni band qilmasin
            trashDoc(r, L, l);   // bog'lanish uziladi — handle() shu yurishda yangi hujjat yozadi
            return;
        }
        ObjectNode b = opBody(r, t, key, expenseByName);
        if (!t.date().equals(l.getDocDate()) || msDateOff(t, l, msById)) b.put("moment", msMoment(t.date()));
        put(entity, l.getMsKey(), b);
        relinked(L, l, t, key);
        r.inc("ad.edited");
        log.info("Adesk #{} tahriri MoySklad'ga o'tdi: {} {}", t.id(), entity, l.getMsKey());
    }

    /** Perevod tahriri: ikkala hujjat turi va firmasi o'sha bo'lsa — joyida, aks holda ikkalasi korzinaga + qayta yoziladi. */
    /** B6.1: MoySklad hujjati (perevod legi yoki oddiy operatsiya) Adesk operatsiyasidan nimasi bilan farq qiladi — sana, summa, hisob; bo'sh — teng. */
    private static List<String> msDrift(AdeskRun r, AdTx t, AdeskLink l, Map<String, AdeskMsReader.MsMoneyDoc> msById) {
        AdeskMsReader.MsMoneyDoc d = l == null ? null : msById.get(l.getMsKey());
        if (d == null || !d.currencyIso().isBlank() || t.date() == null) return List.of();
        List<String> out = new ArrayList<>();
        if (!t.date().equals(d.date())) out.add("sana " + d.date().format(DF_RU) + " → " + t.date().format(DF_RU));
        if (Math.abs(t.signedTiyin()) != d.sumTiyin())
            out.add("summa " + uz.kassa.bot.TextUtil.fmtTiyin(d.sumTiyin()) + " → " + uz.kassa.bot.TextUtil.fmtTiyin(Math.abs(t.signedTiyin())));
        String acc = t.accountId() == null ? null : r.accountByAd.get(t.accountId());
        if (acc != null && !acc.equals(d.accountKey())) out.add("hisob " + accName(r, d.accountKey()) + " → " + accName(r, acc));
        return out;
    }

    /** B8: o'zgartirgan xodimga — «bu hujjat Adesk'da kiritilgan, o'zgarishni Adesk'da qiling» (kunlik hisobotda). */
    private static void adInMs(AdeskRun r, AdeskLink l, Map<String, AdeskMsReader.MsMoneyDoc> msById, List<String> drift) {
        AdeskMsReader.MsMoneyDoc d = msById.get(l.getMsKey());
        List<String> ru = new ArrayList<>();
        for (String s : drift) ru.add(s.replaceFirst("^sana ", "сана ").replaceFirst("^summa ", "сумма ").replaceFirst("^hisob ", "ҳисоб "));
        r.staffEvents.add(new StaffIssue(StaffIssue.AD_IN_MS, l.getMsType(), l.getMsKey(), msNum(l, msById), d != null ? d.date() : l.getDocDate(),
                "Adesk'да киритилган ҳужжат MoySklad'да ўзгартирилди (" + String.join(", ", ru) + ") — Adesk бўйича қайтарилди",
                "Бу ҳужжат Adesk'да киритилган — ўзгаришни Adesk'да қилинг", true));
    }

    /** Hisob kaliti → bog'lanishdagi nomi (bo'lmasa kalitning o'zi). */
    private static String accName(AdeskRun r, String key) {
        AdeskLink a = r.hasLinks(ACCOUNT) ? r.links(ACCOUNT).get(key) : null;
        return a != null && a.getName() != null && !a.getName().isBlank() ? a.getName() : key;
    }

    /** MoySklad hujjat raqami (belgisiz). */
    private static String msNum(AdeskLink l, Map<String, AdeskMsReader.MsMoneyDoc> msById) {
        AdeskMsReader.MsMoneyDoc d = l == null ? null : msById.get(l.getMsKey());
        return d != null ? d.number() : l != null && l.getName() != null ? l.getName() : "?";
    }

    private static String msNumber(AdeskLink l, Map<String, AdeskMsReader.MsMoneyDoc> msById) {
        AdeskMsReader.MsMoneyDoc d = l == null ? null : msById.get(l.getMsKey());
        return d != null ? "№" + d.number() : l != null && l.getName() != null ? l.getName() : "?";
    }

    private static boolean msDateOff(AdTx t, AdeskLink l, Map<String, AdeskMsReader.MsMoneyDoc> msById) {
        AdeskMsReader.MsMoneyDoc d = l == null ? null : msById.get(l.getMsKey());
        return d != null && !d.date().equals(t.date());
    }

    private void editTransfer(AdeskRun r, Map<String, AdeskLink> L, AdTx out, AdTx in, AdeskLink lo, AdeskLink li,
                              Map<String, String> expenseByName, Map<String, AdeskMsReader.MsMoneyDoc> msById) {
        TrDocs d = trDocs(r, out, in, expenseByName);
        String eo = entityOf(false, d.ko()), ei = entityOf(true, d.ki());
        boolean inPlace = lo != null && li != null && eo.equals(lo.getMsType()) && ei.equals(li.getMsType())
                && orgOf(d.ko()).equals(orgOf(lo.getAccountKey())) && orgOf(d.ki()).equals(orgOf(li.getAccountKey()));
        if (!inPlace) {
            if (lo != null) { freeCode(lo); trashDoc(r, L, lo); }
            if (li != null) { freeCode(li); trashDoc(r, L, li); }
            return;
        }
        if (!out.date().equals(lo.getDocDate()) || msDateOff(out, lo, msById) || msDateOff(in, li, msById)) {
            String moment = msMoment(out.date());
            d.out().put("moment", moment);
            d.in().put("moment", moment);
        }
        put(eo, lo.getMsKey(), d.out());
        put(ei, li.getMsKey(), d.in());
        relinked(L, lo, out, d.ko());
        relinked(L, li, in, d.ki());
        r.inc("ad.edited", 2);
        log.info("Adesk perevod #{} tahriri MoySklad'ga o'tdi: {} / {}", out.id(), lo.getMsKey(), li.getMsKey());
    }

    private void put(String entity, String id, ObjectNode b) {
        if (ms.putEntity("entity/" + entity + "/" + id, b.toString()) == null)
            throw new IllegalStateException("MoySklad ruxsat bermadi (token huquqi)");
    }

    private void relinked(Map<String, AdeskLink> L, AdeskLink l, AdTx t, String key) {
        l.setHash(fp(t)); l.setSumTiyin(t.signedTiyin()); l.setDocDate(t.date()); l.setAccountKey(key);
        l.setStatus(OK); l.setError(null);
        save(L, l);
    }

    /* ==================== MoySklad'da korzinadan tiklangan (Adesk'da o'chirilgan) hujjatlar ==================== */

    /** Bot belgilari: «[Adesk #N …]» va korzinaga o'tmagan hujjatdagi «❌ Adesk'da o'chirilgan · » boshlanmasi. */
    private static final java.util.regex.Pattern MARKS = java.util.regex.Pattern.compile("\\[Adesk #\\d+[^\\]]*\\]|^❌ Adesk'da o'chirilgan\\s*·?");

    /** Izoh bot belgilarisiz («[Adesk #701] sotuv · статья: Выручка» → «sotuv · статья: Выручка»). */
    static String stripMarks(String desc) {
        String s = desc == null ? "" : MARKS.matcher(desc.trim()).replaceAll(" ");
        s = s.replaceAll("\\s+", " ").trim();
        return s.replaceAll("^(·\\s*)+", "").replaceAll("(\\s*·)+$", "").trim();
    }

    /** Perevod izohidagi foydalanuvchi matni: belgilar va «Перемещение» shabloni olib tashlanadi («… Перемещение · test» → «test»). */
    static String userText(String desc) {
        String s = stripMarks(desc);
        if (s.equals("Перемещение")) return "";
        return s.startsWith("Перемещение · ") ? s.substring("Перемещение · ".length()).trim() : s;
    }

    /**
     * Adesk'da o'chirilgani uchun bot korzinaga o'tkazgan (origin AD, bog'lanish DELETED) hujjat MoySklad'da korzinadan tiklandi
     * yoki qayta проведён qilindi. 2026-11-09: 07.11 da 32 000 000 va 349 300 perevodlar shunday tiklangan, sinxron esa ularni izohdagi
     * o'chgan «[Adesk #N]» ga qayta bog'lagan, syncEdits N ni topmay 10 daqiqada yana korzinaga tashlagan — Adesk'da qaytib chiqmagan.
     * Endi (har hujjat uchun avval Adesk'dan N so'raladi; javob noaniq bo'lsa — keyingi yurishda):
     *  - N Adesk'da bor — oddiy qayta bog'lanish; N boshqa MoySklad hujjatiga bog'langan bo'lsa — xato (ikki nusxa bo'lmasin);
     *  - perevod (chiqim va kirim ikkalasi tiklangan) — Adesk'da qayta perevod yaratiladi, MoySklad izohi va bog'lanish yangi id'larga
     *    o'tadi; perevodning bitta tomoni tiklangan bo'lsa — kutadi (xato matni «Ўтмаган ҳужжатлар» da);
     *  - oddiy operatsiya — endi MoySklad'dan boshqariladi: izohdan belgi olinadi, bog'lanish MS'ga o'tadi, hujjat qaytariladi —
     *    chaqiruvchi (sinxron) uni Adesk'da odatdagidek yaratadi.
     * Bog'lanish DELETED holatda qoladi — syncEdits uni ko'rmaydi, qayta korzinaga tashlamaydi.
     */
    public List<AdeskMsReader.MsMoneyDoc> restoreFromTrash(AdeskRun r, Map<String, AdeskLink> L, List<AdeskMsReader.MsMoneyDoc> docs) {
        List<AdeskMsReader.MsMoneyDoc> plain = new ArrayList<>(), outs = new ArrayList<>(), ins = new ArrayList<>();
        Set<String> mine = new HashSet<>();
        docs.forEach(d -> mine.add(d.id()));
        Set<Long> taken = new HashSet<>();
        for (AdeskLink l : L.values()) if (AdeskSyncService.linked(l) && !mine.contains(l.getMsKey())) taken.add(l.getAdeskId());
        for (AdeskMsReader.MsMoneyDoc d : docs) {
            if (r.stopped()) return plain;
            AdeskLink l = L.get(d.id());
            long n = l.getAdeskId();
            Optional<AdTx> t;
            try { t = adc.transaction(n); }
            catch (AdeskHttp.AdeskException e) { if (e.fatal) throw e; continue; }   // noaniq — o'chirilgan deb hisoblanmaydi
            if (t.isPresent()) {
                if (taken.contains(n)) {
                    restoreErr(L, l, "Adesk #" + n + " boshqa MoySklad hujjatiga bog'langan — bu korzinadan tiklangan eski nusxa, MoySklad'da o'chiring");
                    continue;
                }
                l.setStatus(OK); l.setError(null);
                save(L, l);
                taken.add(n);
                r.inc("ad.relinked");
                continue;
            }
            if (transferLeg(r, d)) (d.income() ? ins : outs).add(d);
            else plain.add(d);
        }
        // perevodlar: chiqim + kirim juftlari (firma, summa, sana bo'yicha — MoySklad'da perevod kabi)
        List<AdeskSyncService.TrPair> pairs = AdeskSyncService.pairTransfers(outs, ins);
        Set<String> paired = new HashSet<>();
        for (AdeskSyncService.TrPair p : pairs) {
            if (r.stopped()) return plain;
            paired.add(p.out().id());
            paired.add(p.in().id());
            try {
                restoreTransfer(r, L, p, taken);
            } catch (AdeskHttp.AdeskException e) {
                if (e.fatal) throw e;
                restoreErr(L, L.get(p.out().id()), "Adesk'da perevod qayta yaratilmadi: " + e.getMessage());
                restoreErr(L, L.get(p.in().id()), "Adesk'da perevod qayta yaratilmadi: " + e.getMessage());
            } catch (uz.kassa.service.moysklad.MsAuthException e) {
                if (!e.forbidden()) throw e;   // B1: 401 — yurish to'xtaydi; 403 — shu perevod xatosi
                restoreErr(L, L.get(p.out().id()), "Adesk'da perevod qayta yaratilmadi: " + e.getMessage());
                restoreErr(L, L.get(p.in().id()), "Adesk'da perevod qayta yaratilmadi: " + e.getMessage());
            } catch (Exception e) {
                restoreErr(L, L.get(p.out().id()), "Adesk'da perevod qayta yaratilmadi: " + e.getMessage());
                restoreErr(L, L.get(p.in().id()), "Adesk'da perevod qayta yaratilmadi: " + e.getMessage());
                log.warn("Tiklangan perevod {} → {} Adesk'da yaratilmadi: {}", p.out().number(), p.in().number(), e.getMessage());
            }
        }
        for (AdeskMsReader.MsMoneyDoc d : outs) if (!paired.contains(d.id()))
            restoreErr(L, L.get(d.id()), "perevodning ikkinchi tomoni (kirim) ham MoySklad korzinasidan tiklanishi kerak — keyin Adesk'da qayta yaratiladi");
        for (AdeskMsReader.MsMoneyDoc d : ins) if (!paired.contains(d.id()))
            restoreErr(L, L.get(d.id()), "perevodning ikkinchi tomoni (chiqim) ham MoySklad korzinasidan tiklanishi kerak — keyin Adesk'da qayta yaratiladi");

        // oddiy operatsiyalar — MoySklad'dan boshqariladigan bo'ladi
        List<AdeskMsReader.MsMoneyDoc> back = new ArrayList<>();
        for (AdeskMsReader.MsMoneyDoc d : plain) {
            AdeskLink l = L.get(d.id());
            String text = stripMarks(d.description());
            try {
                ObjectNode b = JN.objectNode();
                b.put("description", text);
                put(d.entity(), d.id(), b);
            } catch (Exception e) {
                restoreErr(L, l, "MoySklad izohidagi «[Adesk #" + l.getAdeskId() + "]» belgisi olinmadi: " + e.getMessage());
                continue;
            }
            l.setOrigin(FROM_MS); l.setAdeskId(null); l.setHash(null); l.setError(null); l.setStatus(DELETED);
            save(L, l);
            r.inc("ad.restored");
            log.info("MoySklad {} {} korzinadan tiklandi — endi MoySklad'dan boshqariladi, Adesk'da qayta yaratiladi", d.entity(), d.number());
            back.add(new AdeskMsReader.MsMoneyDoc(d.id(), d.entity(), d.number(), d.date(), d.updated(), d.sumTiyin(), d.origTiyin(),
                    d.currencyIso(), d.rate(), d.orgId(), d.accountKey(), d.agentId(), d.agentType(), d.expenseItemId(), text, d.purpose(), d.applicable()));
        }
        return back;
    }

    /** Adesk perevodidan yozilgan leg: izoh «[Adesk #N] Перемещение…»; chiqim — statya «Перемещение», agent o'z firma; kirim — o'tkazma. */
    private boolean transferLeg(AdeskRun r, AdeskMsReader.MsMoneyDoc d) {
        String s = stripMarks(d.description());
        if (!s.equals("Перемещение") && !s.startsWith("Перемещение · ")) return false;
        if (d.income()) return d.incomeTransfer();
        return "organization".equals(d.agentType()) && r.expenseItems != null
                && AdeskSyncService.norm(r.expenseItems.getOrDefault(d.expenseItemId(), "")).equals(AdeskSyncService.norm(cfg.catTransfer()));
    }

    /**
     * Tiklangan perevod jufti → Adesk perevodi. Oldingi urinish yaratib, legini topa olmagan perevod (hisoblar, summa, sana, izoh teng,
     * hech qaysi hujjatga bog'lanmagan) avval qidiriladi — qayta yaratilmaydi. Har leg: MoySklad izohi yangi id bilan, keyin bog'lanish.
     */
    private void restoreTransfer(AdeskRun r, Map<String, AdeskLink> L, AdeskSyncService.TrPair p, Set<Long> taken) {
        AdeskMsReader.MsMoneyDoc o = p.out(), i = p.in();
        Long from = r.account.get(o.accountKey()), to = r.account.get(i.accountKey());
        if (from == null || to == null)
            throw new IllegalStateException("hisob Adesk'da bog'lanmagan (" + (from == null ? o.accountKey() : i.accountKey()) + ")");
        String text = userText(o.description());
        if (text.isEmpty()) text = userText(i.description());
        long tiyin = o.sumTiyin();
        LocalDate date = o.date();
        List<AdTx> day = adc.transactions(date, date);
        AdTx[] legs = AdeskSyncService.findLegs(day, from, to, tiyin, date, text, taken, 0);
        if (legs == null) {
            long maxId = day.stream().mapToLong(AdTx::id).max().orElse(0);
            adc.createTransfer(from, to, AdeskSyncService.som(tiyin), date, text);
            legs = AdeskSyncService.findLegs(adc.transactions(date, date), from, to, tiyin, date, text, taken, maxId);
            if (legs == null)
                throw new IllegalStateException("perevod yaratildi, lekin ro'yxatda topilmadi — keyingi yurishda bog'lanadi, Adesk'da qo'lda yaratmang");
        }
        restoredLeg(L, o, legs[0], text);
        restoredLeg(L, i, legs[1], text);
        taken.add(legs[0].id());
        taken.add(legs[1].id());
        r.inc("ad.restored");
        r.note("Korzinadan tiklangan perevod Adesk'da qayta yaratildi: " + o.number() + " → " + i.number() + " (" + AdeskSyncService.som(tiyin).toPlainString() + ")");
        log.info("MoySklad perevodi {} → {} korzinadan tiklandi — Adesk'da qayta yaratildi #{} / #{}", o.number(), i.number(), legs[0].id(), legs[1].id());
    }

    private void restoredLeg(Map<String, AdeskLink> L, AdeskMsReader.MsMoneyDoc d, AdTx t, String text) {
        ObjectNode b = JN.objectNode();
        b.put("description", msDesc(t.id(), "Перемещение", text, null));
        put(d.entity(), d.id(), b);
        AdeskLink l = L.get(d.id());
        l.setAdeskId(t.id());
        l.setOrigin(FROM_AD);
        relinked(L, l, t, d.accountKey());
    }

    /** Tiklangan hujjat Adesk'ka o'tmadi: bog'lanish DELETED qoladi (syncEdits tegmaydi), sababi «Ўтмаган ҳужжатлар» da ko'rinadi. */
    private void restoreErr(Map<String, AdeskLink> L, AdeskLink l, String msg) {
        if (l == null) return;
        l.setStatus(DELETED);
        l.setError(msg);
        save(L, l);
    }

    /**
     * MoySklad hujjati korzinaga (qayta tiklash mumkin). Korzinaga o'tmasa — проведение olib tashlanadi (summa hisobdan chiqadi,
     * hujjat «❌ Adesk'da o'chirilgan» izohi bilan qoladi). MoySklad'da allaqachon yo'q (404) — bog'lanish yopiladi.
     */
    private void trashDoc(AdeskRun r, Map<String, AdeskLink> L, AdeskLink l) {
        String entity = l.getMsType(), id = l.getMsKey();
        try {
            ms.trashEntity(entity, id);
            r.inc("ad.deleted");
            log.info("Adesk #{} o'chirilgan — MoySklad {} {} korzinaga o'tkazildi", l.getAdeskId(), entity, id);
        } catch (Exception e) {
            // korzinaga o'tmadi — hujjat haqiqatan bormi? (404 «endpoint yo'q» ni «hujjat yo'q» deb adashtirmaslik uchun alohida GET)
            JsonNode doc;
            try {
                doc = ms.fetchJson("entity/" + entity + "/" + id);
                if (doc == null) {   // 401/403 — ruxsat yo'q: o'chirilgan deb hisoblanmaydi
                    failGone(r, l, "Adesk'da o'chirilgan, MoySklad'da o'chirilmadi: ruxsat yo'q (" + e.getMessage() + ") — qo'lda o'chiring");
                    return;
                }
            } catch (Exception ge) {
                if (!String.valueOf(ge.getMessage()).contains("HTTP 404")) {
                    failGone(r, l, "Adesk'da o'chirilgan, MoySklad'da o'chirilmadi: " + ge.getMessage() + " — qo'lda o'chiring");
                    return;
                }
                doc = null;
                log.info("Adesk #{} o'chirilgan — MoySklad {} {} allaqachon yo'q", l.getAdeskId(), entity, id);
            }
            if (doc != null) {
                try {
                    ObjectNode b = JN.objectNode();
                    b.put("applicable", false);
                    b.put("description", ("❌ Adesk'da o'chirilgan · " + doc.path("description").asText("")).trim());
                    put(entity, id, b);
                    r.inc("ad.unposted");
                    log.warn("Adesk #{} o'chirilgan — MoySklad {} {} korzinaga o'tmadi ({}), проведение olib tashlandi", l.getAdeskId(), entity, id, e.getMessage());
                } catch (Exception e2) {
                    failGone(r, l, "Adesk'da o'chirilgan, MoySklad'da o'chirilmadi: " + e2.getMessage() + " — qo'lda o'chiring");
                    return;
                }
            }
        }
        l.setStatus(DELETED);
        l.setError(null);
        save(L, l);
    }

    private void save(Map<String, AdeskLink> L, AdeskLink l) {
        l.setUpdatedAt(Instant.now());
        AdeskLink s = repo.save(l);
        if (L != null && s != null) L.put(s.getMsKey(), s);
    }

    /** O'chirilgan Adesk operatsiyasi bo'yicha xato (⚠️ Xatolar, ADESK turi «ad:<id>»). */
    private void failGone(AdeskRun r, AdeskLink link, String msg) {
        r.inc("ad.toMsError");
        AdeskLink l = repo.findByKindAndMsKey(ADESK, "ad:" + link.getAdeskId())
                .orElse(AdeskLink.builder().kind(ADESK).msKey("ad:" + link.getAdeskId()).build());
        l.setAdeskId(link.getAdeskId());
        l.setStatus(ERROR);
        l.setError(msg);
        l.setName("O'chirilgan · " + link.getMsType() + " " + (link.getName() == null ? "" : link.getName()));
        l.setDocDate(link.getDocDate());
        l.setSumTiyin(link.getSumTiyin());
        l.setUpdatedAt(Instant.now());
        repo.save(l);
    }

    /** Agent: bog'langan kontragent/xodim/tashkilot; bog'lanmagan Adesk kontragenti — MoySklad'da yaratiladi; yo'q — tashkilotning o'zi. */
    private ObjectNode agent(AdeskRun r, AdTx t, String orgId) {
        if (t.contractorId() == null) return meta("organization", "organization/" + orgId);
        for (String kind : List.of(CONTRACTOR, EMPLOYEE, ORGC)) {
            Optional<AdeskLink> l = repo.findByKindAndAdeskId(kind, t.contractorId()).stream()
                    .filter(x -> OK.equals(x.getStatus())).findFirst();
            if (l.isPresent()) {
                String type = switch (kind) { case EMPLOYEE -> "employee"; case ORGC -> "organization"; default -> "counterparty"; };
                return meta(type, type + "/" + l.get().getMsKey());
            }
        }
        String name = t.contractorName() == null || t.contractorName().isBlank() ? "Adesk контрагент #" + t.contractorId() : t.contractorName().trim();
        ObjectNode body = JN.objectNode();
        body.put("name", name);
        body.put("description", "Adesk'дан (#" + t.contractorId() + ")");
        JsonNode res = ms.postEntity("entity/counterparty", body.toString());
        String id = res == null ? "" : res.path("id").asText("");
        if (id.isEmpty()) throw new IllegalStateException("MoySklad'da kontragent yaratilmadi");
        AdeskLink l = repo.save(AdeskLink.builder().kind(CONTRACTOR).msKey(id).adeskId(t.contractorId()).name(name)
                .origin(FROM_AD).status(OK).updatedAt(Instant.now()).build());
        if (r.hasLinks(CONTRACTOR)) r.links(CONTRACTOR).put(id, l);
        r.inc("ad.ctToMs");
        return meta("counterparty", "counterparty/" + id);
    }

    /** Chiqim statyasi → MoySklad «Статья расходов» id (yo'q bo'lsa xuddi shu nom bilan yaratiladi). */
    private String expenseId(AdeskRun r, AdTx t, String cat, Map<String, String> byName) {
        String name = cat.isEmpty() ? "Прочие расходы" : cat;
        String id = byName.get(AdeskSyncService.norm(name));
        if (id != null) return id;
        ObjectNode body = JN.objectNode();
        body.put("name", name);
        JsonNode res = ms.postEntity("entity/expenseitem", body.toString());
        id = res == null ? "" : res.path("id").asText("");
        if (id.isEmpty()) throw new IllegalStateException("MoySklad'da statya yaratilmadi: " + name);
        byName.put(AdeskSyncService.norm(name), id);
        if (t.categoryId() != null && repo.findByKindAndMsKey(CATEGORY, "out:" + name).isEmpty())
            repo.save(AdeskLink.builder().kind(CATEGORY).msKey("out:" + name).adeskId(t.categoryId()).name(name)
                    .origin(FROM_AD).status(OK).updatedAt(Instant.now()).build());
        r.inc("ad.catToMs");
        r.note("MoySklad'da yangi chiqim statyasi yaratildi: " + name);
        return id;
    }

    private ObjectNode meta(String type, String path) {
        ObjectNode m = JN.objectNode();
        m.put("href", props.getMoysklad().getBaseUrl() + "/entity/" + path);
        m.put("type", type);
        m.put("mediaType", "application/json");
        ObjectNode o = JN.objectNode();
        o.set("meta", m);
        return o;
    }
}
