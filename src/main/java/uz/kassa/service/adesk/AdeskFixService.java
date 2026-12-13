package uz.kassa.service.adesk;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import uz.kassa.bot.Sender;
import uz.kassa.domain.AdeskLink;
import uz.kassa.domain.AppUser;
import uz.kassa.domain.McpFix;
import uz.kassa.domain.Role;
import uz.kassa.mcp.McpPrincipal;
import uz.kassa.repo.AdeskLinkRepo;
import uz.kassa.repo.AppUserRepo;
import uz.kassa.repo.McpFixRepo;
import uz.kassa.service.AuditService;
import uz.kassa.service.NotifySwitches;
import uz.kassa.service.adesk.AdeskClient.AdTx;
import uz.kassa.service.adesk.AdeskClient.AdCommit;
import uz.kassa.service.adesk.AdeskMsReader.MsGoodsDoc;
import uz.kassa.service.adesk.AdeskMsReader.MsMoneyDoc;
import uz.kassa.service.moysklad.MoySkladClient;

import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.*;

import static uz.kassa.bot.Keyboards.*;
import static uz.kassa.bot.TextUtil.esc;
import static uz.kassa.bot.TextUtil.fmtTiyin;
import static uz.kassa.domain.AdeskLink.*;
import static uz.kassa.domain.McpFix.*;

/**
 * 🤖 MCP tuzatishlari (spec §7, §13.1): preview → Telegram'da SuperAdmin ✅ → «adesk» oqimida bajarish.
 * Preview hech narsani o'zgartirmaydi; ✅ bosilganda holat qayta tekshiriladi (fingerprint) — preview'dan keyin
 * o'zgargan bo'lsa bajarilmaydi. Claude ilovasidagi «doim ruxsat berish» bu tasdiqni chetlab o'tolmaydi.
 * MoySklad'da hech narsa o'chirilmaydi; MoySklad'ga faqat Adesk'da kiritilgan hujjatning sanasi/summasi yoziladi (align).
 */
@Service
@Slf4j
public class AdeskFixService {

    public record FixView(String fixId, String action, String status, String preview, List<String> changes, String result, Instant expiresAt) {}

    static final int MAX = 50;
    static final Duration TTL = Duration.ofMinutes(15);
    public static final Set<String> ACTIONS = Set.of("resync", "remove_adesk_record", "relink", "align", "link_account", "run_sync");
    private static final String RULE = "━━━━━━━━━━━━━━━━━━━━";
    private static final DateTimeFormatter DF = DateTimeFormatter.ofPattern("dd.MM.yyyy");
    private static final DateTimeFormatter MS_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final SecureRandom RND = new SecureRandom();

    private final McpFixRepo fixes;
    private final AdeskLinkRepo links;
    private final AdeskClient ad;
    private final AdeskSyncService sync;
    private final AdeskRunner runner;
    private final MoySkladClient ms;
    private final AdeskMsReader msr;
    private final AppUserRepo users;
    private final Sender sender;
    private final NotifySwitches sw;
    private final AuditService audit;
    private final AdeskConfig cfg;
    private final ObjectMapper om;

    public AdeskFixService(McpFixRepo fixes, AdeskLinkRepo links, AdeskClient ad, AdeskSyncService sync, AdeskRunner runner, MoySkladClient ms,
                           AdeskMsReader msr, AppUserRepo users, Sender sender, NotifySwitches sw, AuditService audit, AdeskConfig cfg,
                           ObjectMapper om) {
        this.fixes = fixes; this.links = links; this.ad = ad; this.sync = sync; this.runner = runner; this.ms = ms; this.msr = msr;
        this.users = users; this.sender = sender; this.sw = sw; this.audit = audit; this.cfg = cfg; this.om = om;
    }

    /** Ko'rinish: nima o'zgarishi va holat izi; plan qabul qilinmasa — IllegalArgumentException (sababi bilan). */
    private record Plan(List<String> changes, String fingerprint) {}

    /* ==================== ochiq API ==================== */

    public FixView preview(String action, JsonNode target, JsonNode params, McpPrincipal p) {
        if (!ACTIONS.contains(action)) throw new IllegalArgumentException("Noma'lum amal: " + action + ". Mumkin: " + new TreeSet<>(ACTIONS));
        JsonNode t = target == null || target.isNull() ? om.createObjectNode() : target;
        Plan pl = plan(action, t);
        McpFix f = McpFix.builder().id(newId()).action(action).target(t.toString()).params(params == null ? null : params.toString())
                .preview(String.join("\n", pl.changes())).fingerprint(pl.fingerprint()).status(PREVIEW).requestedBy(p.userId())
                .expiresAt(Instant.now().plus(TTL)).build();
        fixes.save(f);
        return view(f);
    }

