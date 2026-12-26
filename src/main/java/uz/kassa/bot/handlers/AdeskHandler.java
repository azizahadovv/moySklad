package uz.kassa.bot.handlers;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.buttons.InlineKeyboardButton;
import uz.kassa.bot.Sender;
import uz.kassa.bot.Session;
import uz.kassa.domain.AdeskLink;
import uz.kassa.domain.AppUser;
import uz.kassa.domain.Role;
import uz.kassa.repo.AdeskLinkRepo;
import uz.kassa.service.AuditService;
import uz.kassa.service.adesk.AdeskAccountMapper;
import uz.kassa.service.adesk.AdeskConfig;
import uz.kassa.service.adesk.AdeskClient;
import uz.kassa.service.adesk.AdeskHttp;
import uz.kassa.service.adesk.AdeskMsReader;
import uz.kassa.service.adesk.AdeskOpeningService;
import uz.kassa.service.adesk.AdeskRunner;
import uz.kassa.service.adesk.AdeskSyncService;

import java.time.LocalDate;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.*;

import static uz.kassa.bot.Keyboards.*;
import static uz.kassa.bot.TextUtil.esc;
import static uz.kassa.bot.TextUtil.fmt;
import static uz.kassa.bot.TextUtil.fmtTiyin;

/**
 * 📒 Adesk ↔ MoySklad (docs/ADESK.md §8): SuperAdmin — ⚙️ Настройка → 🔗 MoySklad → 📒 Adesk.
 * Callback'lar a:ad*: ad — menyu, adg — yoqish/o'chirish, adv:KEY — qiymat kiritish, adr/adf — sinxron/to'liq,
 * adc — solishtirish, ade:N — xatolar, ado/ados:N — ombor firmasi, adrv/adrvy — Adesk→MoySklad, ads — to'xtatish.
 */
@Component
@RequiredArgsConstructor
public class AdeskHandler {

    public static final String LABEL = "📒 Adesk";
    private static final String BACK = "a:ad";
    private static final int PAGE = 10;
    private static final String RULE = "━━━━━━━━━━━━━━━━━━━━";
    private static final DateTimeFormatter DF = DateTimeFormatter.ofPattern("dd.MM.yyyy");

    private final Sender sender;
    private final AdeskConfig cfg;
    private final AdeskRunner runner;
    private final AdeskHttp http;
    private final AdeskMsReader msr;
    private final AdeskSyncService sync;
    private final AdeskLinkRepo repo;
    private final AuditService audit;
    private final AdeskAccountMapper mapper;
    private final uz.kassa.service.adesk.AdeskReverseService reverseSvc;
    private final uz.kassa.service.AppVersion appVersion;
    private final uz.kassa.service.adesk.AdeskFixService fixes;
    private final uz.kassa.mcp.McpOAuthService oauth;
    private final AdeskMcpPanel mcpPanel;
    private final uz.kassa.service.adesk.AdeskOpeningService opening;
    private final uz.kassa.service.adesk.AdeskCatTableService catTable;
    /** 💳 Eski qarzlar ekrani (konstruktorda emas — ekran testlari tegilmasin). */
    private AdeskDebtPanel debtPanel;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setDebtPanel(AdeskDebtPanel p) { this.debtPanel = p; }

