package uz.kassa.bot.handlers;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.buttons.InlineKeyboardButton;
import uz.kassa.bot.Sender;
import uz.kassa.domain.AppUser;
import uz.kassa.domain.McpFix;
import uz.kassa.domain.McpToken;
import uz.kassa.mcp.McpTokenService;
import uz.kassa.service.AuditService;
import uz.kassa.service.adesk.AdeskConfig;
import uz.kassa.service.adesk.AdeskFixService;
import uz.kassa.webapp.WebUrlService;

import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;

import static uz.kassa.bot.Keyboards.*;
import static uz.kassa.bot.TextUtil.esc;

/**
 * 📒 Adesk → 🤖 MCP paneli (spec §9): yoqish/o'chirish, manzil, Claude Code uchun kalit (bir marta ko'rsatiladi),
 * ulangan Claude'lar va bekor qilish, oxirgi tuzatishlar. Callback'lar: adq — menyu, adqt — yoqish/o'chirish,
 * adqk — yangi kalit, adqr:ID — kalitni bekor qilish. SuperAdmin tekshiruvi — AdeskHandler'da.
 */
@Component
@RequiredArgsConstructor
public class AdeskMcpPanel {

    private static final DateTimeFormatter DT = DateTimeFormatter.ofPattern("dd.MM HH:mm").withZone(ZoneId.of("Asia/Tashkent"));

    private final Sender sender;
    private final AdeskConfig cfg;
    private final McpTokenService tokens;
    private final AdeskFixService fixes;
    private final WebUrlService web;
    private final AuditService audit;
    /** MCP egasi (mcp.owner) — ulanish so'rovi va tasdiq faqat unda. */
    private final uz.kassa.mcp.McpOAuthService oauth;
    private final uz.kassa.repo.AppUserRepo users;

    /** true — buyruq shu panelniki. */
    public boolean callback(AppUser u, String cmd, String arg, long chatId, int msgId) {
        switch (cmd) {
            case "adq" -> menu(chatId, msgId);
            case "adqt" -> {
                boolean on = !cfg.mcpEnabled();
                cfg.setMcpEnabled(on);
                audit.log(u.getId(), "ADESK_SOZLAMA", "settings", null, "mcp=" + (on ? "1" : "0"));
                menu(chatId, msgId);
            }
            case "adqk" -> {
                if (base().isEmpty()) { sender.send(chatId, "⚠️ Avval manzilni kiriting: /weburl https://kassa.nsb.uz"); return true; }
                String key = tokens.issueKey(u.getId(), "Claude Code · " + u.getFullName());
                audit.log(u.getId(), "ADESK_MCP_KALIT", "mcp_token", null, "Claude Code uchun yangi kalit");
                sender.send(chatId, "🔑 <b>Yangi MCP kaliti</b> (faqat hozir ko'rinadi, 90 kun amal qiladi)\n\n"
                        + "Kompyuterda terminalga shu buyruqni kiriting:\n<code>claude mcp add --transport http adesk " + esc(base())
                        + "/mcp --header \"Authorization: Bearer " + esc(key) + "\"</code>\n\n"
                        + "Kalitni hech kimga bermang. Yo'qolsa — 🚫 bilan bekor qilib, yangisini oling.");
            }
            // 👤 MCP egasi: adqw — ro'yxat, adqw:ID — tanlash (faqat amaldagi ega)
            case "adqw" -> {
                java.util.Optional<AppUser> own = oauth.owner();
                if (own.isEmpty() || !own.get().getId().equals(u.getId())) {
                    sender.send(chatId, "⚠️ MCP egasini faqat amaldagi ega almashtiradi" + own.map(x -> " (" + esc(x.getFullName()) + ")").orElse("") + ".");
                    return true;
                }
                if (arg == null || arg.isBlank()) { ownerScreen(chatId, msgId, own.get()); return true; }
                try {
                    long id = Long.parseLong(arg.trim());
                    AppUser to = users.findById(id).filter(x -> x.isActive() && x.getRole() == uz.kassa.domain.Role.SUPERADMIN).orElse(null);
                    if (to == null) { sender.send(chatId, "⚠️ Faqat faol SuperAdmin MCP egasi bo'la oladi."); return true; }
                    cfg.setMcpOwner(id);
                    audit.log(u.getId(), "ADESK_SOZLAMA", "settings", null, "mcp.owner=" + id + " (" + to.getFullName() + ")");
                } catch (NumberFormatException ignored) { }
                menu(chatId, msgId);
            }
            case "adqr" -> {
                try {
                    long id = Long.parseLong(arg);
                    tokens.revoke(id);
                    audit.log(u.getId(), "ADESK_MCP_BEKOR", "mcp_token", null, "kalit #" + id + " bekor qilindi");
                } catch (NumberFormatException ignored) { }
                menu(chatId, msgId);
            }
            default -> { return false; }
        }
        return true;
    }