    /** Telegram'ga tasdiq so'rovi yuboriladi; hech narsa bajarilmaydi. verify_only (test bot) — rad etiladi. */
    public FixView requestApply(String fixId, McpPrincipal p) {
        if (cfg.verifyOnly()) throw new IllegalArgumentException(uz.kassa.config.AppProps.VERIFY_ONLY_TEXT);
        McpFix f = load(fixId);
        if (!PREVIEW.equals(f.getStatus())) throw new IllegalArgumentException("Tuzatish #" + fixId + " holati: " + f.getStatus());
        AppUser owner = users.findById(p.userId()).orElseThrow(() -> new IllegalArgumentException("Kalit egasi topilmadi"));
        if (owner.getTelegramId() == null) throw new IllegalArgumentException("Kalit egasining Telegram'i botga ulanmagan — tasdiq yuborib bo'lmaydi");
        // B9 (3.10-3): ✅ hammasini bajaradi — ro'yxat xabarga sig'masa, avval to'liq ro'yxat fayli; yetmasa tasdiq so'ralmaydi
        if (truncated(f) && !sender.sendDocumentOk(owner.getTelegramId(), nz(f.getPreview()).getBytes(java.nio.charset.StandardCharsets.UTF_8),
                "tuzatish-" + fixId + ".txt", "🤖 Tuzatish #" + fixId + " — to'liq ro'yxat (" + nz(f.getPreview()).split("\n").length + " ta)"))
            throw new IllegalStateException("To'liq ro'yxat fayli Telegram'ga yuborilmadi — tasdiq so'ralmadi, qayta urining");
        String text = "🤖 <b>Adesk tuzatishi</b> · #" + fixId + "\n" + RULE + "\n" + tgPreview(f)
                + "\n\nSo'radi: " + esc(p.userName()) + " (Claude orqali)\nTasdiqlaysizmi?";
        Integer msg = sender.sendId(owner.getTelegramId(), text,
                inline(List.of(irow(btn("✅ Tasdiqlash", "a:adqy:" + fixId), btn("❌ Bekor", "a:adqn:" + fixId)))));
        if (msg == null) throw new IllegalStateException("Telegram'ga tasdiq xabari yuborilmadi — tuzatish kutishga qo'yilmadi, qayta urining");
        f.setStatus(PENDING);
        f.setTgChat(owner.getTelegramId());
        f.setTgMsg(msg);
        f.setUpdatedAt(Instant.now());
        fixes.save(f);
        return view(f);
    }

    public FixView status(String fixId) { return view(load(fixId)); }

    public List<McpFix> recent() { return fixes.findTop10ByStatusInOrderByUpdatedAtDesc(List.of(APPLIED, FAILED, REJECTED)); }

    /** Telegram tugmasi (a:adqy / a:adqn). */
    public void onTelegram(String fixId, boolean approve, AppUser u, long chatId, int msgId) {
        if (u == null || u.getRole() != Role.SUPERADMIN) { sender.send(chatId, "⚠️ Faqat SuperAdmin tasdiqlaydi."); return; }
        // verify_only: allaqachon kutayotgan tuzatish ham bajarilmaydi (✅); ❌ — oddiy bekor qilish
        if (approve && cfg.verifyOnly()) { sender.send(chatId, uz.kassa.config.AppProps.VERIFY_ONLY_TEXT); return; }
        Optional<McpFix> o = fixes.findById(fixId);
        if (o.isEmpty()) { sender.send(chatId, "⚠️ Tuzatish #" + fixId + " topilmadi."); return; }
        McpFix f = o.get();
        expire(f);
        if (EXPIRED.equals(f.getStatus())) { edit(chatId, msgId, f, "⌛ Muddati o'tdi — Claude'dan qayta so'rang."); return; }
        if (!PENDING.equals(f.getStatus())) { sender.send(chatId, "ℹ️ Tuzatish #" + fixId + " holati: " + f.getStatus()); return; }
        if (!approve) {
            f.setStatus(REJECTED); f.setApprovedBy(u.getId()); f.setUpdatedAt(Instant.now());
            fixes.save(f);
            audit.log(u.getId(), "ADESK_MCP_FIX", "mcp_fix", null, "#" + fixId + " rad etildi");
            edit(chatId, msgId, f, "❌ Bekor qilindi.");
            return;
        }
        if ("run_sync".equals(f.getAction())) { runSync(f, u, chatId, msgId); return; }
        boolean started = runner.requestJob("tuzatish #" + fixId, r -> execute(fixId, u, chatId, msgId, r));
        if (!started) { sender.send(chatId, "⏳ Sinxron yurmoqda — tugagach ✅ ni qayta bosing (tuzatish #" + fixId + " kutmoqda)."); return; }
        McpFix now = fixes.findById(fixId).orElse(f);
        if (PENDING.equals(now.getStatus())) edit(chatId, msgId, now, "⏳ Bajarilmoqda…");
    }

    /* ==================== bajarish ==================== */