    public boolean adminCallback(AppUser u, Session s, String cmd, String arg, long chatId, int msgId) {
        if (u.getRole() != Role.SUPERADMIN) { sender.send(chatId, "⚠️ Faqat SuperAdmin uchun."); return true; }
        switch (cmd) {
            case "ad" -> menu(s, chatId, msgId);
            case "adg" -> {
                if (!cfg.enabled() && !cfg.hasToken()) { sender.send(chatId, "❗️ Avval Adesk tokenini kiriting: 🔑 Token."); menu(s, chatId, msgId); return true; }
                cfg.setEnabled(!cfg.enabled());
                audit.log(u.getId(), "ADESK_" + (cfg.enabled() ? "YOQILDI" : "OCHIRILDI"), "settings", null, "");
                menu(s, chatId, msgId);
            }
            case "adv" -> askValue(s, arg, chatId, msgId);
            case "adr", "adf" -> {
                if (!cfg.hasToken()) { sender.send(chatId, "❗️ Adesk tokeni kiritilmagan."); return true; }
                boolean full = cmd.equals("adf");
                if (runner.requestRun(full, chatId)) {
                    audit.log(u.getId(), "ADESK_SINXRON", "settings", null, full ? "full" : "inc");
                    sender.send(chatId, "⏳ " + (full ? "To'liq sinxron" : "Sinxron") + " boshlandi. Tugagach natija shu yerga keladi."
                            + (repo.countByKindAndStatus(AdeskLink.CONTRACTOR, AdeskLink.OK) == 0
                            ? "\n<i>Birinchi yuklash uzoq davom etadi (kontragent va tovarlar minglab) — jarayonni 🔃 Yangilash bilan kuzating.</i>" : ""));
                } else sender.send(chatId, "⏳ Sinxron hozir ishlayapti — tugashini kuting.");
                menu(s, chatId, msgId);
            }
            case "adc" -> {
                if (!cfg.hasToken()) { sender.send(chatId, "❗️ Adesk tokeni kiritilmagan."); return true; }
                if (runner.requestCheck(chatId)) sender.send(chatId, "⏳ Solishtirilmoqda (1–3 daqiqa) — natija va Excel shu yerga keladi.");
                else sender.send(chatId, "⏳ Sinxron hozir ishlayapti — tugagach qayta bosing.");
            }
            case "adcl" -> {
                if (!cfg.hasToken()) { sender.send(chatId, "❗️ Adesk tokeni kiritilmagan."); return true; }
                if (runner.requestCleanupPlan(chatId, "a:adcy", BACK)) sender.send(chatId, "⏳ Ro'yxat tuzilmoqda (2–5 daqiqa). Adesk'da hali hech narsa o'zgarmaydi.");
                else sender.send(chatId, "⏳ Sinxron hozir ishlayapti — tugagach qayta bosing.");
            }
            case "adcy" -> {
                int n = idx(arg, Integer.MAX_VALUE);
                if (runner.requestCleanupRun(chatId, n)) {
                    audit.log(u.getId(), "ADESK_TOZALASH", "settings", null, "tasdiq=" + n);
                    sender.edit(chatId, msgId, "⏳ O'chirilmoqda: <b>" + n + "</b> ta yozuv. Tugagach natija shu yerga keladi, jarayon 📒 Adesk panelida ko'rinadi.");
                } else sender.send(chatId, "⏳ Sinxron hozir ishlayapti — tugagach ro'yxatni qayta oching.");
            }
            case "adfo" -> {
                cfg.setFenceOff(!cfg.fenceOff());
                audit.log(u.getId(), "ADESK_SOZLAMA", "settings", null, "fenceOff=" + cfg.fenceOff());
                menu(s, chatId, msgId);
            }
            case "ade" -> errors(arg, chatId, msgId);
            // 💳 Eski qarzlar: addb — ekran, addb:<amal>
            case "addb" -> {
                if (!cfg.hasToken()) { sender.send(chatId, "❗️ Adesk tokeni kiritilmagan."); return true; }
                if ("tot".equals(arg)) askValue(s, "dtot", chatId, msgId);
                else debtPanel.callback(u, arg, chatId, msgId);
            }
            // B4: «🧊 Muzlatish» — boshlang'ich qoldiq
            case "adz" -> freezeScreen(chatId, msgId);
            case "adzy" -> askValue(s, "ztot", chatId, msgId);   // avval MoySklad 01.09 «Начальный остаток» jami bilan tekshiruv
            // 2026-12-04: 🤖 avtomat 📝 — o'chiq → sinov → yoqiq → o'chiq
            case "adza" -> {
                String next = switch (cfg.autoAdj() == null ? "off" : cfg.autoAdj()) { case "off" -> "preview"; case "preview" -> "on"; default -> "off"; };
                cfg.setAutoAdj(next);
                audit.log(u.getId(), "ADESK_SOZLAMA", "settings", null, "autoAdj=" + next);
                freezeScreen(chatId, msgId);
            }
            // B5: «🏷 Statyalar jadvali» — adk:<sahifa>, adke:<msId>.<sahifa>[.<tanlov sahifasi>], adks:<msId>.<Adesk id>
            case "adk", "adke", "adks" -> {
                if (!cfg.hasToken()) { sender.send(chatId, "❗️ Avval Adesk tokenini kiriting: 🔑 Token."); return true; }
                try { catTableCallback(u, cmd, arg == null ? "" : arg, chatId, msgId); }
                catch (AdeskHttp.AdeskException e) { sender.send(chatId, "⚠️ Adesk statyalari o'qilmadi — " + esc(String.valueOf(e.getMessage()))); }
            }
            case "adzx" -> {
                opening.unfreeze();
                audit.log(u.getId(), "ADESK_MUZLATISH", "settings", null, "muzlatish bekor qilindi");
                sender.edit(chatId, msgId, "🔓 Muzlatish bekor qilindi — keyingi to'liq sinxron boshlang'ich qoldiqni avvalgidek qayta hisoblaydi.",
                        inline(List.of(irow(btn("⬅️ Orqaga", "a:adz")))));
            }
            // B2.7: ommaviy o'chirish tasdig'i (AdeskRunner.notifyMassDelete): arg «MONEY.30,COMMIT.25»
            case "addly" -> {
                StringBuilder what = new StringBuilder();
                for (String part : (arg == null ? "" : arg).split(",")) {
                    int dot = part.lastIndexOf('.');
                    if (dot <= 0) continue;
                    String kind = part.substring(0, dot);
                    if (!AdeskLink.MONEY.equals(kind) && !AdeskLink.COMMIT.equals(kind) && !uz.kassa.service.adesk.AdeskReverseService.MS_FIX.equals(kind)) continue;
                    int n = idx(part.substring(dot + 1), Integer.MAX_VALUE);
                    // «son|vaqt» — tasdiq 2 soat amal qiladi va birinchi to'liq sinxronda ishlatiladi/tozalanadi
                    cfg.set(uz.kassa.service.adesk.AdeskSyncService.MASS_OK + kind, n + "|" + System.currentTimeMillis());
                    what.append(what.length() == 0 ? "" : ", ").append(kind).append(' ').append(n);
                }
                if (what.length() == 0) { sender.send(chatId, "⚠️ Tasdiq eskirgan — keyingi xabarni kuting."); return true; }
                audit.log(u.getId(), "ADESK_OMMAVIY_OCHIRISH", "settings", null, what.toString());
                boolean started = runner.requestRun(true, chatId);
                sender.edit(chatId, msgId, "✅ Tasdiqlandi: " + esc(what.toString()) + ".\n"
                        + (started ? "⏳ To'liq sinxron boshlandi — natija shu yerga keladi." : "⏳ Sinxron hozir ishlayapti — keyingi to'liq sinxronda o'chiriladi."));
            }
            case "addln" -> sender.edit(chatId, msgId, uz.kassa.service.adesk.AdeskReverseService.MS_FIX.equals(arg)
                    ? "❌ Bekor qilindi — MoySklad'da hech narsa o'zgartirilmadi. Ro'yxat keyingi to'liq sinxronda yana yuboriladi."
                    : "❌ Bekor qilindi — Adesk'da hech narsa o'chirilmadi. Sababini ⚠️ Xatolar va 🧮 Solishtirish'da tekshiring.");
            // 🤖 MCP tuzatishi: ✅ Tasdiqlash / ❌ Bekor (AdeskFixService.requestApply yuborgan xabar)
            case "adqy", "adqn" -> fixes.onTelegram(arg, cmd.equals("adqy"), u, chatId, msgId);
            // 🤖 claude.ai ulanish so'rovi: ✅ Ruxsat / ❌ Rad (McpOAuthService.authorize yuborgan xabar)
            case "adqo", "adqx" -> oauth.onTelegram(arg, cmd.equals("adqo"), u, chatId);
            case "adq", "adqt", "adqk", "adqr", "adqw" -> mcpPanel.callback(u, cmd, arg, chatId, msgId);
            case "ado" -> orgList(chatId, msgId);
            case "ados" -> {
                List<AdeskMsReader.MsOrg> orgs = msr.orgs();
                int i = idx(arg, orgs.size());
                cfg.set(AdeskConfig.STOCK_ORG, orgs.get(i).id());
                audit.log(u.getId(), "ADESK_SOZLAMA", "settings", null, "stockOrg=" + orgs.get(i).name());
                menu(s, chatId, msgId);
            }
            case "adrv" -> {
                if (cfg.reverse()) {
                    cfg.setReverse(false);
                    reverseSvc.clearStaleErrors();
                    audit.log(u.getId(), "ADESK_SOZLAMA", "settings", null, "reverse=0");
                    menu(s, chatId, msgId);
                } else reverseConfirm(chatId, msgId);
            }
            case "adrvy" -> {
                cfg.setReverse(true);
                audit.log(u.getId(), "ADESK_SOZLAMA", "settings", null, "reverse=1");
                menu(s, chatId, msgId);
            }
            case "adtc" -> {
                if (cfg.trConvert()) {
                    cfg.setTrConvert(false);
                    audit.log(u.getId(), "ADESK_SOZLAMA", "settings", null, "trConvert=0");
                    menu(s, chatId, msgId);
                } else trConvertConfirm(chatId, msgId);
            }
            case "adtcy" -> {
                cfg.setTrConvert(true);
                audit.log(u.getId(), "ADESK_SOZLAMA", "settings", null, "trConvert=1");
                menu(s, chatId, msgId);
            }
            // B7: chakana savdo → Adesk majburiyatlari (o'chirilsa avval o'tganlari Adesk'da qoladi)
            // xaridor qaytarishi Adesk'da manfiy otgruzka (Выручка'dan ayiriladi): adrn — ekran, adrn:price|sum|off — rejim
            case "adrn" -> {
                String m = arg == null ? "" : arg.trim();
                if (List.of(AdeskConfig.RET_OFF, AdeskConfig.RET_PRICE, AdeskConfig.RET_SUM).contains(m)) {
                    cfg.setReturnsMode(m);
                    audit.log(u.getId(), "ADESK_SOZLAMA", "settings", null, "returnsNegative=" + m);
                }
                returnsScreen(chatId, msgId);
            }
            // 🧪 Bitta vozvratni sinash: adrx — so'nggi qaytarishlar, adrx:<msId> — variantlar ketma-ket (yurish navbatida)
            case "adrx" -> {
                if (!cfg.hasToken()) { sender.send(chatId, "❗️ Adesk tokeni kiritilmagan."); return true; }
                if (arg == null || arg.isBlank()) { returnPick(chatId, msgId); return true; }
                String id = arg.trim();
                boolean started = runner.requestJob("vozvrat sinovi", r -> {
                    String t;
                    try { t = sync.testReturnVariants(r, id); }
                    catch (IllegalArgumentException e) { t = "⚠️ " + esc(e.getMessage()); }
                    catch (Exception e) { t = "⚠️ Sinov bajarilmadi — " + esc(String.valueOf(e.getMessage())); }
                    sender.send(chatId, t);
                });
                if (!started) sender.send(chatId, "⏳ Sinxron yurmoqda — tugagach qayta bosing.");
                else audit.log(u.getId(), "ADESK_SOZLAMA", "settings", null, "vozvrat sinovi: " + id);
            }
            case "adrt" -> {
                cfg.setRetail(!cfg.retail());
                audit.log(u.getId(), "ADESK_SOZLAMA", "settings", null, "retail=" + (cfg.retail() ? 1 : 0));
                menu(s, chatId, msgId);
            }
            case "adm", "adme", "adms", "admr", "admc", "admy" -> {
                if (!cfg.hasToken()) { sender.send(chatId, "❗️ Avval Adesk tokenini kiriting: 🔑 Token."); return true; }
                try { mapCallback(u, s, cmd, arg, chatId, msgId); }
                catch (Exception e) { sender.send(chatId, "⚠️ Hisoblar o'qilmadi — " + esc(String.valueOf(e.getMessage()))); }
            }
            case "adt" -> {
                List<List<InlineKeyboardButton>> r2 = new ArrayList<>();
                r2.add(irow(btn("🔑 Token", "a:adv:tok"), btn("🏢 Ombor firmasi", "a:ado")));
                r2.add(irow(btn("📅 Davr boshi", "a:adv:start"), btn("📅 Davr oxiri", "a:adv:end")));
                r2.add(irow(btn("⏱ Oraliq", "a:adv:int"), btn("⚡ Adesk→MS", "a:adv:rint")));
                r2.add(irow(btn("🕘 Hisobot vaqti", "a:adv:time"), btn("📣 Hisobot chati", "a:adv:chat")));
                r2.add(irow(btn("🏷 Kirim statyasi", "a:adv:cin"), btn("🔗 Hisoblarni bog'lash", "a:adm:0")));
                r2.add(irow(btn("↩️ Adesk → MoySklad", "a:adrv"), btn("🔁 MS perevodlari", "a:adtc")));
                r2.add(irow(btn("🛡 Nusxa himoyasi", "a:adfo"), btn("🧊 Muzlatish", "a:adz")));
                r2.add(irow(btn("🏷 Statyalar jadvali", "a:adk:0"), btn("🛒 Chakana savdo", "a:adrt")));
                r2.add(irow(btn("↩️ Возврат → Выручка", "a:adrn:"), btn("🧪 Vozvrat sinovi", "a:adrx")));
                r2.add(irow(btn("💳 Eski qarzlar", "a:addb")));
                r2.add(irow(btn("⬅️ Orqaga", BACK)));
                sender.edit(chatId, msgId, "⚙️ <b>Adesk sozlamalari</b>\n\n"
                        + "⏱ Oraliq — MoySklad → Adesk sinxroni: har <b>" + cfg.intervalMin() + "</b> daqiqada\n"
                        + "⚡ Adesk→MS — Adesk'da kiritilganlarni MoySklad'ga yozish: har <b>" + cfg.reverseIntervalMin() + "</b> daqiqada"
                        + (cfg.reverse() ? "" : " (↩️ Adesk → MoySklad o'chiq — ishlamaydi)") + "\n"
                        + "🔁 MS perevodlari — MoySklad'da kiritilgan perevodlar Adesk'da bitta «Перевод»: "
                        + (cfg.trConvert() ? "<b>yoqiq</b>" : "o'chiq (ikki qator «Перемещение»)") + "\n"
                        + "🛡 Nusxa himoyasi — baza Adesk'dan orqada qolsa sinxron to'xtaydi: " + (cfg.fenceOff() ? "⚠️ <b>o'chiq</b>" : "<b>yoqiq</b>") + "\n"
                        + "🛒 Chakana savdo — Розничная продажа / возврат Adesk majburiyatlariga: " + (cfg.retail() ? "<b>yoqiq</b>" : "o'chiq") + "\n"
                        + "↩️ Возврат → Выручка — xaridor qaytarishi Adesk'da manfiy otgruzka: " + returnsLabel(cfg.returnsMode())
                        + "\n\nSozlamani tanlang:", inline(r2));
            }
            case "ads" -> {
                sender.send(chatId, runner.requestStop() ? "⏹ To'xtatish so'raldi — joriy qadam tugagach to'xtaydi. Bajarilgani saqlanadi."
                        : "ℹ️ Hozir hech narsa ishlamayapti.");
                menu(s, chatId, msgId);
            }
            default -> { return false; }
        }
        return true;
    }

