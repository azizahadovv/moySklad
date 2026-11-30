package uz.kassa.service.adesk;

import com.fasterxml.jackson.databind.JsonNode;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import uz.kassa.bot.Sender;
import uz.kassa.domain.AppUser;
import uz.kassa.domain.Role;
import uz.kassa.repo.AppUserRepo;
import uz.kassa.service.NotifySwitches;
import uz.kassa.service.adesk.MsAuditReader.MsAuditEvent;
import uz.kassa.service.moysklad.MoySkladClient;

import java.time.format.DateTimeFormatter;
import java.util.*;

import static uz.kassa.bot.TextUtil.esc;

/**
 * B8 (E13), 2026-11-30 user: xodim xatolari — hujjatni kiritgan yoki o'zgartirgan xodimga va SuperAdmin'ga. Xodim: MoySklad
 * «Кто изменил» (audit'dagi oxirgi odam amali, bot API emas) → bot foydalanuvchisi (ms_uid); bo'lmasa «Владелец-сотрудник»
 * (ms_employee_id; Adesk'da kiritilgan hujjatda — yo'q, egasi bot tokeni xodimi); topilmasa yoki Telegram ulanmagan — SuperAdmin.
 * Kuniga bir marta (adesk.staffSent); ertasi kuni holat qayta hisoblanadi — tuzatilmagan xato yana yuboriladi.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class AdeskStaffNotifier {

    /** Bir kunda MoySklad'dan so'raladigan hujjatlar (audit + egasi) — rate darvozasi ostida, yurish band bo'lib turadi. */
    static final int MAX_LOOKUPS = 40;
    static final int SHOW_EMPLOYEE = 15, SHOW_ADMIN = 25;
    private static final Set<String> EVENTS = Set.of(StaffIssue.AD_IN_MS, StaffIssue.MS_CAT, StaffIssue.MS_ADJ);
    private static final DateTimeFormatter DM = DateTimeFormatter.ofPattern("dd.MM");

    private final AdeskConfig cfg;
    private final MsAuditReader audit;
    private final MoySkladClient ms;
    private final AppUserRepo users;
    private final Sender sender;
    private final NotifySwitches sw;

    /** true — ro'yxat ishlandi (yuborildi yoki bo'sh); false — bugun yuborilgan yoki 🔕 o'chiq (navbat saqlansin). */
    public boolean notify(List<StaffIssue> issues) {
        if (issues == null || issues.isEmpty()) return true;
        if (!sw.on(NotifySwitches.ADESK_XODIM)) return false;
        String today = cfg.today().toString();
        if (today.equals(cfg.get(AdeskConfig.STAFF_SENT).orElse(""))) return false;   // hisobot qayta yuborilsa — ikkinchi marta emas
        List<AppUser> admins = users.findByRoleAndActiveTrue(Role.SUPERADMIN);
        Set<Long> adminChats = new HashSet<>();
        for (AppUser a : admins) if (a.getTelegramId() != null) adminChats.add(a.getTelegramId());
        int[] budget = {MAX_LOOKUPS};
        // voqealar (MoySklad'da qaytarildi, statya o'zgardi, korrektirovka) — bir marta keladi: so'rov chegarasi birinchi ularga
        issues = new ArrayList<>(issues);
        issues.sort(Comparator.comparingInt(i -> EVENTS.contains(i.type()) ? 0 : 1));
        Map<String, Optional<AppUser>> cache = new HashMap<>();
        Map<Long, List<StaffIssue>> byChat = new LinkedHashMap<>();
        List<String> adminLines = new ArrayList<>();
        for (StaffIssue i : issues) {
            Optional<AppUser> u = i.msDoc() ? cache.computeIfAbsent(i.entity() + "/" + i.msId(), k -> who(i, budget)) : Optional.empty();
            String whom;
            if (u.isPresent() && u.get().getTelegramId() != null && sw.allow(NotifySwitches.ADESK_XODIM, u.get())) {
                if (!adminChats.contains(u.get().getTelegramId())) byChat.computeIfAbsent(u.get().getTelegramId(), k -> new ArrayList<>()).add(i);
                whom = "ходим: " + name(u.get());
            } else if (u.isPresent()) whom = "ходим: " + name(u.get()) + " (Telegram уланмаган)";
            else whom = i.msDoc() ? "ходим топилмади" : "Adesk томони";
            adminLines.add(line(i) + " · " + esc(whom));
        }
        byChat.forEach((chat, list) -> sender.send(chat, employeeText(list)));
        String text = adminText(adminLines);
        for (AppUser a : admins)
            if (a.getTelegramId() != null && sw.allow(NotifySwitches.ADESK_XODIM, a)) sender.send(a.getTelegramId(), text);
        cfg.set(AdeskConfig.STAFF_SENT, today);
        log.info("Adesk: xodim xatolari yuborildi — {} ta, {} xodim", issues.size(), byChat.size());
        return true;
    }

    /** Hujjat uchun mas'ul xodim (bir hujjat — bir so'rov birligi; chegaradan keyin — topilmadi). */
    Optional<AppUser> who(StaffIssue i, int[] budget) {
        if (budget[0] <= 0) return Optional.empty();
        budget[0]--;
        try {
            for (MsAuditEvent e : audit.history(i.entity(), i.msId())) {   // eng yangisi birinchi
                if (MsAuditReader.botSource(e) || e.user() == null || e.user().isBlank()) continue;
                Optional<AppUser> u = users.findFirstByMsUidAndActiveTrue(e.user().trim());
                if (u.isPresent()) return u;
                break;   // oxirgi odam botda yo'q — egasiga qaraladi
            }
        } catch (RuntimeException ex) {   // 403/401, tarmoq — xabar baribir SuperAdmin'ga ketadi
            log.debug("Adesk: {} {} audit o'qilmadi: {}", i.entity(), i.msId(), ex.toString());
        }
        if (i.adOrigin()) return Optional.empty();
        try {
            JsonNode doc = ms.fetchJson("entity/" + i.entity() + "/" + i.msId());
            if (doc != null && doc.has("owner")) {
                String emp = ms.idOf(doc.path("owner"));
                if (emp != null && !emp.isBlank()) return users.findFirstByMsEmployeeIdAndActiveTrue(emp);
            }
        } catch (RuntimeException ex) {
            log.debug("Adesk: {} {} egasi o'qilmadi: {}", i.entity(), i.msId(), ex.toString());
        }
        return Optional.empty();
    }

    private static String name(AppUser u) { return u.getFullName() == null || u.getFullName().isBlank() ? "#" + u.getId() : u.getFullName(); }

    /** «• №02296 · 28.09 · Расходный ордер — nima». */
    static String line(StaffIssue i) {
        StringBuilder sb = new StringBuilder("• ");
        sb.append(i.msDoc() ? "№" + esc(i.number()) : esc(i.number()));
        if (i.date() != null) sb.append(" · ").append(i.date().format(DM));
        if (i.msDoc()) sb.append(" · ").append(esc(AdeskSyncService.ruName(i.entity())));
        return sb.append(" — ").append(esc(i.what())).toString();
    }

    static String employeeText(List<StaffIssue> l) {
        StringBuilder sb = new StringBuilder("📒 <b>ТУЗАТИШ КЕРАК</b> · MoySklad ↔ Adesk\n\n");
        int n = 0;
        for (StaffIssue i : l) {
            if (++n > SHOW_EMPLOYEE) { sb.append("… яна ").append(l.size() - SHOW_EMPLOYEE).append(" та\n"); break; }
            sb.append(line(i)).append("\n   → ").append(esc(i.todo())).append("\n");
        }
        return sb.append("\n<i>Тузатилмаса эртага яна эслатилади.</i>").toString();
    }

    static String adminText(List<String> lines) {
        StringBuilder sb = new StringBuilder("📒 <b>ХОДИМ ХАТОЛАРИ</b> — ").append(lines.size()).append(" та\n\n");
        int n = 0;
        for (String s : lines) {
            if (++n > SHOW_ADMIN) { sb.append("… яна ").append(lines.size() - SHOW_ADMIN).append(" та\n"); break; }
            sb.append(s).append("\n");
        }
        return sb.append("\n<i>Ходим топилган бўлса — унга ҳам юборилди. Тузатилмаса эртага яна.</i>").toString();
    }
}