    void execute(String fixId, AppUser u, long chatId, int msgId, AdeskRun r) {
        McpFix f = load(fixId);
        JsonNode t = parse(f.getTarget());
        try {
            Plan now;
            try { now = plan(f.getAction(), t); }
            catch (IllegalArgumentException e) { throw new IllegalStateException("Holat preview'dan keyin o'zgargan: " + e.getMessage()); }
            if (!Objects.equals(now.fingerprint(), f.getFingerprint()))
                throw new IllegalStateException("Holat preview'dan keyin o'zgargan — bajarilmadi. Claude'dan qayta preview so'rang.");
            f.setStatus(APPROVED); f.setApprovedBy(u.getId()); f.setUpdatedAt(Instant.now());
            fixes.save(f);
            String res = apply(f.getAction(), t, r);
            f.setStatus(APPLIED); f.setResult(res); f.setUpdatedAt(Instant.now());
            fixes.save(f);
            audit.log(u.getId(), "ADESK_MCP_FIX", "mcp_fix", null, "#" + fixId + " " + f.getAction() + ": " + res);
            edit(chatId, msgId, f, "✅ Bajarildi: " + res);
            notifyOthers(u, "🤖 MCP orqali tuzatildi (#" + fixId + "): " + res + " · tasdiqladi: " + u.getFullName());
        } catch (Exception e) {
            f.setStatus(FAILED); f.setApprovedBy(u.getId()); f.setResult(e.getMessage()); f.setUpdatedAt(Instant.now());
            fixes.save(f);
            audit.log(u.getId(), "ADESK_MCP_FIX", "mcp_fix", null, "#" + fixId + " xato: " + e.getMessage());
            edit(chatId, msgId, f, "⚠️ Bajarilmadi: " + e.getMessage());
            log.warn("MCP tuzatish #{} bajarilmadi: {}", fixId, e.getMessage());
        }
    }

    private void runSync(McpFix f, AppUser u, long chatId, int msgId) {
        boolean full = parse(f.getTarget()).path("full").asBoolean(false);
        if (!runner.requestRun(full, chatId)) { sender.send(chatId, "⏳ Sinxron allaqachon yurmoqda — tugagach ✅ ni qayta bosing."); return; }
        f.setStatus(APPLIED); f.setApprovedBy(u.getId()); f.setResult((full ? "To'liq sinxron" : "Sinxron") + " ishga tushirildi");
        f.setUpdatedAt(Instant.now());
        fixes.save(f);
        audit.log(u.getId(), "ADESK_MCP_FIX", "mcp_fix", null, "#" + f.getId() + " run_sync full=" + full);
        edit(chatId, msgId, f, "✅ " + f.getResult() + " — natija shu chatga keladi.");
    }

    private String apply(String action, JsonNode t, AdeskRun r) {
        return switch (action) {
            case "remove_adesk_record" -> {
                List<Long> tx = txIds(t), cm = ids(t, "commitments");
                if (!tx.isEmpty()) {
                    ad.removeTransactions(tx);
                    for (Long id : tx) for (AdeskLink l : links.findByKindAndAdeskId(MONEY, id)) close(l);
                }
                for (Long id : cm) {
                    ad.removeCommitment(id);
                    for (AdeskLink l : links.findByKindAndAdeskId(COMMIT, id)) close(l);
                }
                List<Long> all = new ArrayList<>(tx);
                all.addAll(cm);
                yield "Adesk'dan o'chirildi: " + all.size() + " ta yozuv " + all;
            }
            case "resync" -> {
                List<AdeskSyncService.DocRef> refs = docRefs(t);
                sync.resync(r, refs);
                if (r.fatal != null) throw new IllegalStateException(r.fatal);
                int created = r.get("tx.created") + r.get("cm.created") + r.get("ad.restored"), updated = r.get("tx.updated") + r.get("cm.updated"),
                        removed = r.get("tx.removed") + r.get("cm.removed"), errors = r.get("tx.error") + r.get("cm.error");
                if (created + updated + removed + errors == 0)
                    yield "O'zgarish bo'lmadi: " + refs.size() + " ta hujjat Adesk'da allaqachon shu holatda yoki sinxron uni yubormaydi "
                            + "(Adesk'da kiritilgan hujjat, perevod legi) — adesk_document bilan tekshiring";
                yield "Qayta yuborildi: " + refs.size() + " ta hujjat (yaratildi " + created + ", yangilandi " + updated + ", o'chirildi " + removed
                        + ", xato " + errors + ")";
            }
            case "relink" -> {
                AdeskLink l = links.findByKindAndMsKey(MONEY, t.path("msId").asText())
                        .orElse(AdeskLink.builder().kind(MONEY).msKey(t.path("msId").asText()).build());
                l.setAdeskId(t.path("adeskId").asLong());
                l.setMsType(t.path("entity").asText());
                l.setStatus(OK); l.setError(null); l.setHash(null); l.setOrigin(FROM_MS); l.setUpdatedAt(Instant.now());
                links.save(l);
                yield "Bog'landi: MoySklad " + t.path("msId").asText() + " ↔ Adesk #" + t.path("adeskId").asLong() + " (keyingi sinxronda yangilanadi)";
            }
            case "align" -> {
                List<Leg> legs = legs(t);
                for (Leg g : legs) {
                    ObjectNode b = om.createObjectNode();
                    b.put("moment", msMoment(g.adDate()));
                    if (g.adTiyin() != g.doc().sumTiyin()) b.put("sum", g.adTiyin());
                    if (ms.putEntity("entity/" + g.doc().entity() + "/" + g.doc().id(), b.toString()) == null)
                        throw new IllegalStateException("MoySklad ruxsat bermadi (token huquqi)");
                    g.link().setDocDate(g.adDate());
                    g.link().setUpdatedAt(Instant.now());
                    links.save(g.link());
                }
                yield "MoySklad Adesk'ka tenglandi: " + legs.stream().map(g -> AdeskSyncService.ruName(g.doc().entity()) + " №" + g.doc().number()).toList();
            }
            case "link_account" -> {
                String key = t.path("msAccountKey").asText();
                long id = t.path("adeskAccountId").asLong();
                AdeskLink l = links.findByKindAndMsKey(ACCOUNT, key).orElse(AdeskLink.builder().kind(ACCOUNT).msKey(key).build());
                l.setAdeskId(id); l.setAccountKey(key); l.setStatus(OK); l.setError(null); l.setHash(null); l.setUpdatedAt(Instant.now());
                if (l.getName() == null) l.setName(t.path("adeskAccountName").asText(null));
                links.save(l);
                yield "Hisob bog'landi: MoySklad " + key + " ↔ Adesk #" + id + " (keyingi sinxronda qo'llanadi)";
            }
            default -> throw new IllegalArgumentException("Noma'lum amal: " + action);
        };
    }