    /* ==================== menyu ==================== */

    public void menu(Session s, long chatId, int msgId) {
        StringBuilder sb = new StringBuilder("📒 <b>Adesk ↔ MoySklad</b> · <i>" + esc(appVersion.text()) + "</i>\n\n");
        String guard = cfg.hostGuard();   // B2.1: ADESK_HOST — yagona ishlovchi nusxa
        if (guard != null) sb.append("🛑 <b>Bu nusxada Adesk o'chiq</b> — ").append(esc(guard)).append("\n\n");
        sb.append(cfg.enabled() ? "🟢 Yoqilgan — har " + cfg.intervalMin() + " daqiqada sinxron" : "⚪ O'chirilgan (avtomatik sinxron yurmaydi)").append("\n");
        String tok = cfg.token();
        sb.append("🔑 Token: ").append(tok.isBlank() ? "❗️ kiritilmagan" : "✅ <code>…" + esc(tok.substring(Math.max(0, tok.length() - 4))) + "</code>").append("\n");
        LocalDate end = cfg.end();
        sb.append("📅 Davr: <b>").append(cfg.start().format(DF)).append(" – ").append(end == null ? "bugungacha" : end.format(DF)).append("</b>\n");
        sb.append("🏢 Ombor firmasi (boshlang'ich zaxira): ").append(esc(stockOrgName())).append("\n");
        List<Long> chats = cfg.reportChats();
        sb.append("🕘 Kunlik solishtirish: <b>").append(cfg.reportTime()).append("</b> · ")
          .append(chats.isEmpty() ? "SuperAdmin va buxgalterlarga" : chats.size() + " ta chat + SuperAdmin/buxgalter").append("\n");
        sb.append("↩️ Adesk → MoySklad: ").append(cfg.reverse() ? "<b>yoqiq</b> (qo'lda kiritilgan operatsiyalar MoySklad'ga yoziladi)" : "o'chiq (faqat farq sifatida ko'rsatiladi)").append("\n");
        sb.append("🏷 Statyalar: kirim — «").append(esc(cfg.catIncome())).append("», o'tkazma — «").append(esc(cfg.catTransfer())).append("» · valyuta ").append(esc(cfg.currency())).append("\n");

        Map<String, long[]> cnt = counts();
        if (!cfg.accountsConfirmed())
            sb.append("\n🔗 <b>Hisoblar bog'lashi tasdiqlanmagan.</b> «🔗 Hisoblarni bog'lash» ni oching: Adesk'dagi hisoblaringiz "
                    + "MoySklad hisoblariga bog'lanadi, qolganlari yaratiladi. Adesk'da bog'lanmagan hisob bo'lsa, sinxron tasdiqgacha kutadi.\n");
        sb.append(RULE).append("\n<b>Bog'langan</b>: ")
          .append("hisob ").append(n(cnt, AdeskLink.ACCOUNT)).append(" · statya ").append(n(cnt, AdeskLink.CATEGORY))
          .append(" · kontragent ").append(fmt(n(cnt, AdeskLink.CONTRACTOR) + n(cnt, AdeskLink.EMPLOYEE) + n(cnt, AdeskLink.ORGC)))
          .append(" · tovar ").append(fmt(n(cnt, AdeskLink.PRODUCT)))
          .append(" · operatsiya ").append(fmt(n(cnt, AdeskLink.MONEY)))
          .append(" · otgruzka/priyomka ").append(fmt(n(cnt, AdeskLink.COMMIT))).append("\n");
        long errs = cnt.values().stream().mapToLong(v -> v[1]).sum();
        if (errs > 0) sb.append("⚠️ Xatolar: <b>").append(errs).append("</b> ta\n");

        // B1: Adesk MoySklad'dan o'qiydi — MoySklad sinxroni to'xtasa (28.11 dagi 401 kabi) shu yerda 🔴 ko'rinadi
        sb.append("🔗 MoySklad: ").append(uz.kassa.service.moysklad.MoySkladSyncService.lastOkLine(
                cfg.get(uz.kassa.service.moysklad.MoySkladSyncService.LAST_OK_KEY).orElse(""), java.time.LocalDateTime.now(cfg.zone()))).append("\n");
        cfg.get(uz.kassa.service.moysklad.MoySkladSyncService.FORBIDDEN_KEY)
                .ifPresent(f -> sb.append(uz.kassa.service.moysklad.MoySkladSyncService.forbiddenLine(f)).append("\n"));
        sb.append(fullSyncLine()).append("\n");   // B3
        String st = runner.status();
        sb.append(RULE).append("\n");
        if (st != null) sb.append(esc(st)).append("\n\n");
        cfg.get(AdeskConfig.LAST_RUN).ifPresent(x -> sb.append("<b>Oxirgi sinxron</b>\n").append(x).append("\n\n"));
        cfg.get(AdeskConfig.LAST_CHECK).ifPresent(x -> sb.append("<b>Oxirgi solishtirish</b>: ").append(esc(x)).append("\n"));

        List<List<InlineKeyboardButton>> rows = new ArrayList<>();
        rows.add(irow(btn(cfg.enabled() ? "⏸ O'chirish" : "▶️ Yoqish", "a:adg"), btn("🔁 To'liq sinxron", "a:adf")));
        rows.add(irow(btn("🧮 Solishtirish", "a:adc"), btn("⚠️ Xatolar", "a:ade:0")));
        rows.add(irow(btn("🧹 Ortiqcha yozuvlar", "a:adcl"), btn("🤖 MCP", "a:adq")));
        boolean needMap = !cfg.accountsConfirmed();
        if (needMap) rows.add(0, irow(btn("🔗 Hisoblarni bog'lash", "a:adm:0")));
        rows.add(irow(btn("⚙️ Sozlamalar", "a:adt"), btn(st != null ? "⏹ To'xtatish" : "🔃 Yangilash", st != null ? "a:ads" : "a:ad")));
        rows.add(irow(btn("⬅️ Orqaga", "a:p:set")));
        String text = sb.toString();
        if (text.length() > 4000) text = text.substring(0, 3990) + "…";
        if (msgId > 0) sender.edit(chatId, msgId, text, inline(rows));
        else sender.send(chatId, text, inline(rows));
    }

    private Map<String, long[]> counts() {
        Map<String, long[]> m = new HashMap<>();
        for (Object[] row : repo.countGrouped()) {
            long[] v = m.computeIfAbsent((String) row[0], k -> new long[2]);
            long c = ((Number) row[2]).longValue();
            if (AdeskLink.OK.equals(row[1])) v[0] += c;
            else if (AdeskLink.ERROR.equals(row[1])) v[1] += c;
        }
        return m;
    }

    private static long n(Map<String, long[]> m, String kind) { long[] v = m.get(kind); return v == null ? 0 : v[0]; }

    private String stockOrgName() {
        String id = cfg.stockOrg();
        if (id.isBlank()) return "standart (001 …)";
        return repo.findByKindAndMsKey(AdeskLink.ORG, id).map(AdeskLink::getName).orElse(id);
    }

    /* ==================== qiymatlar ==================== */