    private void menu(long chatId, int msgId) {
        StringBuilder sb = new StringBuilder("🤖 <b>Adesk MCP</b> — Claude orqali farqlarni topish va tuzatish\n\n");
        sb.append(cfg.mcpEnabled() ? "🟢 Yoqilgan" : "⚪ O'chirilgan (Claude ulana olmaydi)").append("\n");
        if (base().isEmpty()) sb.append("⚠️ Manzil kiritilmagan. Avval: /weburl https://kassa.nsb.uz\n");
        else sb.append("🌐 Manzil: <code>").append(esc(base())).append("/mcp</code>\n");
        sb.append("Har bir tuzatish Telegram'da ✅ bilan tasdiqlanadi.\n");
        sb.append("👤 Egasi: ").append(oauth.owner().map(x -> "<b>" + esc(x.getFullName()) + "</b>").orElse("—"))
          .append(" — ulanish so'rovi faqat unga keladi\n");

        List<List<InlineKeyboardButton>> rows = new ArrayList<>();
        rows.add(irow(btn(cfg.mcpEnabled() ? "⏸ O'chirish" : "▶️ Yoqish", "a:adqt"), btn("🔑 Yangi kalit", "a:adqk")));
        List<McpToken> act = tokens.active();
        sb.append("\n<b>Ulangan Claude'lar</b>: ").append(act.isEmpty() ? "yo'q" : act.size() + " ta").append("\n");
        for (McpToken t : act) {
            String name = (McpToken.OAUTH.equals(t.getKind()) ? "Claude ilovasi" : "Claude Code") + (t.getName() == null ? "" : " · " + t.getName());
            sb.append("• #").append(t.getId()).append(" ").append(esc(name)).append(" · oxirgi: ")
              .append(t.getLastUsedAt() == null ? "ishlatilmagan" : DT.format(t.getLastUsedAt())).append("\n");
            rows.add(irow(btn("🚫 #" + t.getId() + " bekor qilish", "a:adqr:" + t.getId())));
        }
        List<McpFix> last = fixes.recent();
        if (!last.isEmpty()) {
            sb.append("\n<b>Oxirgi tuzatishlar</b>\n");
            for (McpFix f : last) {
                String icon = McpFix.APPLIED.equals(f.getStatus()) ? "✅" : McpFix.REJECTED.equals(f.getStatus()) ? "❌" : "⚠️";
                String res = f.getResult() == null ? f.getAction() : f.getResult();
                sb.append(icon).append(" ").append(DT.format(f.getUpdatedAt())).append(" · ")
                  .append(esc(res.length() > 90 ? res.substring(0, 89) + "…" : res)).append("\n");
            }
        }
        rows.add(irow(btn("👤 Egasini almashtirish", "a:adqw")));
        rows.add(irow(btn("🔃 Yangilash", "a:adq"), btn("⬅️ Orqaga", "a:ad")));
        String text = sb.toString();
        if (text.length() > 4000) text = text.substring(0, 3990) + "…";
        if (msgId > 0) sender.edit(chatId, msgId, text, inline(rows));
        else sender.send(chatId, text, inline(rows));
    }

    private void ownerScreen(long chatId, int msgId, AppUser own) {
        List<List<InlineKeyboardButton>> rows = new ArrayList<>();
        for (AppUser a : users.findByRoleAndActiveTrue(uz.kassa.domain.Role.SUPERADMIN))
            rows.add(irow(btn((a.getId().equals(own.getId()) ? "✅ " : "") + a.getFullName(), "a:adqw:" + a.getId())));
        rows.add(irow(btn("⬅️ Orqaga", "a:adq")));
        sender.edit(chatId, msgId, "👤 <b>MCP egasi</b>\n\nHozir: <b>" + esc(own.getFullName()) + "</b>\n"
                + "Claude ulanish so'rovi faqat egaga keladi va faqat u ruxsat beradi.\n\nYangi egani tanlang:", inline(rows));
    }

    private String base() {
        String u = web.url();
        return u == null ? "" : u.trim().replaceAll("/+$", "");
    }
}