    private void close(AdeskLink l) {
        l.setStatus(DELETED); l.setError("🤖 MCP orqali Adesk'dan o'chirildi"); l.setUpdatedAt(Instant.now());
        links.save(l);
    }

    /* ==================== reja (preview va qayta tekshiruv) ==================== */

    private Plan plan(String action, JsonNode t) {
        List<String> ch = new ArrayList<>();
        StringBuilder fp = new StringBuilder(action);
        switch (action) {
            case "remove_adesk_record" -> {
                List<Long> tx = ids(t, "transactions"), cm = ids(t, "commitments");
                if (tx.isEmpty() && cm.isEmpty()) throw new IllegalArgumentException("target: {\"transactions\":[…]} yoki {\"commitments\":[…]}");
                limit(tx.size() + cm.size());
                Set<Long> all = new LinkedHashSet<>(tx);
                Map<Long, AdTx> got = new LinkedHashMap<>();
                for (Long id : tx) {
                    AdTx x = ad.transaction(id).orElseThrow(() -> new IllegalArgumentException("Adesk'da operatsiya #" + id + " yo'q"));
                    got.put(id, x);
                    if (x.transfer() && x.pairedId() != null) all.add(x.pairedId());   // perevod butunligicha o'chadi
                }
                limit(all.size() + cm.size());
                for (Long id : all) {
                    AdTx x = got.containsKey(id) ? got.get(id)
                            : ad.transaction(id).orElseThrow(() -> new IllegalArgumentException("Adesk'da perevodning ikkinchi legi #" + id + " yo'q"));
                    guardNoLiveMs(MONEY, id);   // ikkinchi leg ham: tirik MoySklad hujjatiga bog'langan bo'lsa perevod o'chirilmaydi
                    ch.add("Adesk " + (x.transfer() ? "perevod legi" : "operatsiya") + " #" + id + " · " + x.date().format(DF) + " · "
                            + fmtTiyin(Math.abs(x.signedTiyin())) + " so'm · «" + cut(x.description()) + "» — o'chiriladi");
                    fp.append("|t").append(id).append(':').append(x.amount()).append(':').append(x.date());
                }
                Map<Long, AdCommit> cms = new HashMap<>();
                if (!cm.isEmpty()) {   // B9 (3.10-4): o'chiriladigan yozuv ko'rsatiladi va izga kiradi (preview'dan keyin o'zgarsa — bajarilmaydi)
                    LocalDate end = cfg.today() != null && cfg.today().isAfter(cfg.effectiveEnd()) ? cfg.today() : cfg.effectiveEnd();
                    for (AdCommit c : ad.commitments(cfg.start(), end)) cms.put(c.id(), c);
                }
                for (Long id : cm) {
                    AdCommit c = cms.get(id);
                    if (c == null) throw new IllegalArgumentException("Adesk'da начисление #" + id + " sinxron davrida topilmadi");
                    List<AdeskLink> cl = links.findByKindAndAdeskId(COMMIT, id);
                    boolean linked = cl.stream().anyMatch(AdeskSyncService::linked);
                    if (!linked && AdeskSyncService.goodsHead(c.description()) == null)
                        throw new IllegalArgumentException("Adesk начисление #" + id + " («" + cut(c.description()) + "») Adesk'da qo'lda kiritilgan — "
                                + "MCP o'chirmaydi; kerak bo'lsa Adesk'da qo'lda o'chiring");
                    guardNoLiveMs(COMMIT, id);
                    ch.add("Adesk начисление #" + id + " · " + (c.date() == null ? "?" : c.date().format(DF)) + " · "
                            + fmtTiyin(AdeskSyncService.tiyin(c.amount())) + " so'm · «" + cut(c.description()) + "» — o'chiriladi");
                    fp.append("|c").append(id).append(':').append(c.amount()).append(':').append(c.date()).append(':').append(nz(c.description()))
                            .append(':').append(cl.stream().map(AdeskLink::getStatus).toList());
                }
            }
            case "resync" -> {
                List<AdeskSyncService.DocRef> refs = docRefs(t);
                if (refs.isEmpty()) throw new IllegalArgumentException("target: {\"docs\":[{\"entity\":…,\"id\":…}]}");
                limit(refs.size());
                for (AdeskSyncService.DocRef d : refs) {
                    if (AdeskMsReader.MONEY_ENTITIES.contains(d.entity())) {
                        MsMoneyDoc m = msr.moneyDoc(d.entity(), d.id()).orElseThrow(() -> new IllegalArgumentException("MoySklad'da " + d.entity() + " " + d.id() + " yo'q"));
                        inScope(m.date(), m.accountKey(), m.number());
                        boolean alive = m.applicable() && m.sumTiyin() > 0;
                        ch.add("MoySklad " + AdeskSyncService.ruName(m.entity()) + " №" + m.number() + " · " + m.date().format(DF) + " · "
                                + fmtTiyin(m.sumTiyin()) + " so'm — " + (alive ? "Adesk'ka qayta yuboriladi"
                                : "MoySklad'da проведён emas (yoki korzinada): Adesk'dagi yozuvi o'chiriladi"));
                        fp.append('|').append(m.id()).append(':').append(m.updated()).append(':').append(m.applicable());
                    } else if (AdeskMsReader.goodsEntities(cfg.retail()).containsKey(d.entity())) {
                        MsGoodsDoc g = msr.goodsDoc(d.entity(), d.id()).orElseThrow(() -> new IllegalArgumentException("MoySklad'da " + d.entity() + " " + d.id() + " yo'q"));
                        inScope(g.date(), null, g.number());
                        boolean alive = g.applicable() && g.sumTiyin() > 0;
                        ch.add("MoySklad " + AdeskSyncService.ruName(g.entity()) + " №" + g.number() + " · " + g.date().format(DF) + " · "
                                + fmtTiyin(g.sumTiyin()) + " so'm — " + (alive ? "Adesk'da qayta yaratiladi (eski yozuv o'chiriladi)"
                                : "MoySklad'da проведён emas (yoki korzinada): Adesk'dagi yozuvi o'chiriladi"));
                        fp.append('|').append(g.id()).append(':').append(g.updated()).append(':').append(g.applicable());
                    } else throw new IllegalArgumentException("Noma'lum hujjat turi: " + d.entity());
                }
            }
            case "relink" -> {
                String entity = t.path("entity").asText(), msId = t.path("msId").asText();
                long adId = t.path("adeskId").asLong(0);
                if (!AdeskMsReader.MONEY_ENTITIES.contains(entity) || adId == 0) throw new IllegalArgumentException("relink faqat pul hujjatlari: {entity, msId, adeskId}");
                MsMoneyDoc m = msr.moneyDoc(entity, msId).filter(MsMoneyDoc::applicable).orElseThrow(() -> new IllegalArgumentException("MoySklad'da проведён hujjat yo'q"));
                AdTx x = ad.transaction(adId).orElseThrow(() -> new IllegalArgumentException("Adesk'da operatsiya #" + adId + " yo'q"));
                if (x.transfer()) throw new IllegalArgumentException("Adesk #" + adId + " — perevod legi, oddiy hujjatga bog'lanmaydi");
                if (x.income() != m.income()) throw new IllegalArgumentException("Yo'nalish mos emas (kirim/chiqim) — bog'lab bo'lmaydi");
                if (Math.abs(x.signedTiyin()) != m.sumTiyin() || !x.date().equals(m.date()))
                    throw new IllegalArgumentException("Summa yoki sana mos emas — bog'lab bo'lmaydi (resync yoki remove_adesk_record ishlating)");
                Long wantAcc = links.findByKind(ACCOUNT).stream().filter(a -> AdeskSyncService.linked(a) && a.getMsKey().equals(m.accountKey()))
                        .map(AdeskLink::getAdeskId).findFirst().orElse(null);
                if (wantAcc == null || !wantAcc.equals(x.accountId())) throw new IllegalArgumentException("Hisob mos emas — bog'lab bo'lmaydi");
                if (links.findByKindAndAdeskId(MONEY, adId).stream().anyMatch(l -> AdeskSyncService.linked(l) && !l.getMsKey().equals(msId)))
                    throw new IllegalArgumentException("Adesk #" + adId + " boshqa MoySklad hujjatiga bog'langan");
                for (AdeskLink cur : links.findByKind(MONEY)) {
                    if (!cur.getMsKey().equals(msId) || !AdeskSyncService.linked(cur) || Objects.equals(cur.getAdeskId(), adId)) continue;
                    if (FROM_AD.equals(cur.getOrigin())) throw new IllegalArgumentException("Hujjat Adesk'da kiritilgan (Adesk #" + cur.getAdeskId() + ") — qayta bog'lanmaydi");
                    if (ad.transaction(cur.getAdeskId()).isPresent())
                        throw new IllegalArgumentException("Hujjat allaqachon Adesk #" + cur.getAdeskId() + " ga bog'langan va u mavjud — "
                                + "qayta bog'lansa u yetim qolardi; ortiqchasini remove_adesk_record bilan o'chiring");
                }
                ch.add("MoySklad " + AdeskSyncService.ruName(entity) + " №" + m.number() + " ↔ Adesk #" + adId + " bog'lanadi");
                fp.append('|').append(m.updated()).append(':').append(x.amount()).append(':').append(x.date());
            }
            case "align" -> {
                if (!"adesk_to_ms".equals(t.path("direction").asText("adesk_to_ms")))
                    throw new IllegalArgumentException("MoySklad → Adesk uchun resync ishlating; Adesk'da kiritilgan perevodni Adesk'da tahrirlang");
                for (Leg g : legs(t)) {
                    if (!g.adDate().equals(g.doc().date()))
                        ch.add("MoySklad " + AdeskSyncService.ruName(g.doc().entity()) + " №" + g.doc().number() + ": sana " + g.doc().date().format(DF)
                                + " → " + g.adDate().format(DF));
                    if (g.adTiyin() != g.doc().sumTiyin())
                        ch.add("MoySklad " + AdeskSyncService.ruName(g.doc().entity()) + " №" + g.doc().number() + ": summa " + fmtTiyin(g.doc().sumTiyin())
                                + " → " + fmtTiyin(g.adTiyin()));
                    fp.append('|').append(g.doc().id()).append(':').append(g.doc().date()).append(':').append(g.doc().sumTiyin())
                            .append(':').append(g.adDate()).append(':').append(g.adTiyin());
                }
                if (ch.isEmpty()) throw new IllegalArgumentException("Farq yo'q — MoySklad va Adesk teng");
            }
            case "link_account" -> {
                String key = t.path("msAccountKey").asText("");
                long id = t.path("adeskAccountId").asLong(0);
                if (key.isBlank() || id == 0) throw new IllegalArgumentException("Ikkala tomonni ko'rsating: msAccountKey va adeskAccountId");
                for (AdeskLink l : links.findByKind(ACCOUNT)) {
                    if (!AdeskSyncService.linked(l)) continue;
                    if (l.getMsKey().equals(key)) throw new IllegalArgumentException("MoySklad hisobi allaqachon bog'langan («" + l.getName()
                            + "», Adesk #" + l.getAdeskId() + ") — qayta bog'lash faqat botda: ⚙️ Sozlamalar → 🔗 Hisoblarni bog'lash");
                    if (Objects.equals(l.getAdeskId(), id)) throw new IllegalArgumentException("Adesk hisobi #" + id + " allaqachon bog'langan (" + l.getMsKey() + ")");
                }
                var adAcc = ad.bankAccounts().stream().filter(a -> a.id() == id).findFirst()
                        .orElseThrow(() -> new IllegalArgumentException("Adesk'da hisob #" + id + " yo'q"));
                var msAcc = msr.accounts(msr.orgs()).stream().filter(a -> a.key().equals(key)).findFirst()
                        .orElseThrow(() -> new IllegalArgumentException("MoySklad'da hisob " + key + " yo'q (adesk_account_balances dagi msAccountKey ni bering)"));
                ch.add("Adesk hisobi «" + adAcc.name() + "» ↔ MoySklad hisobi «" + msAcc.rawName() + "» bog'lanadi; keyingi to'liq sinxronda Adesk hisobi "
                        + "MoySklad nomini oladi, o'z firmasiga o'tadi va boshlang'ich qoldig'i MoySklad bo'yicha qayta yoziladi");
                fp.append('|').append(key).append(':').append(id);
            }
            case "run_sync" -> {
                boolean full = t.path("full").asBoolean(false);
                ch.add(full ? "To'liq sinxron: MoySklad'da o'chirilgan/проведён bo'lmagan hujjatlarning Adesk yozuvlari olib tashlanadi, "
                        + "o'zgarganlari tiklanadi, keyin solishtirish hisoboti keladi (har kuni 21:00 da ham shunday yuradi)"
                        : "Inkremental sinxron: MoySklad'da oxirgi o'zgarganlar Adesk'ka yuboriladi");
            }
            default -> throw new IllegalArgumentException("Noma'lum amal: " + action);
        }
        return new Plan(ch, AdeskSyncService.sha(fp.toString()));
    }