    private void askValue(Session s, String key, long chatId, int msgId) {
        String prompt = switch (key) {
            case "tok" -> "🔑 <b>Adesk API token</b>\nAdesk → Настройки → Профиль → «Токен API» dan nusxa oling.\n\nTokenni yuboring (yoki «-»):";
            case "start" -> "📅 Davr boshi — shu sanadan boshlab hujjatlar o'tkaziladi, hisoblarning boshlang'ich qoldig'i va ombor zaxirasi shu sanaga olinadi.\nHozir: "
                    + cfg.start().format(DF) + "\n\nSanani kiriting (dd.MM.yyyy):";
            case "end" -> "📅 Davr oxiri — shu sanagacha bo'lgan hujjatlar o'tkaziladi. Birinchi bosqich: 30.09.2026 (faqat sentabr).\n"
                    + "Doimiy sinxron uchun «0» yuboring (bugungacha).\nHozir: " + (cfg.end() == null ? "bugungacha" : cfg.end().format(DF)) + "\n\nSanani kiriting (dd.MM.yyyy):";
            case "time" -> "🕘 Kunlik to'liq sinxron va solishtirish vaqti (HH:mm).\nHozir: " + cfg.reportTime() + "\n\nVaqtni kiriting:";
            case "chat" -> "📣 Kunlik solishtirish yuboriladigan guruh/kanal chat ID'lari (vergul bilan, masalan -1001234567890).\n"
                    + "Bot o'sha chatda a'zo bo'lishi kerak. Faqat SuperAdmin/buxgalterlarga — «0».\nHozir: "
                    + (cfg.reportChats().isEmpty() ? "yo'q" : cfg.reportChats().toString()) + "\n\nChat ID'ni kiriting:";
            case "cin" -> "🏷 MoySklad kirim hujjatlarida statya yo'q — Adesk'da qaysi kirim statyasiga yozilsin?\nHozir: «"
                    + esc(cfg.catIncome()) + "»\n\nStatya nomini kiriting:";
            case "int" -> "⏱ Avtomatik sinxron oralig'i, daqiqa (2–240).\nHozir: " + cfg.intervalMin() + "\n\nDaqiqani kiriting:";
            case "rint" -> "⚡ Adesk'da kiritilgan kirim/chiqim/perevodlarni MoySklad'ga yozish oralig'i, daqiqa (1–60).\n"
                    + "Faqat ↩️ Adesk → MoySklad yoqiq bo'lsa ishlaydi.\nHozir: " + cfg.reverseIntervalMin() + "\n\nDaqiqani kiriting:";
            case "zop" -> "✏️ <b>Boshlang'ich qoldiq</b> — " + cfg.start().format(DF) + " boshidagi qiymat.\n"
                    + "Har qator: «raqam = summa» (raqam — 🧊 ro'yxatidagi). Masalan:\n<code>2 = 54 845 000</code>\n\nQatorlarni yuboring:";
            case "ztot" -> "🧾 <b>Muzlatishdan oldin tekshiruv</b>\nMoySklad → «Движение денежных средств» hisobotidagi " + cfg.start().format(DF)
                    + " «Начальный остаток» (jami) ni kiriting.\nBog'langan hisoblar jami (shu ekranda): <b>" + sum(rowsTotal()) + "</b>\n"
                    + "Teng bo'lsagina muzlatiladi.\n\nJamini kiriting:";
            case "dtot" -> "🧾 MoySklad → Деньги → Взаиморасчеты hisobotini " + cfg.start().format(DF) + " dan bugungacha oching.\n"
                    + "Pastdagi «Начальный остаток» jamini minusi bilan yuboring.\n\nJamini kiriting:";
            case "zadj" -> "📝 <b>Ma'lum korrektirovka</b> — o'sha sana va MoySklad raqami bilan yoziladi. Chiqim — minus bilan.\n"
                    + "Shakli: «raqam = sana № summa». Masalan:\n<code>2 = 31.10.2026 00009 -54 580 521</code>\n"
                    + "MoySklad'da summasi o'zgargan bo'lsa — yangi summa bilan qayta yuboring; o'chirilgan bo'lsa — summa <code>0</code>.\n"
                    + "Kech yuborsangiz ham bo'ladi: bot uni aniqlagan kuni bilan yozgan bo'lsa, o'zi shu sanaga ko'chiradi.\n\nYuboring:";
            default -> null;
        };
        if (prompt == null) { menu(s, chatId, msgId); return; }
        s.state = Session.State.ADM_AD_VAL;
        s.data.put("adKey", key);
        sender.edit(chatId, msgId, prompt, inline(List.of(irow(btn("❌ Bekor", key.startsWith("z") ? "a:adz" : key.equals("dtot") ? "a:addb" : BACK)))));
    }

    /** Matn emoji bilan boshlansa — bu menyu tugmasi bosilgani (qiymat emas). «-» va «-100…» chat ID'lari qiymat. */
    public static boolean isButton(String text) {
        String t = text == null ? "" : text.trim();
        return !t.isEmpty() && !Character.isLetterOrDigit(t.codePointAt(0)) && t.charAt(0) != '-' && t.charAt(0) != '+';
    }

    /** ADM_AD_VAL: sozlama qiymati. */
    public void onText(AppUser u, Session s, String text, long chatId) {
        String key = s.getStr("adKey");
        s.reset();
        String t = text.trim();
        if ("dtot".equals(key)) { debtPanel.onTotal(u, t, chatId); return; }   // 💳 ekrani
        if ("zop".equals(key) || "zadj".equals(key) || "ztot".equals(key)) { onFreezeText(u, key, t, chatId); return; }   // B4: 🧊 ekrani
        if (key == null || t.equals("-")) { sender.send(chatId, "❌ Bekor qilindi."); menu(s, chatId, 0); return; }
        try {
            switch (key) {
                case "tok" -> {
                    if (t.length() < 16 || t.contains(" ")) throw new IllegalArgumentException("tokenga o'xshamaydi");
                    String err = http.test(t);
                    if (err != null) { sender.send(chatId, "⚠️ Token tekshiruvdan o'tmadi — " + esc(err) + ". Saqlanmadi."); menu(s, chatId, 0); return; }
                    cfg.set(AdeskConfig.TOKEN, t);
                    audit.log(u.getId(), "ADESK_TOKEN", "settings", null, t.substring(0, 4) + "…");
                    sender.send(chatId, "✅ Token saqlandi va tekshirildi — Adesk javob berdi.");
                    menu(s, chatId, 0);
                    return;
                }
                case "start" -> {
                    LocalDate d = date(t);
                    cfg.set(AdeskConfig.START, d.toString());
                    sync.resetCursors();
                }
                case "end" -> {
                    if (t.equals("0")) cfg.set(AdeskConfig.END, "-");
                    else {
                        LocalDate d = date(t);
                        if (d.isBefore(cfg.start())) throw new IllegalArgumentException("davr boshidan oldin");
                        cfg.set(AdeskConfig.END, d.toString());
                    }
                    sync.resetCursors();
                }
                case "time" -> cfg.set(AdeskConfig.REPORT_TIME, LocalTime.parse(t.length() == 4 ? "0" + t : t).toString());
                case "chat" -> {
                    if (t.equals("0")) cfg.set(AdeskConfig.REPORT_CHATS, "");
                    else {
                        List<String> ids = new ArrayList<>();
                        for (String p : t.split("[,\\s]+")) if (!p.isBlank()) ids.add(String.valueOf(Long.parseLong(p.trim())));
                        cfg.set(AdeskConfig.REPORT_CHATS, String.join(",", ids));
                    }
                }
                case "cin" -> {
                    if (t.length() < 2 || t.length() > 100) throw new IllegalArgumentException("nom 2–100 belgi");
                    cfg.set(AdeskConfig.CAT_INCOME, t);
                    sync.resetCursors();
                }
                case "int" -> {
                    int v = Integer.parseInt(t.replaceAll("\\D", ""));
                    if (v < 2 || v > 240) throw new IllegalArgumentException("2–240");
                    cfg.set(AdeskConfig.INTERVAL, String.valueOf(v));
                }
                case "rint" -> {
                    int v = Integer.parseInt(t.replaceAll("\\D", ""));
                    if (v < 1 || v > 60) throw new IllegalArgumentException("1–60");
                    cfg.set(AdeskConfig.REVERSE_INTERVAL, String.valueOf(v));
                }
                default -> { menu(s, chatId, 0); return; }
            }
            audit.log(u.getId(), "ADESK_SOZLAMA", "settings", null, key + "=" + t);
            sender.send(chatId, "✅ Saqlandi." + (Set.of("start", "end", "cin").contains(key)
                    ? "\n<i>Keyingi sinxron hamma hujjatlarni yangi sozlama bo'yicha qayta solishtiradi — 🔁 To'liq sinxron bosing.</i>" : ""));
        } catch (Exception e) {
            sender.send(chatId, "⚠️ Qiymat noto'g'ri: " + esc(t) + (e.getMessage() == null ? "" : " — " + esc(e.getMessage())));
        }
        menu(s, chatId, 0);
    }

    private static LocalDate date(String t) {
        String x = t.trim();
        if (x.matches("\\d{2}\\.\\d{2}\\.\\d{4}")) return LocalDate.parse(x, DF);
        return LocalDate.parse(x);
    }

    /* ==================== xatolar ==================== */

    private void errors(String arg, long chatId, int msgId) {
        if (!cfg.reverse()) reverseSvc.clearStaleErrors();   // o'chiq yo'nalishning eski xatolari qayta yuborilmaydi — ko'rsatilmaydi
        List<AdeskLink> all = repo.findByStatusOrderByUpdatedAtDesc(AdeskLink.ERROR);
        int pages = Math.max(1, (all.size() + PAGE - 1) / PAGE);
        int p = Math.min(idx(arg, pages), pages - 1);
        StringBuilder sb = new StringBuilder("⚠️ <b>Adesk xatolari</b>" + (all.isEmpty() ? "" : " (" + (p + 1) + "/" + pages + ")") + "\n\n");
        if (p == 0 && all.size() > PAGE) {   // sabablar bo'yicha guruhlangan xulosa
            Map<String, Integer> by = new LinkedHashMap<>();
            for (AdeskLink l : all) by.merge(cut(String.valueOf(l.getError()).replaceAll("\\d{3,}", "N"), 70), 1, Integer::sum);
            by.entrySet().stream().sorted((a, b) -> b.getValue() - a.getValue()).limit(6)
              .forEach(e -> sb.append("▪️ <b>").append(e.getValue()).append("</b> ta — ").append(esc(e.getKey())).append("\n"));
            sb.append("\n");
        }
        if (all.isEmpty()) sb.append("Xatolar yo'q.");
        for (AdeskLink l : all.subList(p * PAGE, Math.min(all.size(), (p + 1) * PAGE))) {
            sb.append("• <b>").append(esc(kindTitle(l))).append("</b>");
            if (l.getName() != null) sb.append(" ").append(esc(l.getName()));
            if (l.getDocDate() != null) sb.append(" · ").append(l.getDocDate().format(DF));
            if (l.getSumTiyin() != null) sb.append(" · ").append(fmtTiyin(Math.abs(l.getSumTiyin())));
            sb.append("\n   — ").append(esc(cut(l.getError(), 160))).append("\n");
        }
        if (!all.isEmpty()) sb.append("\n<i>Sababni MoySklad'da tuzating va 🔁 To'liq sinxron bosing — xatoli yozuvlar qayta yuboriladi.</i>");
        List<List<InlineKeyboardButton>> rows = new ArrayList<>();
        List<InlineKeyboardButton> nav = new ArrayList<>();
        if (p > 0) nav.add(btn("⬅️ Oldingi", "a:ade:" + (p - 1)));
        if (p + 1 < pages) nav.add(btn("Keyingi ➡️", "a:ade:" + (p + 1)));
        if (!nav.isEmpty()) rows.add(nav);
        rows.add(irow(btn("⬅️ Orqaga", BACK)));
        if (msgId > 0) sender.edit(chatId, msgId, sb.toString(), inline(rows));
        else sender.send(chatId, sb.toString(), inline(rows));
    }

    private static String kindTitle(AdeskLink l) {
        if (l.getMsType() != null) return switch (l.getMsType()) {
            case "cashin" -> "Приходный ордер";
            case "cashout" -> "Расходный ордер";
            case "paymentin" -> "Входящий платёж";
            case "paymentout" -> "Исходящий платёж";
            case "demand" -> "Отгрузка";
            case "supply" -> "Приёмка";
            case "salesreturn" -> "Возврат покупателя";
            case "purchasereturn" -> "Возврат поставщику";
            case "retaildemand" -> "Розничная продажа";
            case "retailsalesreturn" -> "Розничный возврат";
            default -> l.getMsType();
        };
        return switch (l.getKind()) {
            case AdeskLink.ORG -> "Yuridik shaxs";
            case AdeskLink.ACCOUNT -> "Hisob";
            case AdeskLink.CATEGORY -> "Statya";
            case AdeskLink.CONTRACTOR, AdeskLink.EMPLOYEE, AdeskLink.ORGC -> "Kontragent";
            case AdeskLink.PRODUCT -> "Tovar";
            case AdeskLink.ADESK -> "Adesk → MoySklad";
            default -> l.getKind();
        };
    }

    /* ==================== ombor firmasi / teskari yo'nalish ==================== */

    private void orgList(long chatId, int msgId) {
        List<AdeskMsReader.MsOrg> orgs = msr.orgs();
        String cur = cfg.stockOrg();
        List<List<InlineKeyboardButton>> rows = new ArrayList<>();
        for (int i = 0; i < orgs.size(); i++)
            rows.add(irow(btn((orgs.get(i).id().equals(cur) ? "✅ " : "") + orgs.get(i).shortName(), "a:ados:" + i)));
        rows.add(irow(btn("⬅️ Orqaga", BACK)));
        sender.edit(chatId, msgId, "🏢 <b>Ombor firmasi</b>\n\nMoySklad'da zaxira tashkilotlarga bo'linmaydi, Adesk'da esa tovar partiyasi "
                + "yuridik shaxs balansida turadi. Davr boshidagi zaxira (boshlang'ich partiya) qaysi firma balansiga yozilsin?\n"
                + "<i>Faqat yangi yaratiladigan tovarlarga ta'sir qiladi.</i>\n\nFirmani tanlang:", inline(rows));
    }

    /* ==================== 🔗 hisoblarni bog'lash ==================== */

    private static final int MAP_PAGE = 8;

    private void mapCallback(AppUser u, Session s, String cmd, String arg, long chatId, int msgId) {
        switch (cmd) {
            case "adm" -> mapList(idx(arg, 1000), chatId, msgId);
            case "adme" -> mapEdit(idx(arg, 1000), chatId, msgId);
            case "adms" -> {
                String[] p = arg.split("\\.");
                AdeskAccountMapper.View v = mapper.view(false);
                int i = idx(p[0], v.rows().size());
                long id = p.length > 1 ? Long.parseLong(p[1]) : 0;
                mapper.set(v.rows().get(i).msKey(), id == 0 ? null : id);   // -1 — 🚫 uzilsin
                mapList(pageOf(mapper.view(false), i), chatId, msgId);
            }
            case "admr" -> { mapper.reset(); mapList(0, chatId, msgId); }
            case "admc" -> mapConfirm(chatId, msgId);
            case "admy" -> {
                AdeskAccountMapper.View v = mapper.view(false);
                int n = mapper.confirm();
                audit.log(u.getId(), "ADESK_HISOB_BOGLASH", "settings", null, "bog'landi=" + n + ", yangi=" + v.created() + ", uzildi=" + v.off());
                sender.send(chatId, "✅ Hisoblar bog'landi: <b>" + n + "</b> ta. Yangi yaratiladi: <b>" + v.created() + "</b> ta."
                        + (v.off() > 0 ? " 🚫 Uzildi: <b>" + v.off() + "</b> ta." : "") + "\n"
                        + "Endi 🔁 To'liq sinxron bosing — Adesk'ka ma'lumot o'tishi shu bilan boshlanadi.");
                menu(s, chatId, msgId);
            }
            default -> menu(s, chatId, msgId);
        }
    }

    /** Ko'rsatish tartibi: avval bog'langanlar, keyin yangilari (indekslar — view.rows() dagi asl o'rin). */
    private static List<Integer> order(AdeskAccountMapper.View v) {
        List<Integer> o = new ArrayList<>();
        for (int i = 0; i < v.rows().size(); i++) if (v.rows().get(i).adeskId() != null) o.add(i);
        for (int i = 0; i < v.rows().size(); i++) if (v.rows().get(i).adeskId() == null) o.add(i);
        return o;
    }

    private static int pageOf(AdeskAccountMapper.View v, int rowIdx) { return Math.max(0, order(v).indexOf(rowIdx)) / MAP_PAGE; }