    /** align uchun legar: hujjat (va perevod bo'lsa — ikkinchi legi) + Adesk sanasi/summasi. Faqat Adesk'da kiritilgan hujjat. */
    private record Leg(MsMoneyDoc doc, AdeskLink link, LocalDate adDate, long adTiyin) {}

    private List<Leg> legs(JsonNode t) {
        String entity = t.path("entity").asText(), msId = t.path("msId").asText();
        AdeskLink l = links.findByKind(MONEY).stream().filter(x -> x.getMsKey().equals(msId)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("MoySklad hujjati Adesk'ka bog'lanmagan"));
        if (!FROM_AD.equals(l.getOrigin()))
            throw new IllegalArgumentException("Hujjat MoySklad'dan kelgan — MoySklad asosiy, Adesk'ni tenglash uchun resync ishlating");
        // B9 (3.10-5): entity MoySklad PUT yo'liga qo'shiladi — faqat pul hujjati va bog'lanishdagi turi bilan bir xil
        if (!AdeskMsReader.MONEY_ENTITIES.contains(entity) || !entity.equals(l.getMsType()))
            throw new IllegalArgumentException("entity noto'g'ri: «" + entity + "» — bu hujjat turi «" + l.getMsType() + "»");
        AdTx x = ad.transaction(l.getAdeskId()).orElseThrow(() -> new IllegalArgumentException("Adesk'da operatsiya #" + l.getAdeskId() + " yo'q"));
        List<Leg> out = new ArrayList<>();
        out.add(new Leg(msr.moneyDoc(entity, msId).orElseThrow(() -> new IllegalArgumentException("MoySklad'da hujjat yo'q")), l, x.date(), Math.abs(x.signedTiyin())));
        if (x.transfer() && x.pairedId() != null)
            for (AdeskLink p : links.findByKindAndAdeskId(MONEY, x.pairedId()))
                if (AdeskSyncService.linked(p) && p.getMsType() != null)
                    msr.moneyDoc(p.getMsType(), p.getMsKey()).ifPresent(d -> out.add(new Leg(d, p, x.date(), Math.abs(x.signedTiyin()))));
        return out;
    }