    private void mapList(int page, long chatId, int msgId) {
        AdeskAccountMapper.View v = mapper.view(false);
        List<Integer> ord = order(v);
        int pages = Math.max(1, (ord.size() + MAP_PAGE - 1) / MAP_PAGE);
        int p = Math.min(Math.max(0, page), pages - 1);
        List<AdeskClient.AdAccount> free = v.unmapped();
        StringBuilder sb = new StringBuilder("🔗 <b>Hisoblarni bog'lash</b> (" + (p + 1) + "/" + pages + ")\n\n");
        sb.append("MoySklad: <b>").append(v.rows().size()).append("</b> hisob · Adesk: <b>").append(v.adesk().size()).append("</b> hisob\n");
        sb.append("✅ Bog'lanadi: <b>").append(v.mapped()).append("</b> · ➕ yangi yaratiladi: <b>").append(v.created()).append("</b>")
          .append(v.off() > 0 ? " · 🚫 uzilgan: <b>" + v.off() + "</b>" : "").append("\n");
        if (!free.isEmpty())
            sb.append("⚠️ Adesk'da bog'lanmay qoladi: ").append(free.size()).append(" ta — ")
              .append(esc(String.join(", ", free.stream().limit(8).map(AdeskClient.AdAccount::name).toList()))).append(free.size() > 8 ? " …" : "").append("\n");
        sb.append("\n<i>").append(v.suggested().isEmpty() ? "Sizning tanlovingiz ko'rsatilgan." : "Bot nomlar bo'yicha taklif qildi — tekshiring.")
          .append(" O'zgartirish uchun hisobni bosing. Tasdiqlangach birinchi sinxron bog'langan Adesk hisobini MoySklad nomiga o'zgartiradi va qoldig'ini ")
          .append(cfg.openingDate().format(DF)).append(" holatiga qo'yadi.</i>");
        List<List<InlineKeyboardButton>> rows = new ArrayList<>();
        for (int k = p * MAP_PAGE; k < Math.min(ord.size(), (p + 1) * MAP_PAGE); k++) {
            int i = ord.get(k);
            AdeskAccountMapper.Row r = v.rows().get(i);
            AdeskClient.AdAccount a = v.adesk(r.adeskId());
            String label = r.off() ? "🚫 " + cut(r.msName(), 30) + " · uzilgan" : a == null ? "➕ " + cut(r.msName(), 30) + " · yangi" : "✅ " + cut(r.msName(), 22) + " → " + cut(a.name(), 20);
            rows.add(irow(btn(label, "a:adme:" + i)));
        }
        List<InlineKeyboardButton> nav = new ArrayList<>();
        if (p > 0) nav.add(btn("⬅️ Oldingi", "a:adm:" + (p - 1)));
        if (p + 1 < pages) nav.add(btn("Keyingi ➡️", "a:adm:" + (p + 1)));
        if (!nav.isEmpty()) rows.add(nav);
        rows.add(irow(btn("🔄 Qayta taklif", "a:admr"), btn("✅ Tasdiqlash", "a:admc")));
        rows.add(irow(btn("⬅️ Orqaga", BACK)));
        if (msgId > 0) sender.edit(chatId, msgId, sb.toString(), inline(rows));
        else sender.send(chatId, sb.toString(), inline(rows));
    }

    private void mapEdit(int i, long chatId, int msgId) {
        AdeskAccountMapper.View v = mapper.view(false);
        if (i < 0 || i >= v.rows().size()) { mapList(0, chatId, msgId); return; }
        AdeskAccountMapper.Row r = v.rows().get(i);
        Map<Long, String> usedBy = new HashMap<>();
        for (AdeskAccountMapper.Row x : v.rows()) if (x.adeskId() != null && x != r) usedBy.put(x.adeskId(), x.msName());
        StringBuilder sb = new StringBuilder("🔗 <b>").append(esc(r.msName())).append("</b>\n")
                .append("MoySklad · ").append(esc(r.orgShort())).append(r.cash() ? " · naqd kassa" : "").append("\n\n")
                .append("Adesk'dagi qaysi hisobga bog'lansin? ↪️ — boshqa MoySklad hisobiga bog'langan, tanlasangiz u yerdan olinadi.\n")
                .append("🚫 Uzilsin — bu hisob Adesk'ka umuman o'tmaydi (bog'lanish uziladi, Adesk'dagi hisob o'zgarmaydi).\n\nHisobni tanlang:");
        List<List<InlineKeyboardButton>> rows = new ArrayList<>();
        rows.add(irow(btn((r.adeskId() == null && !r.off() ? "✅ " : "") + "➕ Yangi yaratilsin", "a:adms:" + i + ".0"),
                btn((r.off() ? "✅ " : "") + "🚫 Uzilsin", "a:adms:" + i + ".-1")));
        for (AdeskClient.AdAccount a : v.adesk()) {
            String mark = Objects.equals(r.adeskId(), a.id()) ? "✅ " : usedBy.containsKey(a.id()) ? "↪️ " : "";
            rows.add(irow(btn(mark + cut(a.name(), 34), "a:adms:" + i + "." + a.id())));
        }
        rows.add(irow(btn("⬅️ Ro'yxat", "a:adm:" + pageOf(v, i))));
        sender.edit(chatId, msgId, sb.toString(), inline(rows));
    }

    private void mapConfirm(long chatId, int msgId) {
        AdeskAccountMapper.View v = mapper.view(false);
        List<AdeskClient.AdAccount> free = v.unmapped();
        StringBuilder sb = new StringBuilder("🔗 <b>Bog'lashni tasdiqlash</b>\n\n");
        sb.append("✅ Bog'lanadi: <b>").append(v.mapped()).append("</b> ta — Adesk'dagi nomi MoySklad nomiga o'zgartiriladi\n");
        sb.append("➕ Yangi yaratiladi: <b>").append(v.created()).append("</b> ta\n");
        if (v.off() > 0) sb.append("🚫 Uzilgan: <b>").append(v.off()).append("</b> ta — Adesk'ka o'tmaydi\n");
        if (!free.isEmpty()) sb.append("⚠️ Adesk'da bog'lanmay qoladi: <b>").append(free.size()).append("</b> ta — ")
                .append(esc(String.join(", ", free.stream().map(AdeskClient.AdAccount::name).toList())))
                .append(". Ular o'zgarmaydi, solishtirishda «ортиқча» bo'lib ko'rinadi.\n");
        sb.append("\nBoshlang'ich qoldiqlar ").append(cfg.openingDate().format(DF)).append(" holatiga MoySklad'dan qo'yiladi.\n\nTasdiqlaysizmi?");
        sender.edit(chatId, msgId, sb.toString(), inline(List.of(irow(btn("✅ Ha, tasdiqlansin", "a:admy"), btn("❌ Yo'q", "a:adm:0")))));
    }

    private void reverseConfirm(long chatId, int msgId) {
        sender.edit(chatId, msgId, "↩️ <b>Adesk → MoySklad</b>\n\n"
                + "Yoqilsa, Adesk'da QO'LDA kiritilgan har bir kirim/chiqim MoySklad'ga hujjat bo'lib yoziladi:\n"
                + "• kassa hisobi — Приходный / Расходный ордер\n"
                + "• bank/karta hisobi — Входящий / Исходящий платёж\n"
                + "• kontragent va chiqim statyasi MoySklad'da bo'lmasa — shu nom bilan yaratiladi\n\n"
                + "⚠️ Bu hujjatlar bot kassa hisobiga ham tushadi (MoySklad — asosiy manba). O'zgartirish va o'chirish faqat MoySklad'da qilinadi.\n\n"
                + "Yoqilsinmi?", inline(List.of(irow(btn("✅ Ha, yoqilsin", "a:adrvy"), btn("❌ Yo'q", BACK)))));
    }

    private void trConvertConfirm(long chatId, int msgId) {
        sender.edit(chatId, msgId, "🔁 <b>MoySklad perevodlari → Adesk «Перевод между счетами»</b>\n\n"
                + "Yoqilsa, keyingi TO'LIQ sinxronda MoySklad'da kiritilgan har bir perevod (chiqim «Перемещение» + shu kungi kirim) "
                + "Adesk'da bitta perevod bo'ladi, bot avval yaratgan ikki «Перемещение» qatori o'rniga.\n\n"
                + "• MoySklad'da hech narsa o'zgarmaydi, o'chmaydi\n"
                + "• Adesk'da hisob qoldiqlari (har kun oxiri ham) o'zgarmaydi\n"
                + "• Adesk hisobotlarida bu summalar «Перемещение» statyasi qatorida emas, perevod sifatida ko'rinadi\n"
                + "• siz Adesk'da qo'lda kiritgan operatsiyalarga tegilmaydi\n"
                + "• perevod Adesk'da topilmasa — eski qatorlar o'chirilmaydi, ⚠️ Xatolar'ga yoziladi\n\n"
                + "O'chirilsa — yangi aylantirish to'xtaydi, aylantirilganlar joyida qoladi.\n\nYoqilsinmi?",
                inline(List.of(irow(btn("✅ Ha, yoqilsin", "a:adtcy"), btn("❌ Yo'q", BACK)))));
    }

    /* ==================== ↩️ Возврат → Выручка ==================== */

    private static String returnsLabel(String m) {
        return AdeskConfig.RET_PRICE.equals(m) ? "<b>narx manfiy</b>" : AdeskConfig.RET_SUM.equals(m) ? "<b>faqat summa</b>" : "o'chiq";
    }

    private void returnsScreen(long chatId, int msgId) {
        String m = cfg.returnsMode();
        List<List<InlineKeyboardButton>> kb = new ArrayList<>();
        kb.add(irow(btn((AdeskConfig.RET_PRICE.equals(m) ? "✅ " : "") + "Narx manfiy", "a:adrn:" + AdeskConfig.RET_PRICE),
                btn((AdeskConfig.RET_SUM.equals(m) ? "✅ " : "") + "Faqat summa", "a:adrn:" + AdeskConfig.RET_SUM)));
        kb.add(irow(btn((AdeskConfig.RET_OFF.equals(m) ? "✅ " : "") + "O'chiq", "a:adrn:" + AdeskConfig.RET_OFF), btn("🧪 Vozvrat sinovi", "a:adrx")));
        kb.add(irow(btn("⬅️ Orqaga", "a:adt")));
        sender.edit(chatId, msgId, "↩️ <b>Возврат → Выручка</b>\n\nXaridor qaytarishi Adesk'ka manfiy otgruzka bo'lib yoziladi — Выручка qaytarish "
                + "oyida kamayadi. Hozir: " + returnsLabel(m) + "\n\n<i>Avval «🧪 Vozvrat sinovi» bilan Adesk qaysi variantni qabul qilishini "
                + "tekshiring. Rejim tanlangach keyingi 🔁 To'liq sinxron barcha qaytarishlarni almashtiradi.</i>", inline(kb));
    }

    private void returnPick(long chatId, int msgId) {
        List<AdeskLink> rs = repo.findByKind(AdeskLink.COMMIT).stream()
                .filter(l -> AdeskSyncService.linked(l) && AdeskSyncService.customerReturn(l.getMsType()))
                .sorted(Comparator.comparing(AdeskLink::getDocDate, Comparator.nullsLast(Comparator.reverseOrder()))).limit(10).toList();
        List<List<InlineKeyboardButton>> kb = new ArrayList<>();
        for (AdeskLink l : rs)
            kb.add(irow(btn("№" + cut(l.getName(), 12) + (l.getDocDate() == null ? "" : " · " + l.getDocDate().format(DateTimeFormatter.ofPattern("dd.MM")))
                    + (l.getSumTiyin() == null ? "" : " · " + fmtTiyin(Math.abs(l.getSumTiyin()))), "a:adrx:" + l.getMsKey())));
        kb.add(irow(btn("⬅️ Orqaga", "a:adrn:")));
        sender.edit(chatId, msgId, rs.isEmpty() ? "🧪 Adesk'ka o'tgan xaridor qaytarishi topilmadi."
                : "🧪 <b>Vozvrat sinovi</b>\n\nBitta qaytarishni tanlang — variantlar ketma-ket sinaladi, sinov yozuvlari darhol o'chiriladi:", inline(kb));
    }

    /* ==================== B5: 🏷 Statyalar jadvali ==================== */

    private void catTableCallback(AppUser u, String cmd, String arg, long chatId, int msgId) {
        String[] p = arg.split("\\.");
        switch (cmd) {
            case "adk" -> catTableScreen(chatId, msgId, idx(p[0], Integer.MAX_VALUE), null);
            case "adke" -> catChoiceScreen(chatId, msgId, p[0], p.length > 1 ? idx(p[1], Integer.MAX_VALUE) : 0, p.length > 2 ? idx(p[2], Integer.MAX_VALUE) : 0);
            case "adks" -> {
                if (p.length < 2) { catTableScreen(chatId, msgId, 0, null); return; }
                long id;
                try { id = Long.parseLong(p[1]); } catch (NumberFormatException e) { catTableScreen(chatId, msgId, 0, null); return; }
                try {
                    uz.kassa.service.adesk.AdeskCatTableService.Row r = catTable.set(p[0], id);
                    audit.log(u.getId(), "ADESK_SOZLAMA", "settings", null, "statya: " + r.msName() + " → " + r.adeskName());
                    catTableScreen(chatId, msgId, pageOfRow(p[0]), "✅ Saqlandi: " + esc(r.msName()) + " → <b>" + esc(r.adeskName()) + "</b>");
                } catch (IllegalArgumentException e) {
                    catTableScreen(chatId, msgId, 0, "⚠️ Saqlanmadi — " + esc(e.getMessage()) + ". Ro'yxatni qayta oching.");
                }
            }
            default -> catTableScreen(chatId, msgId, 0, null);
        }
    }

    private int pageOfRow(String msId) {
        List<uz.kassa.service.adesk.AdeskCatTableService.Row> rows = catTable.rows();
        for (int i = 0; i < rows.size(); i++) if (rows.get(i).msId().equals(msId)) return i / PAGE;
        return 0;
    }

    private void catTableScreen(long chatId, int msgId, int page, String notice) {
        List<uz.kassa.service.adesk.AdeskCatTableService.Row> rows = catTable.rows();
        int pages = Math.max(1, (rows.size() + PAGE - 1) / PAGE);
        int p = Math.min(page, pages - 1);
        StringBuilder t = new StringBuilder();
        if (notice != null) t.append(notice).append("\n\n");
        t.append("🏷 <b>Statyalar jadvali</b>").append(pages > 1 ? " (" + (p + 1) + "/" + pages + ")" : "").append("\n\n")
                .append("<i>MoySklad statyasi → Adesk statyasi. Faqat yangi operatsiya yaratilganda ishlatiladi; mavjud operatsiyalar o'zgarmaydi.</i>\n")
                .append(RULE).append('\n');
        List<List<InlineKeyboardButton>> kb = new ArrayList<>();
        if (rows.isEmpty()) t.append("Jadval bo'sh — birinchi sinxrondan keyin MoySklad statyalari nom bo'yicha to'ladi.\n");
        List<InlineKeyboardButton> line = new ArrayList<>();
        for (int i = p * PAGE; i < Math.min(rows.size(), (p + 1) * PAGE); i++) {
            uz.kassa.service.adesk.AdeskCatTableService.Row r = rows.get(i);
            t.append(i + 1).append(". ").append(esc(r.msName())).append(" → ")
                    .append(r.adeskName() != null ? esc(r.adeskName()) : "⚠️ Adesk'da yo'q").append('\n');
            line.add(btn((i + 1) + ". " + cut(r.msName(), 14), "a:adke:" + r.msId() + "." + p));
            if (line.size() == 2) { kb.add(line); line = new ArrayList<>(); }
        }
        if (!line.isEmpty()) kb.add(line);
        List<InlineKeyboardButton> nav = new ArrayList<>();
        if (p > 0) nav.add(btn("⬅️ Oldingi", "a:adk:" + (p - 1)));
        if (p < pages - 1) nav.add(btn("Keyingi ➡️", "a:adk:" + (p + 1)));
        if (!nav.isEmpty()) kb.add(nav);
        kb.add(irow(btn("⬅️ Orqaga", "a:adt")));
        if (!rows.isEmpty()) t.append("\nO'zgartirish uchun statyani tanlang:");
        sender.edit(chatId, msgId, t.toString(), inline(kb));
    }

    private void catChoiceScreen(long chatId, int msgId, String msId, int back, int page) {
        uz.kassa.service.adesk.AdeskCatTableService.Row row = catTable.rows().stream().filter(r -> r.msId().equals(msId)).findFirst().orElse(null);
        if (row == null) { catTableScreen(chatId, msgId, back, "⚠️ Bu statya jadvalda topilmadi."); return; }
        List<AdeskClient.AdCategory> cats = catTable.choices();
        int pages = Math.max(1, (cats.size() + PAGE - 1) / PAGE);
        int p = Math.min(page, pages - 1);
        StringBuilder t = new StringBuilder("🏷 <b>").append(esc(row.msName())).append("</b>").append(pages > 1 ? " (" + (p + 1) + "/" + pages + ")" : "")
                .append("\n\nHozir: ").append(row.adeskName() != null ? "<b>" + esc(row.adeskName()) + "</b>" : "⚠️ Adesk'da yo'q")
                .append("\n\nAdesk statyasini tanlang:");
        List<List<InlineKeyboardButton>> kb = new ArrayList<>();
        for (AdeskClient.AdCategory c : cats.subList(p * PAGE, Math.min(cats.size(), (p + 1) * PAGE)))
            kb.add(irow(btn((Objects.equals(c.id(), row.adeskId()) ? "✅ " : "") + cut(c.name(), 30), "a:adks:" + msId + "." + c.id())));
        List<InlineKeyboardButton> nav = new ArrayList<>();
        if (p > 0) nav.add(btn("⬅️ Oldingi", "a:adke:" + msId + "." + back + "." + (p - 1)));
        if (p < pages - 1) nav.add(btn("Keyingi ➡️", "a:adke:" + msId + "." + back + "." + (p + 1)));
        if (!nav.isEmpty()) kb.add(nav);
        kb.add(irow(btn("⬅️ Ro'yxat", "a:adk:" + back)));
        sender.edit(chatId, msgId, t.toString(), inline(kb));
    }

    /* ==================== B4: 🧊 Muzlatish ==================== */