    /** MoySklad'da shu Adesk yozuviga bog'langan проведён hujjat bo'lsa — o'chirish taqiqlanadi (MoySklad asosiy manba). */
    private void guardNoLiveMs(String kind, long adeskId) {
        for (AdeskLink l : links.findByKindAndAdeskId(kind, adeskId)) {
            if (!AdeskSyncService.linked(l) || l.getMsType() == null) continue;
            boolean live = MONEY.equals(kind)
                    ? msr.moneyDoc(l.getMsType(), l.getMsKey()).map(d -> d.applicable() && d.sumTiyin() > 0).orElse(false)
                    : msr.goodsDoc(l.getMsType(), l.getMsKey()).map(d -> d.applicable() && d.sumTiyin() > 0).orElse(false);
            if (live) throw new IllegalArgumentException("MoySklad'da " + AdeskSyncService.ruName(l.getMsType()) + " " + nz(l.getName())
                    + " bor va проведён — Adesk yozuvi #" + adeskId + " o'chirilmaydi (MoySklad asosiy manba; resync ishlating)");
        }
    }

    /* ==================== yordamchilar ==================== */

    /** Sinxron davri va 🚫 uzilgan hisoblar: ulardan tashqaridagi hujjat Adesk'ka yuborilmaydi (keyingi to'liq sinxron o'chirardi). */
    private void inScope(LocalDate date, String accountKey, String number) {
        LocalDate from = cfg.start(), to = cfg.effectiveEnd();
        if (date.isBefore(from) || (to != null && date.isAfter(to)))
            throw new IllegalArgumentException("№" + number + " (" + date.format(DF) + ") sinxron davridan tashqarida (" + from.format(DF) + " – "
                    + (to == null ? "…" : to.format(DF)) + ") — Adesk'ka yuborilmaydi");
        if (accountKey != null && cfg.offAccounts().contains(accountKey))
            throw new IllegalArgumentException("№" + number + " hisobi 🚫 uzilgan (📒 Adesk → 🔗 Hisoblarni bog'lash) — Adesk'ka yuborilmaydi");
    }