    /** Qiymat (✏️) yoki ma'lum korrektirovka (📝) matni — qoralamaga; xato — sababi bilan; keyin ekran qayta. */
    private void onFreezeText(AppUser u, String key, String t, long chatId) {
        if (t.equals("-")) { sender.send(chatId, "❌ Bekor qilindi."); freezeScreen(chatId, 0); return; }
        try {
            if (key.equals("ztot")) {   // 2026-11-29: MoySklad 01.09 «Начальный остаток» jami bilan teng bo'lsagina muzlatiladi
                AdeskOpeningService.TotalCheck c = opening.checkTotal(AdeskOpeningService.parseSum(t));
                if (!c.ok()) {
                    audit.log(u.getId(), "ADESK_MUZLATISH", "settings", null, "rad: jami " + c.sum() + " ≠ MoySklad " + c.expected());
                    sender.send(chatId, "⚠️ <b>Muzlatilmadi</b> — hisoblar jami <b>" + sum(c.sum()) + "</b>, MoySklad <b>" + sum(c.expected())
                            + "</b>, farq <b>" + sum(c.diff()) + "</b>" + (c.unknown() > 0 ? ", " + c.unknown() + " ta hisobning qiymati noma'lum" : "")
                            + ".\nQaysi hisob farq qilayotganini MoySklad hisobotidan toping va «✏️ Qiymatlar» bilan tuzating.");
                    freezeScreen(chatId, 0);
                    return;
                }
                int n = opening.freeze();
                audit.log(u.getId(), "ADESK_MUZLATISH", "settings", null, "muzlatildi: " + n + " ta hisob, jami " + c.sum());
                sender.send(chatId, "✅ <b>Muzlatildi</b> — " + n + " ta hisob, jami <b>" + sum(c.sum()) + "</b> (MoySklad bilan teng).\n\n"
                        + "Keyingi to'liq sinxron Adesk'dagi boshlang'ich qoldiqlarni shu qiymatlarga tenglaydi va MoySklad qoldig'idagi farqni «"
                        + esc(cfg.catAdjust()) + "» operatsiyasi bilan yozadi.",
                        inline(List.of(irow(btn("🔁 To'liq sinxron", "a:adf")), irow(btn("⬅️ Orqaga", "a:adz")))));
                return;
            }
            if (key.equals("zop")) {
                Map<String, Long> m = opening.parseOpenings(t, opening.rows());
                opening.saveDraft(m);
                audit.log(u.getId(), "ADESK_MUZLATISH", "settings", null, "qoralama: " + m.size() + " ta hisob");
                sender.send(chatId, "✅ Qoralamaga yozildi: " + m.size() + " ta hisob. Tekshirib, «✅ Ha, muzlatilsin» bosing.");
            } else {
                AdeskOpeningService.KnownAdj k = opening.parseAdjustment(t, opening.rows());
                opening.addKnown(k);
                audit.log(u.getId(), "ADESK_MUZLATISH", "settings", null, "korrektirovka: " + k.accountKey() + " " + k.date() + " №" + k.number() + " " + k.signedTiyin());
                sender.send(chatId, k.signedTiyin() == 0
                        ? "✅ Korrektirovka ro'yxatdan olib tashlandi — keyingi to'liq sinxron Adesk'dagi yozuvni ham o'chiradi (MoySklad qoldig'i tasdiqlasa)."
                        : "✅ Korrektirovka yozib qo'yildi — muzlatilgandan keyingi to'liq sinxron uni shu sana va raqam bilan Adesk'ka yozadi "
                        + "(yozilgan bo'lsa — yangilaydi).");
            }
        } catch (IllegalArgumentException e) {
            sender.send(chatId, "⚠️ " + esc(String.valueOf(e.getMessage())) + ". Qaytadan yuboring yoki «-».");
        }
        freezeScreen(chatId, 0);
    }

    /** Ro'yxat: har bog'langan hisob — hozirgi qiymat (→ kiritilgani), ma'lum korrektirovkalar, muzlatish/bekor qilish tugmalari. */
    private void freezeScreen(long chatId, int msgId) {
        boolean frozen = cfg.openingFrozen();
        List<AdeskOpeningService.Row> rows = opening.rows();
        Map<String, String> names = new HashMap<>();
        StringBuilder sb = new StringBuilder("🧊 <b>Boshlang'ich qoldiq — ").append(cfg.start().format(DF)).append(" boshi</b>\n\n");
        sb.append(frozen ? "Holat: 🟢 <b>muzlatilgan</b> — MoySklad korrektirovkalari «" + esc(cfg.catAdjust()) + "» bo'lib yoziladi\n"
                : "Holat: ⚪ muzlatilmagan — har to'liq sinxronda qayta hisoblanadi, korrektirovka boshlang'ich qoldiqqa singib ketadi\n");
        sb.append("\n");
        int shown = 0;
        for (AdeskOpeningService.Row r : rows) {
            names.put(r.accountKey(), r.name());
            if (sb.length() > 3300) continue;
            sb.append(r.no()).append(". ").append(esc(r.name())).append(" — ").append(r.current() == null ? "—" : sum(r.current()));
            if (r.draft() != null && !r.draft().equals(r.current())) sb.append(" → <b>").append(sum(r.draft())).append("</b>");
            sb.append("\n");
            shown++;
        }
        if (shown < rows.size()) sb.append("… yana ").append(rows.size() - shown).append(" ta\n");
        List<AdeskOpeningService.KnownAdj> known = opening.known();
        if (!known.isEmpty()) {
            sb.append(RULE).append("\n<b>Ma'lum korrektirovkalar</b>\n");
            for (AdeskOpeningService.KnownAdj k : known)
                sb.append("• ").append(esc(names.getOrDefault(k.accountKey(), k.accountKey()))).append(" · ").append(k.date().format(DF))
                  .append(" №").append(esc(k.number())).append(" · ").append(sum(k.signedTiyin())).append("\n");
        }
        String auto = cfg.autoAdj() == null ? "off" : cfg.autoAdj();
        if (frozen) sb.append(RULE).append("\n🤖 <b>Avto korrektirovka: ").append(autoLabel(auto)).append("</b>\n<i>").append(switch (auto) {
            case "on" -> "Yangi korrektirovkaning sanasi va raqamini bot MoySklad'dan o'zi oladi va 📝 ro'yxatiga yozadi.";
            case "preview" -> "Bot faqat nima qilishini yozib boradi, hech narsani o'zgartirmaydi.";
            default -> "Korrektirovka bot aniqlagan kun bilan yoziladi; sanasini 📝 orqali o'zingiz kiritasiz.";
        }).append("</i>\n");
        sb.append("\n<i>MoySklad «Движение денежных средств» hisobotidagi ").append(cfg.start().format(DF))
          .append(" «Начальный остаток» bilan solishtiring.</i>\nAmalni tanlang:");
        List<List<InlineKeyboardButton>> kb = new ArrayList<>();
        kb.add(irow(btn("✏️ Qiymatlar", "a:adv:zop"), btn("📝 Korrektirovka", "a:adv:zadj")));
        if (frozen) kb.add(irow(btn("🤖 Avto: " + autoLabel(auto), "a:adza")));
        boolean draft = rows.stream().anyMatch(r -> r.draft() != null);   // muzlatilgan holatda ham yangi qiymatni qo'llash mumkin
        if (!frozen) kb.add(irow(btn("✅ Ha, muzlatilsin", "a:adzy")));
        else if (draft) kb.add(irow(btn("✅ Ha, qo'llansin", "a:adzy"), btn("🔓 Bekor qilish", "a:adzx")));
        else kb.add(irow(btn("🔓 Bekor qilish", "a:adzx")));
        kb.add(irow(btn("⬅️ Orqaga", "a:adt")));
        if (msgId > 0) sender.edit(chatId, msgId, sb.toString(), inline(kb));
        else sender.send(chatId, sb.toString(), inline(kb));
    }

    private static String autoLabel(String mode) {
        return switch (mode) { case "on" -> "yoqiq"; case "preview" -> "sinov"; default -> "o'chiq"; };
    }

    /** 🧊 ro'yxatidagi qiymatlar jami (noma'lumlarsiz). */
    private long rowsTotal() {
        long s = 0;
        for (AdeskOpeningService.Row r : opening.rows()) if (r.value() != null) s += r.value();
        return s;
    }

    /** «54 845 000», manfiy — «−54 580 521». */
    private static String sum(long tiyin) { return (tiyin < 0 ? "−" : "") + fmtTiyin(Math.abs(tiyin)); }

    /** B3: «🟢 Oxirgi to'liq sinxron: 29.11 21:04»; 24 soatdan eski / hali yo'q — 🔴 (bot yonganda o'zi to'liq sinxron qiladi). */
    private String fullSyncLine() {
        String v = cfg.get(AdeskConfig.LAST_FULL_OK).orElse("");
        java.time.LocalDateTime at;
        try { at = java.time.LocalDateTime.parse(v.trim()); }
        catch (Exception e) { return "🔴 Oxirgi muvaffaqiyatli to'liq sinxron: hali yo'q"; }
        boolean stale = java.time.Duration.between(at, java.time.LocalDateTime.now(cfg.zone())).toHours() >= 24;
        String state = cfg.get(AdeskConfig.RUN_STATE).orElse("");
        return (stale ? "🔴" : "🟢") + " Oxirgi muvaffaqiyatli to'liq sinxron: " + at.format(java.time.format.DateTimeFormatter.ofPattern("dd.MM HH:mm"))
                + (state.startsWith("FAILED") ? " · oxirgi yurish xato bilan tugagan" : "");
    }

    private static int idx(String arg, int size) {
        try { int i = Integer.parseInt(arg); return i < 0 || i >= size ? 0 : i; } catch (Exception e) { return 0; }
    }

    private static String cut(String s, int max) { return s == null ? "" : s.length() <= max ? s : s.substring(0, max) + "…"; }
}