    private void limit(int n) {
        if (n > MAX) throw new IllegalArgumentException("Bitta tuzatishda ko'pi bilan " + MAX + " ta yozuv (" + n + " ta berildi). Ko'p yozuvni "
                + "botda tozalang: 📒 Adesk → 🧹 Ortiqcha yozuvlar");
    }

    private List<Long> txIds(JsonNode t) {
        Set<Long> all = new LinkedHashSet<>(ids(t, "transactions"));
        for (Long id : new ArrayList<>(all)) ad.transaction(id).filter(AdTx::transfer).map(AdTx::pairedId).ifPresent(all::add);
        return new ArrayList<>(all);
    }

    private static List<Long> ids(JsonNode t, String field) {
        List<Long> out = new ArrayList<>();
        t.path(field).forEach(n -> out.add(n.asLong()));
        return out;
    }

    private static List<AdeskSyncService.DocRef> docRefs(JsonNode t) {
        List<AdeskSyncService.DocRef> out = new ArrayList<>();
        t.path("docs").forEach(n -> out.add(new AdeskSyncService.DocRef(n.path("entity").asText(), n.path("id").asText())));
        return out;
    }

    private String msMoment(LocalDate date) { return ms.toMoscow(date.atTime(LocalTime.NOON)).format(MS_TIME); }

    private McpFix load(String fixId) {
        McpFix f = fixes.findById(fixId).orElseThrow(() -> new IllegalArgumentException("Tuzatish #" + fixId + " topilmadi"));
        expire(f);
        return f;
    }

    private void expire(McpFix f) {
        if ((PREVIEW.equals(f.getStatus()) || PENDING.equals(f.getStatus())) && f.getExpiresAt().isBefore(Instant.now())) {
            f.setStatus(EXPIRED);
            f.setUpdatedAt(Instant.now());
            fixes.save(f);
        }
    }

    private JsonNode parse(String s) {
        try { return om.readTree(s == null ? "{}" : s); }
        catch (Exception e) { return om.createObjectNode(); }
    }

    private FixView view(McpFix f) {
        List<String> ch = f.getPreview() == null || f.getPreview().isBlank() ? List.of() : List.of(f.getPreview().split("\n"));
        return new FixView(f.getId(), f.getAction(), f.getStatus(), f.getPreview(), ch, f.getResult(), f.getExpiresAt());
    }

    private void edit(long chatId, int msgId, McpFix f, String line) {
        String l = line.length() > 600 ? line.substring(0, 599) + "…" : line;
        sender.edit(chatId, msgId, "🤖 <b>Adesk tuzatishi</b> · #" + f.getId() + "\n" + RULE + "\n" + tgPreview(f) + "\n\n" + esc(l), null);
    }

    /** Preview Telegram xabariga sig'madimi (to'liq ro'yxat fayl bilan yuboriladi). */
    private static boolean truncated(McpFix f) {
        int n = 0;
        for (String s : nz(f.getPreview()).split("\n")) { n += esc(s).length() + 1; if (n > TG_PREVIEW) return true; }
        return false;
    }

    static final int TG_PREVIEW = 2600;

    /** Telegram uchun preview (4096 belgi chegarasi): sig'maganida birinchi qatorlar va jami son. */
    private static String tgPreview(McpFix f) {
        String[] lines = nz(f.getPreview()).split("\n");
        StringBuilder sb = new StringBuilder();
        int shown = 0;
        for (String s : lines) {
            String e = esc(s);
            if (sb.length() + e.length() > TG_PREVIEW) break;
            sb.append(e).append("\n");
            shown++;
        }
        if (shown < lines.length) sb.append("… yana ").append(lines.length - shown).append(" ta qator — to'liq ro'yxat faylda\n");
        if (lines.length > 1) sb.append("Jami: ").append(lines.length).append(" ta o'zgarish");
        return sb.toString().trim();
    }

    private void notifyOthers(AppUser approver, String text) {
        if (!sw.on(NotifySwitches.ADESK_MCP)) return;
        for (AppUser a : users.findByRoleAndActiveTrue(Role.SUPERADMIN))
            if (a.getTelegramId() != null && !a.getId().equals(approver.getId())) sender.send(a.getTelegramId(), esc(text));
    }

    private static String newId() {
        String abc = "abcdefghijkmnpqrstuvwxyz23456789";
        StringBuilder s = new StringBuilder();
        for (int i = 0; i < 10; i++) s.append(abc.charAt(RND.nextInt(abc.length())));
        return s.toString();
    }

    private static String cut(String s) { s = nz(s).replaceAll("\\s+", " ").trim(); return s.length() > 80 ? s.substring(0, 79) + "…" : s; }

    private static String nz(String s) { return s == null ? "" : s; }
}
