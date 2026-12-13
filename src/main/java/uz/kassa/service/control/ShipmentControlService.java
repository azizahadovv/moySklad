package uz.kassa.service.control;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.InlineKeyboardMarkup;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.buttons.InlineKeyboardButton;
import uz.kassa.bot.ReportDispatcher;
import uz.kassa.bot.TableImage;
import uz.kassa.domain.AppUser;
import uz.kassa.domain.Reminder;
import uz.kassa.domain.Role;
import uz.kassa.domain.Shipment;
import uz.kassa.repo.AppUserRepo;
import uz.kassa.repo.ReminderRepo;
import uz.kassa.repo.ShipmentRepo;
import uz.kassa.service.AuditService;
import uz.kassa.service.moysklad.MoySkladClient;
import uz.kassa.service.moysklad.MoySkladClient.MsDemand;
import java.awt.Color;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.*;
import static uz.kassa.bot.Keyboards.*;
import static uz.kassa.bot.TextUtil.capCaption;
import static uz.kassa.bot.TextUtil.esc;
import static uz.kassa.bot.TextUtil.fmt;

/**
 * B-modul: otgruzka to'lov nazorati (docs/KONTRAGENT-NAZORAT.md §3).
 *   T1 to'liq to'langan — jim; T2 kutish oynasi (created + grace_min);
 *   T3 tekshiruv: payedSum → balans → QARZ + xabar; T4 «Карз» statusi — darhol;
 *   T6 har check_min daqiqada balans; T7 kunlik jamlama; T8 qo'lda yopish; T9 bekor; T10 eski qarzlar.
 * Bot MoySklad'ga HECH NARSA YOZMAYDI.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class ShipmentControlService {

    static final DateTimeFormatter DF = DateTimeFormatter.ofPattern("dd.MM.yyyy");
    static final DateTimeFormatter DTF = DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm");
    /** Fayl nomlari uchun (Excel/PNG) — ':' kabi belgilarsiz. */
    static final DateTimeFormatter FDF = DateTimeFormatter.ofPattern("yyyyMMdd-HHmm");
    /** Q3: balans chegarasi 0 ga tushirgan QARZ qatorning yopilish sababi. */
    static final String BALANS_REASON = "MoySklad: kontragent balansi bo'yicha to'langan (bog'lanmagan to'lov)";
    /** Q9: qoldiqni qaytarish (return_sum o'sishi) 0 ga tushirgan QARZ qatorning yopilish sababi — xabarsiz. */
    static final String QAYTARISH_REASON = "MoySklad: tovar qaytarilgan";
    /** closeManual natijasi: verify_only (test bot) — qator o'zgarmadi. */
    public static final String VERIFY_ONLY = "VERIFY_ONLY";
    /** applyBalance so'rovi: ochiqlar + yopiqlar (yopiqdan faqat close_kind = BALANS va cap_at bor — Java'da filtrlanadi). */
    private static final Set<Shipment.Status> BALANCE_STATUSES = EnumSet.of(Shipment.Status.KUTILMOQDA,
            Shipment.Status.QARZ, Shipment.Status.YOPILDI, Shipment.Status.TOLANGAN);

    private final ShipmentRepo repo;
    private final ReminderRepo reminderRepo;
    private final AppUserRepo userRepo;
    private final MoySkladClient msClient;
    private final ControlConfig cfg;
    private final EmployeeLinkService link;
    private final ControlNotifier notifier;
    private final AuditService audit;
    private final uz.kassa.service.NotifySwitches sw;
    private final uz.kassa.webapp.ExcelReportService excel;
    private final uz.kassa.service.jarima.JarimaService jarima;
    private final ReturnSync returnSync;
    private final FixApplier fixApplier;
    /** Qoidalar o'zgarganda ommaviy qayta baholash — ⚖️ jarima yozilmaydi. */
    private volatile boolean bulkReeval = false;
    /**
     * Q8 birinchi qo'llash ({@link FixApplier}) davomida: close() — closed_by_fix, «✅ Qarz to'landi» yo'q;
     * updateIssues() — yangi kamchilik «xabar qilingan, eskalatsiya o'tgan» deb belgilanadi, ⚖️ jarima yo'q.
     * Faqat qulf ichida (tick) yoqiladi — UI amallari qulfni kutadi, aralashmaydi.
     */
    private volatile boolean fixMode = false;

    /** balanceTick'da QARZ otgruzkalarni navbat bilan qayta o'qish (o'chirilganini sezish). */
    private int refreshCursor = 0;

    /** Bitta qulf: sxeduler oqimlari to'planib qolmasin — band bo'lsa tick/balanceTick o'tkazib yuboriladi
     *  (eski qarzlarni yuklash bir necha daqiqa olishi mumkin). UI amallari kutadi. */
    private final java.util.concurrent.locks.ReentrantLock lock = new java.util.concurrent.locks.ReentrantLock();


    /* ==================== POLLING (har 2 daqiqa) ==================== */

    public void tick() {
        if (cfg.verifyOnly()) return;   // Q12: test botda nazorat oqimi yo'q (tugma / Mini App orqali ham) — faqat 🔍 solishtirish
        if (!cfg.enabled()) return;
        String token = msClient.currentToken();
        if (token == null || token.isBlank()) return;
        if (!lock.tryLock()) return;   // oldingi tick (masalan eski qarzlar yuklanishi) hali tugamagan
        try { tickLocked(); } finally { lock.unlock(); }
    }


    private void tickLocked() {
        // Q8: birinchi qo'llash tugamaguncha oddiy oqim yo'q — aks holda yangi qoidalar bo'yicha yopilishlar xabar bilan
        // (va closed_by_fix siz) ketardi; uzilsa keyingi tick qaytadan urinadi. Tugagan tick ham shu yerda to'xtaydi —
        // oddiy oqim keyingi tick'dan (tuzatish bir necha daqiqa qulfni ushlagan bo'lishi mumkin)
        if (fixApplier.run(this) != FixApplier.Result.ALREADY_DONE) return;
        initialLoadIfNeeded();
        if (cfg.get(ControlConfig.ISSUES_BACKFILLED).isEmpty()) {   // V25: mavjud qarzlar uchun bir marta
            reevaluateAllIssues();
            cfg.set(ControlConfig.ISSUES_BACKFILLED, "1");
        }

        LocalDateTime now = LocalDateTime.now(cfg.zone());
        LocalDateTime from = cfg.lastDemandSync().orElse(now.minusHours(1)).minusMinutes(2);
        List<MsDemand> list;
        try {
            list = msClient.fetchDemandsUpdated(from);
        } catch (Exception e) {
            log.warn("Otgruzka nazorati: MoySklad o'qilmadi: {}", e.getMessage());
            return;
        }
        int n = 0;
        for (MsDemand d : list) {
            try { apply(d, false, null, false); n++; }
            catch (Exception e) { log.warn("Otgruzka №{} qayta ishlashda xato: {}", d.docNo(), e.getMessage()); }
        }
        pollReturns(from);   // Q9: qaytarish bog'lanishi otgruzka updated'ini o'zgartirmasligi mumkin
        cfg.set(ControlConfig.LAST_DEMAND_SYNC, now);
        if (n > 0) log.debug("Otgruzka nazorati: {} ta hujjat yangilandi", n);
        dueChecks(true);
        notifyIssues();
        escalateIssues();
    }


    /**
     * Q9: {@code from} dan keyin o'zgargan qaytarishlar (salesreturn) — bog'langan ochiq ({@code KUTILMOQDA},
     * {@code QARZ}) otgruzka qayta o'qiladi va qaytarishlari majburiy qayta yig'iladi (kalit o'zgarmasa ham:
     * o'tkazilishi bekor qilingan / summasi tuzatilgan). Bitta otgruzka bir marta; xato — warn, davom.
     */
    private void pollReturns(LocalDateTime from) {
        List<MoySkladClient.MsReturn> changed;
        try {
            changed = msClient.fetchSalesReturnsUpdated(from);
        } catch (Exception e) {
            log.warn("Otgruzka nazorati: qaytarishlar (salesreturn) o'qilmadi: {}", e.getMessage());
            return;
        }
        Set<String> seen = new HashSet<>();
        for (MoySkladClient.MsReturn r : changed) {
            String demandId = r.demandId();
            if (demandId == null || demandId.isBlank() || !seen.add(demandId)) continue;
            try {
                Shipment s = repo.findByMsId(demandId).orElse(null);
                if (s == null || (s.getControlStatus() != Shipment.Status.KUTILMOQDA
                        && s.getControlStatus() != Shipment.Status.QARZ)) continue;
                MsDemand d = msClient.fetchDemand(demandId);
                if (d == null) continue;   // o'chirilgan — refresh kursori / balanceTick sezadi
                // majburiy qayta yig'ish apply ichida (fill), prevReturn o'qilgandan KEYIN — aks holda Q9 turi
                // (QAYTARISH/TOLOV) noto'g'ri aniqlanadi
                apply(d, false, null, false, true);
            } catch (Exception e) {
                log.warn("Qaytarish {} (otgruzka {}) qayta ishlashda xato: {}", r.id(), demandId, e.getMessage());
            }
        }
    }


    /** Eski qarzlar (control.since dan): bir marta, XABARSIZ (silent). */
    private void initialLoadIfNeeded() {
        LocalDate since = cfg.since();
        if (since.toString().equals(cfg.get(ControlConfig.LOADED_SINCE).orElse(""))) return;
        LocalDateTime now = LocalDateTime.now(cfg.zone());
        log.info("Otgruzka nazorati: eski qarzlar yuklanmoqda ({} dan) …", since);
        try {
            LocalDateTime from = since.atStartOfDay();
            int total = 0;
            Set<String> added = new HashSet<>();
            while (from.isBefore(now)) {
                LocalDateTime to = from.plusMonths(1).minusSeconds(1);
                if (to.isAfter(now)) to = now;
                for (MsDemand d : msClient.fetchDemandsByMoment(from, to)) {
                    try {
                        // Q4: faqat bazada yo'qlari — mavjud qatorlar oddiy refresh bilan yuradi (aks holda balans bo'yicha
                        // TOLANGAN qatorlar KUTILMOQDA ga qaytib «🧾 ro'yxatga qo'shildi» bo'roni bo'lardi)
                        if (repo.findByMsId(d.id()).isPresent()) continue;
                        apply(d, true, null, true);
                        total++;
                        added.add(d.id());
                    }
                    catch (Exception e) { log.warn("Eski otgruzka №{}: {}", d.docNo(), e.getMessage()); }
                }
                from = from.plusMonths(1);
            }
            dueChecks(false);   // balanslar to'plam bilan, hujjatlar qayta o'qilmaydi
            cfg.set(ControlConfig.LOADED_SINCE, since.toString());
            cfg.set(ControlConfig.LAST_DEMAND_SYNC, now);
            log.info("Otgruzka nazorati: {} ta eski otgruzka yuklandi, qarzda {} ta", total,
                    repo.countByControlStatus(Shipment.Status.QARZ));
            reportLoaded(added);
        } catch (Exception e) {
            log.warn("Eski qarzlarni yuklash uzildi (keyingi siklda davom etadi): {}", e.getMessage());
        }
    }

    /**
     * Q4/Q8: eski otgruzkalar yuklanishi jamlamasi → SuperAdmin ({@code OT_HISOB_TUZATISH}). «Yangi qator» — shu
     * yuklashda qo'shilib qarzda (QARZ) qolganlar va ularning qoldig'i; to'langanlari sanalmaydi. Yo'q bo'lsa xabar yo'q.
     */
    private void reportLoaded(Set<String> added) {
        if (added.isEmpty()) return;
        long n = 0, sum = 0, total = 0;
        for (Shipment s : repo.findByControlStatusOrderByDueAtAscMomentAsc(Shipment.Status.QARZ)) {
            total += s.remain();
            if (added.contains(s.getMsId())) { n++; sum += s.remain(); }
        }
        if (n == 0) return;
        notifier.send(uz.kassa.service.NotifySwitches.OT_HISOB_TUZATISH, notifier.superadmins(),
                "🧮 <b>Eski otgruzkalar yuklandi</b>\n\nYangi qator: <b>" + fmt(n) + "</b> · <b>" + fmt(sum)
                        + "</b> so'm\n━━━━━━━━━━━━━━━━━━━━\nJami qarz: <b>" + fmt(total) + "</b> so'm", null);
    }


    /**
     * Bitta otgruzkani bot yozuviga qo'llash. silent — xabar yo'q (eski qarz);
     * balances — oldindan olingan balanslar (to'plam); defer — qarorni dueChecks'ga qoldirish.
     */
    void apply(MsDemand d, boolean silent, Map<String, Long> balances, boolean defer) {
        apply(d, silent, balances, defer, false);
    }

    /** forceReturns — qaytarishlar kalitga qaramay qayta yig'iladi (salesreturn poll, Q9; Q8 birinchi qo'llash). */
    void apply(MsDemand d, boolean silent, Map<String, Long> balances, boolean defer, boolean forceReturns) {
        Shipment s = repo.findByMsId(d.id()).orElse(null);
        boolean isNew = s == null;
        if (isNew) {
            if (!d.applicable()) return;
            s = Shipment.builder().msId(d.id()).silent(silent).build();
        }
        long prevPayed = s.getPayedSum();   // to'lov o'chirilganini sezish uchun — fill'dan OLDIN
        long prevReturn = s.getReturnSum(); // Q9: qoldiqni nima 0 qilgani (qaytarish yoki to'lov) — fill'dan OLDIN
        fill(s, d, forceReturns);
        Instant now = Instant.now();

        if (!d.applicable()) {
            if (s.getControlStatus() == Shipment.Status.KUTILMOQDA || s.getControlStatus() == Shipment.Status.QARZ)
                cancel(s, "MoySklad'da o'tkazilmagan (Проведено olib tashlangan)", silent);
            else if (s.getControlStatus() == Shipment.Status.TOLANGAN) {
                s.setControlStatus(Shipment.Status.BEKOR);
                s.setCloseKind(Shipment.CloseKind.BEKOR);
                repo.save(s);
            }
            else repo.save(s);
            updateIssues(s);
            return;
        }
        boolean paid = s.remainDoc() == 0;
        switch (s.getControlStatus()) {
            case KUTILMOQDA -> {
                // to'langan (remain_doc 0: to'lov va/yoki qaytarish) — TOLOV (V49 back-fill bilan bir xil)
                if (paid) { s.setControlStatus(Shipment.Status.TOLANGAN); s.setCloseKind(Shipment.CloseKind.TOLOV); s.setCheckAt(null); repo.save(s); }
                else {
                    Instant due = graceEnd(s);
                    if (defer) { s.setCheckAt(now.isAfter(due) || s.isDebtState() ? now : due); repo.save(s); }
                    else if (s.isDebtState() || !now.isBefore(due)) decide(s, balances, silent);
                    else { s.setCheckAt(due); repo.save(s); }
                }
            }
            case TOLANGAN -> {
                // to'lov o'chirilgan/uzilgan — qayta kutishga; balans bo'yicha to'langan (BALANS) qator payedSum < sum
                // bo'lgani uchun emas, faqat payedSum KAMAYSA qaytadi (Q3)
                if (!paid && (s.getCloseKind() != Shipment.CloseKind.BALANS || d.payedSom() < prevPayed)) {
                    s.setControlStatus(Shipment.Status.KUTILMOQDA);
                    s.setCloseKind(null);
                    s.setBalanceCap(null);
                    s.setUnlinkedSum(0);
                    s.setCapAt(null);
                    Instant due = graceEnd(s);
                    s.setCheckAt(now.isAfter(due) ? now.plusSeconds(60) : due);
                }
                repo.save(s);
            }
            case QARZ -> {
                // Q9: qaytarish o'sdi, to'lov o'smadi → QAYTARISH (jim, undirish emas); to'lov o'sgan bo'lsa TOLOV
                if (paid && s.getReturnSum() > prevReturn && s.getPayedSum() <= prevPayed)
                    close(s, QAYTARISH_REASON, null, false, Shipment.CloseKind.QAYTARISH, false);
                else if (paid) close(s, "MoySklad: otgruzka to'lovi to'liq", null, false, Shipment.CloseKind.TOLOV, true);
                else { syncReminder(s); repo.save(s); }
            }
            case BEKOR -> {
                if (!paid) {   // qayta o'tkazilgan
                    s.setControlStatus(Shipment.Status.KUTILMOQDA);
                    s.setCheckAt(now.plusSeconds(60L * cfg.graceMin()));
                } else s.setControlStatus(Shipment.Status.TOLANGAN);
                s.setCloseKind(null);     // V49 back-fill BEKOR — qayta o'tkazilgan hujjatga o'tmasin
                s.setClosedAt(null);
                s.setCloseReason(null);
                repo.save(s);
            }
            case YOPILDI -> repo.save(s);
        }
        updateIssues(s);
    }


    private void fill(Shipment s, MsDemand d) {
        fill(s, d, false);
    }

    private void fill(Shipment s, MsDemand d, boolean forceReturns) {
        s.setDocNo(cut(d.docNo(), 80));
        s.setMoment(d.moment());
        s.setMsCreated(d.created());
        s.setMsUpdated(d.updated());
        s.setAgentMsId(d.agentId());
        s.setAgentName(cut(d.agentName(), 400));
        s.setAgentPhone(cut(d.agentPhone(), 160));
        if (d.agentType() != null && !d.agentType().isBlank()) s.setAgentType(cut(d.agentType(), 20));
        s.setOwnerMsId(d.ownerId());
        s.setOwnerUid(cut(d.ownerUid(), 80));
        s.setOwnerName(cut(d.ownerName(), 200));
        s.setMasul(cut(d.masul(), 200));
        s.setMsGroupId(d.groupId());
        s.setSum(d.sumSom());
        s.setPayedSum(d.payedSom());
        s.setPaymentsN(d.paymentsN());
        try {
            returnSync.sync(s, d.returnIds(), forceReturns);
        } catch (uz.kassa.service.moysklad.MsAuthException | ReturnSync.ReturnReadException e) {
            // Q8 tuzatishi: qaytarishi o'qilmagan qator «yangilangan» deb sanalmaydi (FixApplier: 401/403 — uzilish,
            // boshqa xato — sanaladigan urinish; ikkalasida ham yakunlanmaydi)
            if (fixMode) throw e;
            // oddiy oqim: kalit eski qoldi — keyingi o'qishda qayta uriniladi, qolgan maydonlar (to'lov) yangilanadi;
            // 403 faqat salesreturn bo'limida bo'lsa — o'sha bo'lim to'xtaydi, otgruzka nazorati ishlayveradi
            log.warn("Qaytarishni o'qib bo'lmadi (otgruzka {}): {}", s.getMsId(), e.getMessage());
        }
        s.setState(cut(d.stateName(), 120));
        s.setDueAt(d.dueAt());
        s.setComment(d.description());
        if (s.getOwnerUserId() == null)
            link.resolve(d.ownerId(), d.ownerUid(), d.ownerName(), "").ifPresent(u -> s.setOwnerUserId(u.getId()));
        if (s.getMasulUserId() == null && !s.getMasul().isBlank())
            link.byName(s.getMasul()).ifPresent(u -> s.setMasulUserId(u.getId()));
        if (s.getKassaId() == null) {
            Long k = notifier.kassaByGroup(d.groupId());
            if (k == null && s.getOwnerUserId() != null)
                k = userRepo.findById(s.getOwnerUserId()).map(AppUser::getKassaId).orElse(null);
            s.setKassaId(k);
        }
    }


    /** Baza ustuni sig'imiga qisqartirish (MoySklad'da telefon/nom uzun bo'lishi mumkin). */
    static String cut(String v, int max) {
        if (v == null) return "";
        String t = v.trim();
        return t.length() <= max ? t : t.substring(0, max);
    }


    private Instant graceEnd(Shipment s) {
        LocalDateTime base = s.getMsCreated() != null ? s.getMsCreated()
                : s.getMoment() != null ? s.getMoment() : LocalDateTime.now(cfg.zone());
        return base.atZone(cfg.zone()).toInstant().plusSeconds(60L * cfg.graceMin());
    }


    /** T3: otgruzka to'lovi to'liq emas — balans, avval Q3 taqsimoti: cap 0 → to'langan (BALANS), cap > 0 → QARZ. */
    private void decide(Shipment s, Map<String, Long> balances, boolean silent) {
        Long bal = null;
        boolean wait = fixPending();   // Q8: tuzatish tugamaguncha taqsimot yo'q (🔄 / ✅ Yopish orqali ham) — keyinroq qayta
        if (!wait && balances != null && s.getAgentMsId() != null) bal = balances.get(s.getAgentMsId());
        if (!wait && bal == null && s.getAgentMsId() != null && balances == null) {
            try { bal = msClient.fetchAgentBalanceSom(s.getAgentMsId()); } catch (Exception ignored) { }
        }
        if (bal == null) {   // olinmadi — 5 daqiqadan keyin qayta
            s.setCheckAt(Instant.now().plusSeconds(300));
            repo.save(s);
            return;
        }
        s.setAgentBalance(bal);
        if (s.getId() == null) repo.save(s);   // yangi hujjat — taqsimotda qatnashishi uchun id kerak
        // avval taqsimot: cap 0 (balans ≥ 0 yoki yangiroq qatorlar qarzni olgan) → TOLANGAN + BALANS, xabarsiz
        applyBalance(s.getAgentMsId(), bal, silent, s);
        if (s.getControlStatus() == Shipment.Status.KUTILMOQDA) toDebt(s, silent);   // cap > 0 — qarz (remain = cap)
    }


    private void toDebt(Shipment s, boolean silent) {
        s.setControlStatus(Shipment.Status.QARZ);
        s.setDebtSince(Instant.now());
        s.setCheckAt(null);
        // kamchiliklar (O1..O5) — qarz xabarining o'zida ko'rsatiladi; eski (silent) qarzlar uchun guruhlangan xabar keyin
        String iss = String.join(",", evaluateIssues(s));
        s.setIssues(iss);
        s.setIssuesSince(iss.isEmpty() ? null : Instant.now());
        boolean quiet = cfg.isQuietState(s.getState());   // Перечисление va h.k. — faqat ro'yxatda
        s.setIssuesNotifiedAt(!iss.isEmpty() && (quiet || (!silent && !s.isSilent())) ? Instant.now() : null);
        repo.save(s);
        syncReminder(s);
        repo.save(s);
        audit.log(s.getOwnerUserId(), "OTG_QARZ_QOSHILDI", "shipment", s.getId(),
                "№" + s.getDocNo() + " " + s.getAgentName() + " " + s.remain() + (quiet ? " (jim)" : ""));
        if (silent || s.isSilent() || quiet || !sw.on(uz.kassa.service.NotifySwitches.OT_QARZ)) return;
        String text = "🧾 <b>Отгрузка тўлови тўлиқ эмас — қарздорлар рўйхатига қўшилди</b>\n" + render(s, true);
        Set<AppUser> to = notifier.forShipment(s, true);
        AppUser owner = s.getOwnerUserId() == null ? null : userRepo.findById(s.getOwnerUserId()).orElse(null);
        if (owner == null || owner.getTelegramId() == null) {
            String warn = "\n\n⚠️ <i>Xodim " + (owner == null ? "botga bog'lanmagan: " + esc(s.getOwnerName())
                    : esc(owner.getFullName()) + " Telegram'ga ulanmagan") + " — pastdagi tugma bilan ulang.</i>"
                    + notifier.inviteLine(owner);
            // xodimsiz oluvchilar — oddiy tugmalar; SuperAdmin'larga — ulash tugmasi bilan
            Set<AppUser> admins = notifier.superadmins();
            Set<Long> adminIds = new HashSet<>();
            for (AppUser a : admins) adminIds.add(a.getId());
            to.removeIf(x -> adminIds.contains(x.getId()));
            notifier.send(uz.kassa.service.NotifySwitches.OT_QARZ, to, text, kb(s));
            notifier.send(uz.kassa.service.NotifySwitches.OT_QARZ, admins, text + warn, ControlNotifier.withLink(kb(s), owner));
            return;
        }
        notifier.send(uz.kassa.service.NotifySwitches.OT_QARZ, to, text, kb(s));
    }


    /**
     * Yopish: to'lov / balans / qaytarish (avtomatik) yoki qo'lda (by, reason); kind — close_kind (Q11).
     * «✅ Qarz to'landi» faqat notify bo'lsa (+ mavjud shartlar: qarzda edi, jim status, kalit); jim (silent) qatorning
     * BALANS yopilishi xabarsiz, TOLOV/QOLDA — avvalgidek xabar bilan. Q8 birinchi qo'llashda (fixMode) — xabarsiz (audit
     * qoladi), BALANS/QAYTARISH — closed_by_fix (tuzatish, undirish emas); TOLOV — haqiqiy to'lov (hali yangilanmagan
     * hujjat), undirish bo'lib qoladi. Qayta ochilib keyin oddiy oqimda yopilgan qatorda closed_by_fix tushadi.
     */
    private void close(Shipment s, String reason, AppUser by, boolean manual, Shipment.CloseKind kind, boolean notify) {
        boolean wasDebt = s.getControlStatus() == Shipment.Status.QARZ;
        long days = s.daysSinceMoment(cfg.zone());
        if (fixMode) notify = false;
        s.setClosedByFix(fixMode && kind != Shipment.CloseKind.TOLOV);
        s.setControlStatus(Shipment.Status.YOPILDI);
        s.setCloseKind(kind);
        s.setClosedAt(Instant.now());
        s.setCloseReason(reason);
        s.setClosedBy(by == null ? null : by.getId());
        s.setCheckAt(null);
        repo.save(s);
        updateIssues(s);
        reminderRepo.findFirstByShipmentId(s.getId()).ifPresent(r -> {
            if (r.getStatus() == Reminder.Status.FAOL) {
                if (kind == Shipment.CloseKind.QAYTARISH) r.setAmount(Math.max(0, s.getSum() - s.getReturnSum()));   // qaytarish undirish emas
                r.setRepaid(Math.max(r.getRepaid(), r.getAmount()));
                r.setStatus(Reminder.Status.BAJARILDI);
                reminderRepo.save(r);
            }
        });
        audit.log(by == null ? s.getOwnerUserId() : by.getId(), manual ? "OTG_QOLDA_YOPILDI" : "OTG_QARZ_YOPILDI",
                "shipment", s.getId(), "№" + s.getDocNo() + " " + s.getAgentName() + " " + reason + " [" + kind + "]");
        if (!notify || (kind == Shipment.CloseKind.BALANS && s.isSilent()) || !wasDebt   // jim qator: faqat balans yopilishi
                || (!manual && cfg.isQuietState(s.getState()))
                || !sw.on(uz.kassa.service.NotifySwitches.OT_QARZ_YOPILDI)) return;   // jim status: to'langani ham xabarsiz
        String text = "✅ <b>Qarz to'landi</b> — №" + esc(s.getDocNo()) + " · " + esc(s.getAgentName())
                + " · <b>" + fmt(s.getSum()) + "</b> so'm\n👤 Xodim: " + esc(ownerLabel(s))
                + " · 🕒 qarzda " + days + " kun"
                + (manual ? "\n✍️ Qo'lda yopildi: " + esc(by == null ? "" : by.getFullName())
                    + (reason == null || reason.isBlank() ? "" : " — " + esc(reason)) : "");
        notifier.send(uz.kassa.service.NotifySwitches.OT_QARZ_YOPILDI, notifier.forShipment(s, true), text, null);
    }


    private void cancel(Shipment s, String reason, boolean silent) {
        boolean wasDebt = s.getControlStatus() == Shipment.Status.QARZ;
        s.setControlStatus(Shipment.Status.BEKOR);
        s.setCloseKind(Shipment.CloseKind.BEKOR);
        s.setClosedAt(Instant.now());
        s.setCloseReason(reason);
        s.setCheckAt(null);
        repo.save(s);
        updateIssues(s);   // o'chirilgan/bekor otgruzka kamchiliklar ro'yxatida qolmasin
        reminderRepo.findFirstByShipmentId(s.getId()).ifPresent(r -> {
            if (r.getStatus() == Reminder.Status.FAOL) { r.setStatus(Reminder.Status.BEKOR); reminderRepo.save(r); }
        });
        audit.log(s.getOwnerUserId(), "OTG_QARZ_BEKOR", "shipment", s.getId(), "№" + s.getDocNo() + " " + reason);
        if (!wasDebt || silent || s.isSilent() || cfg.isQuietState(s.getState())
                || !sw.on(uz.kassa.service.NotifySwitches.OT_QARZ_YOPILDI)) return;
        notifier.send(uz.kassa.service.NotifySwitches.OT_QARZ_YOPILDI, notifier.forShipment(s, false), "🚫 <b>Qarzdagi otgruzka bekor bo'ldi</b> — №"
                + esc(s.getDocNo()) + " · " + esc(s.getAgentName()) + " · " + fmt(s.getSum()) + " so'm\n"
                + esc(reason) + "\n👤 Xodim: " + esc(ownerLabel(s)), null);
    }


    /** Qarz daftari yozuvi (source=OTGRUZKA): yaratish/yangilash. */
    private void syncReminder(Shipment s) {
        Reminder r = s.getReminderId() == null ? null : reminderRepo.findById(s.getReminderId()).orElse(null);
        if (r == null) r = reminderRepo.findFirstByShipmentId(s.getId()).orElse(null);
        Set<Long> rec = new LinkedHashSet<>();
        for (AppUser u : notifier.forShipment(s, false)) rec.add(u.getId());
        String recipients = String.join(",", rec.stream().map(String::valueOf).toList());
        LocalDate due = s.getDueAt() != null ? s.getDueAt()
                : s.getMoment() != null ? s.getMoment().toLocalDate() : LocalDate.now(cfg.zone());
        long amount = Math.max(0, s.getSum() - s.getReturnSum());   // qaytarilgan summa qarz daftarida yo'q
        if (r == null) {
            Long creator = s.getOwnerUserId();
            if (creator == null)
                creator = userRepo.findByRoleAndActiveTrue(Role.SUPERADMIN).stream().map(AppUser::getId).findFirst().orElse(null);
            if (creator == null) return;
            r = Reminder.builder().creatorUserId(creator).agentMsId(s.getAgentMsId()).agentName(s.getAgentName())
                    .agentInfo(s.getAgentPhone()).direction(Reminder.Direction.U_QARZDOR).amount(amount)
                    .dueDate(due).comment(reminderComment(s)).remindDays("").recipients(recipients)
                    .source("OTGRUZKA").shipmentId(s.getId()).repaid(Math.max(0, amount - s.remain())).build();
        } else {
            r.setAmount(amount);
            r.setRepaid(Math.max(r.getRepaidManual(), Math.max(0, amount - s.remain())));
            boolean live = s.getControlStatus() == Shipment.Status.QARZ || s.getControlStatus() == Shipment.Status.KUTILMOQDA;
            if (live && r.getStatus() == Reminder.Status.BAJARILDI && s.remain() > 0) r.setStatus(Reminder.Status.FAOL);
            r.setDueDate(due);
            r.setAgentName(s.getAgentName());
            r.setAgentInfo(s.getAgentPhone());
            r.setComment(reminderComment(s));
            if (!recipients.isBlank()) r.setRecipients(recipients);
        }
        r = reminderRepo.save(r);
        s.setReminderId(r.getId());
    }

    private String reminderComment(Shipment s) {
        String c = "📦 Otgruzka №" + s.getDocNo() + (s.getMoment() == null ? "" : " · " + s.getMoment().format(DF))
                + (s.getState().isBlank() ? "" : " · " + s.getState());
        if (s.getComment() != null && !s.getComment().isBlank()) c += "\n💬 " + s.getComment();
        return c;
    }


    /** T3: kutish oynasi tugagan otgruzkalar. refresh — har birini MoySklad'dan qayta o'qish. */
    private void dueChecks(boolean refresh) {
        List<Shipment> due = repo.findByControlStatusAndCheckAtBefore(Shipment.Status.KUTILMOQDA, Instant.now());
        if (due.isEmpty()) return;
        if (refresh) {
            List<Shipment> still = new ArrayList<>();
            for (Shipment s : due) {
                try {
                    MsDemand d = msClient.fetchDemand(s.getMsId());
                    if (d == null) { cancel(s, "MoySklad'da o'chirilgan", s.isSilent()); continue; }
                    fill(s, d);
                    if (!d.applicable()) { cancel(s, "MoySklad'da o'tkazilmagan", s.isSilent()); continue; }
                    // to'langan = remain_doc 0 (qaytarish ham hisobga olinadi) — TOLOV, balans taqsimotiga kirmaydi
                    if (s.remainDoc() == 0) {
                        s.setControlStatus(Shipment.Status.TOLANGAN);
                        s.setCloseKind(Shipment.CloseKind.TOLOV);
                        s.setCheckAt(null);
                        repo.save(s);
                        continue;
                    }
                    repo.save(s);   // yangi raqamlar bazada — sherik qatorning taqsimoti (applyBalance) eski qoldiqni ko'rmasin
                    still.add(s);
                } catch (Exception e) {
                    log.warn("Otgruzka №{} qayta o'qilmadi: {}", s.getDocNo(), e.getMessage());
                }
            }
            due = still;
        }
        Set<String> agents = new LinkedHashSet<>();
        for (Shipment s : due) if (s.getAgentMsId() != null) agents.add(s.getAgentMsId());
        Map<String, Long> balances = agents.isEmpty() ? Map.of() : msClient.fetchAgentBalancesSom(agents);
        for (Shipment s : due) {
            try {
                // oldingi qatorning taqsimoti (applyBalance) bu qatorni allaqachon TOLANGAN qilgan bo'lishi mumkin
                Shipment.Status st = s.getId() == null ? s.getControlStatus()
                        : repo.findById(s.getId()).map(Shipment::getControlStatus).orElse(s.getControlStatus());
                if (st != Shipment.Status.KUTILMOQDA) continue;
                decide(s, balances, s.isSilent());
            }
            catch (Exception e) { log.warn("Otgruzka №{} qarori: {}", s.getDocNo(), e.getMessage()); }
        }
    }


    /* ==================== BALANS TEKSHIRUVI (har check_min daqiqa) ==================== */

    public void balanceTick() {
        if (cfg.verifyOnly()) return;   // Q12: verify_only — balans bo'yicha yopish/qayta ochish yo'q
        if (!cfg.enabled()) return;
        String token = msClient.currentToken();
        if (token == null || token.isBlank()) return;
        if (!lock.tryLock()) return;
        try { balanceTickLocked(); } finally { lock.unlock(); }
    }


    private void balanceTickLocked() {
        // Q8: birinchi qo'llash tick'da (jim) — tugamaguncha balans bo'yicha xabarli yopilish bo'lmasin
        if (fixPending()) return;
        List<Shipment> debts = repo.findByControlStatusOrderByDueAtAscMomentAsc(Shipment.Status.QARZ);
        // qarz bo'lmasa ham 2-qism ishlaydi: chegara bilan yopilgan klientlar balansi yomonlashsa qayta ochiladi (Q3)

        // 1) qayta o'qish — o'chirilgan/to'langan hujjatni sezish: avval OXIRGI 3 KUN otgruzkalari (yangi hujjat
        //    o'chirilishi/tuzatilishi ko'p — har tickda), so'ng eskilar navbat bilan; jami 40 ta (429 limiti)
        int n = debts.size();
        LocalDateTime recentFrom = LocalDateTime.now(cfg.zone()).minusDays(3);
        List<Shipment> batch = new ArrayList<>();
        Set<Long> picked = new HashSet<>();
        for (Shipment s : debts)
            if (s.getMsCreated() != null && s.getMsCreated().isAfter(recentFrom) && batch.size() < 20) { batch.add(s); picked.add(s.getId()); }
        int step = 0;
        for (int i = 0; i < n && batch.size() < 40; i++) {
            Shipment s = debts.get((refreshCursor + i) % n);
            step = i + 1;
            if (picked.add(s.getId())) batch.add(s);
        }
        for (Shipment s : batch) {
            try {
                MsDemand d = msClient.fetchDemand(s.getMsId());
                if (d == null) { cancel(s, "MoySklad'da o'chirilgan", false); continue; }
                apply(d, false, null, false);
            } catch (Exception e) {
                log.warn("Qarz №{} qayta o'qilmadi: {}", s.getDocNo(), e.getMessage());
                if (String.valueOf(e.getMessage()).contains("429")) break;   // limit — qolgani keyingi tick
            }
        }
        refreshCursor = (refreshCursor + Math.max(1, step)) % Math.max(1, n);

        // 2) balanslar — to'plam bilan; har klientga bitta taqsimot (Q3). debts nusxalari shundan keyin saqlanmaydi.
        debts = repo.findByControlStatusOrderByDueAtAscMomentAsc(Shipment.Status.QARZ);
        Set<String> agents = new LinkedHashSet<>();
        for (Shipment s : debts) if (s.getAgentMsId() != null) agents.add(s.getAgentMsId());
        agents.addAll(repo.findCapClosedAgentIds(Shipment.CloseKind.BALANS));   // ochiq qarzi yo'q, chegara bilan yopilganlar
        if (agents.isEmpty()) return;
        Map<String, Long> balances;
        try { balances = msClient.fetchAgentBalancesSom(agents); }
        catch (Exception e) { log.warn("Balanslar o'qilmadi: {}", e.getMessage()); return; }
        int closed = 0, reopened = 0;
        for (String agent : agents) {
            try {
                BalanceApplied r = applyBalance(agent, balances.get(agent), false, null);   // null — o'qilmagan, tegilmaydi
                closed += r.closed();
                reopened += r.reopened();
            } catch (Exception e) { log.warn("Kontragent {} balansi qo'llanmadi: {}", agent, e.getMessage()); }
        }
        if (closed > 0) log.info("Otgruzka nazorati: {} ta qarz balans bo'yicha yopildi", closed);
        if (reopened > 0) log.info("Otgruzka nazorati: {} ta qarz balans bo'yicha qayta ochildi", reopened);
    }


    /* ==================== BALANS CHEGARASI (Q3) ==================== */

    /** applyBalance natijasi: balansda qo'shimcha (so'm), yopilgan va qayta ochilgan qatorlar soni. */
    private record BalanceApplied(long leftover, int closed, int reopened) {
        static final BalanceApplied NONE = new BalanceApplied(0, 0, 0);
    }

    /**
     * Q3: klient balansini uning ochiq ({@code KUTILMOQDA}, {@code QARZ}) va chegara bilan yopilgan
     * ({@code close_kind = BALANS}, {@code cap_at} bor) qatorlariga yangisidan taqsimlash ({@link BalanceAllocator}).
     * bal null — balans o'qilmagan: hech narsa o'zgarmaydi. QARZ cap 0 → YOPILDI (BALANS); KUTILMOQDA cap 0 →
     * TOLANGAN (BALANS); BALANS-yopiq cap > 0 → QARZ, jim. silent — close() xabarini o'chiradi (notify = !silent).
     * Qaytaradi: «balansda qo'shimcha» — qatorlarga sig'magan qarz (so'm).
     */
    long applyBalance(String agentMsId, Long bal, boolean silent) {
        return applyBalance(agentMsId, bal, silent, null).leftover();
    }

    /**
     * self — chaqiruvchi qo'lidagi qator: bazadan o'qilgan nusxa o'rniga SHU yangilanadi (eskirgan nusxa saqlanmasin).
     * Q8: klient {@code control.fix.pending_agents} da bo'lsa (tuzatish uning balansini o'qiy olmay yakunlangan) —
     * birinchi o'qilgan balans tuzatish sifatida: jim, BALANS yopilishi closed_by_fix, «✅ Qarz to'landi» yo'q; so'ng
     * klient ro'yxatdan olinadi (bo'shasa kalit tozalanadi). Har qaysi yo'l (balanceTick, decide, 🔄, ✅ Yopish) birinchi
     * bo'lsa — o'sha.
     */
    private BalanceApplied applyBalance(String agentMsId, Long bal, boolean silent, Shipment self) {
        if (agentMsId == null || bal == null) return BalanceApplied.NONE;
        if (fixMode) return allocate(agentMsId, bal, silent, self);
        Set<String> pending = pendingFixAgents();
        if (!pending.contains(agentMsId)) return allocate(agentMsId, bal, silent, self);
        BalanceApplied r;
        fixMode = true;
        try { r = allocate(agentMsId, bal, true, self); }
        finally { fixMode = false; }
        pending.remove(agentMsId);   // faqat muvaffaqiyatdan keyin — xato bo'lsa keyingi o'qishda yana tuzatish sifatida
        cfg.set(ControlConfig.FIX_PENDING_AGENTS, String.join(",", pending));
        log.info("Qarz hisobi tuzatishi: kontragent {} balansi keyin o'qildi — tuzatish sifatida qo'llandi (yopildi {} ta)",
                agentMsId, r.closed());
        return r;
    }

    /** Q8: tuzatish balansini o'qiy olmay yakunlangan klientlar (sozlama, vergul bilan). */
    private Set<String> pendingFixAgents() {
        Set<String> out = new LinkedHashSet<>();
        for (String p : cfg.get(ControlConfig.FIX_PENDING_AGENTS).orElse("").split(","))
            if (!p.isBlank()) out.add(p.trim());
        return out;
    }

    /** Q3 taqsimoti va natijasini qo'llash (applyBalance'ning o'zi; pending_agents tekshiruvisiz). */
    private BalanceApplied allocate(String agentMsId, Long bal, boolean silent, Shipment self) {
        List<Shipment> rows = new ArrayList<>();
        boolean selfIn = false;
        for (Shipment s : repo.findByAgentMsIdAndControlStatusIn(agentMsId, BALANCE_STATUSES)) {
            if (self != null && self.getId() != null && self.getId().equals(s.getId())) { s = self; selfIn = true; }
            // V49 back-fill qilingan BALANS (cap_at bo'sh) qayta ochilmaydi
            if (isOpen(s) || (s.getCloseKind() == Shipment.CloseKind.BALANS && s.getCapAt() != null)) rows.add(s);
        }
        if (self != null && !selfIn && self.getId() != null && agentMsId.equals(self.getAgentMsId()) && isOpen(self))
            rows.add(self);
        // qo'zg'almas nuqta bitta chaqiruvda: qayta ochilgan yangi qator eski ochiq qatordan oldin turadi
        BalanceAllocator.Stable res = BalanceAllocator.allocateStable(rows, bal);
        Instant now = Instant.now();
        int closed = 0, reopened = 0;
        for (Shipment s : rows) {
            long cap = res.cap().getOrDefault(s.getId(), 0L);   // 0 ≤ cap ≤ remainDoc
            long unlinked = s.remainDoc() - cap;
            boolean open = isOpen(s);
            boolean settle = open && cap == 0;                              // QARZ → YOPILDI, KUTILMOQDA → TOLANGAN
            boolean reopen = !open && res.reopen().contains(s.getId());     // yopiq BALANS → QARZ (cap > 0)
            boolean same = Objects.equals(s.getBalanceCap(), cap) && s.getUnlinkedSum() == unlinked
                    && Objects.equals(s.getAgentBalance(), bal) && s.getCapAt() != null;
            if (!settle && !reopen && same) continue;   // o'zgarmagan — saqlanmaydi (takroriy chaqiruv jim)
            s.setAgentBalance(bal);
            s.setBalanceCap(cap);
            s.setUnlinkedSum(unlinked);
            s.setCapAt(now);
            if (settle && s.getControlStatus() == Shipment.Status.QARZ) {
                close(s, BALANS_REASON, null, false, Shipment.CloseKind.BALANS, !silent);   // bitta saqlash
                closed++;
            } else if (settle) {
                s.setControlStatus(Shipment.Status.TOLANGAN);
                s.setCloseKind(Shipment.CloseKind.BALANS);
                s.setCheckAt(null);
                repo.save(s);
            } else if (reopen) {
                reopenByBalance(s);
                reopened++;
            } else repo.save(s);
        }
        return new BalanceApplied(res.leftover(), closed, reopened);
    }

    private static boolean isOpen(Shipment s) { return BalanceAllocator.isOpen(s); }

    /** Q3: balans yomonlashdi — chegara bilan yopilgan qator QARZ ga jim (silent) qaytadi: xabar yo'q, faqat audit. */
    private void reopenByBalance(Shipment s) {
        s.setControlStatus(Shipment.Status.QARZ);
        s.setClosedAt(null);
        s.setCloseKind(null);
        s.setCloseReason(null);
        s.setClosedBy(null);
        s.setCheckAt(null);
        s.setSilent(true);
        if (s.getDebtSince() == null) s.setDebtSince(Instant.now());   // TOLANGAN dan qaytgan — qarzda bo'lmagan
        syncReminder(s);   // BAJARILDI daftar yozuvi FAOL ga qaytadi
        repo.save(s);
        updateIssues(s);   // kamchiliklar qayta baholanadi; silent — ⚖️ jarima darhol yozilmaydi
        audit.log(s.getOwnerUserId(), "OTG_QARZ_QAYTA_OCHILDI", "shipment", s.getId(),
                "№" + s.getDocNo() + " " + s.getAgentName() + " " + s.remain());
    }


    /* ==================== KUNLIK JAMLAMA ==================== */

    public void dailyTick() {
        if (!cfg.enabled()) return;
        LocalDate today = LocalDate.now(cfg.zone());
        if (LocalTime.now(cfg.zone()).isBefore(cfg.dailyTime())) return;
        if (today.toString().equals(cfg.get(ControlConfig.DAILY_SENT).orElse(""))) return;
        cfg.set(ControlConfig.DAILY_SENT, today.toString());

        List<Shipment> debts = repo.findByControlStatusOrderByDueAtAscMomentAsc(Shipment.Status.QARZ);
        if (debts.isEmpty()) return;
        debts.sort(Comparator.comparing((Shipment s) -> s.getDueAt() == null ? LocalDate.MAX : s.getDueAt())
                .thenComparing(s -> s.getMoment() == null ? LocalDateTime.MIN : s.getMoment()));
        // jim statuslar (Перечисление …) — jamlamada faqat son/summa, qatorlarda yo'q
        Map<Long, long[]> quietByUser = new HashMap<>();
        long quietN = 0, quietSum = 0;
        List<Shipment> loud = new ArrayList<>();
        for (Shipment s : debts) {
            if (cfg.isQuietState(s.getState())) {
                quietN++; quietSum += s.remain();
                if (s.getOwnerUserId() != null) { long[] v = quietByUser.computeIfAbsent(s.getOwnerUserId(), k -> new long[2]); v[0]++; v[1] += s.remain(); }
            } else loud.add(s);
        }
        debts = loud;

        // xodim / Масъул — o'z qarzdorlari
        Map<Long, List<Shipment>> byUser = new LinkedHashMap<>();
        for (Shipment s : debts) {
            if (s.getOwnerUserId() != null) byUser.computeIfAbsent(s.getOwnerUserId(), k -> new ArrayList<>()).add(s);
            if (s.getMasulUserId() != null && !s.getMasulUserId().equals(s.getOwnerUserId()))
                byUser.computeIfAbsent(s.getMasulUserId(), k -> new ArrayList<>()).add(s);
        }
        Set<Long> sentUsers = new HashSet<>();
        for (var e : byUser.entrySet()) {
            AppUser u = userRepo.findById(e.getKey()).orElse(null);
            if (u == null || u.getTelegramId() == null) continue;
            long iss = e.getValue().stream().filter(x -> !x.getIssues().isEmpty()).count();
            long[] qv = quietByUser.get(e.getKey());
            String head = "🔔 <b>Qarzdorlaringiz</b> — " + today.format(DF);
            String tail = (qv == null ? "" : "🏦 Перечисление (bank): " + qv[0] + " ta · " + fmt(qv[1]) + " so'm — faqat ro'yxatda\n")
                    + (iss > 0 ? "\n📦 Kamchilikli otgruzkalar: <b>" + iss + "</b> ta (muddat/masul/telefon) — MoySklad'da to'ldiring\n" : "\n")
                    + "Ro'yxat: 🤝 КОНТРАГЕНТ → 🧾 Қарздорлар · ⚠️ Хатолар → 📦 Otgruzkalar";
            var report = debtReport("Qarzdorlaringiz — " + today.format(DF), e.getValue(), false, head, tail,
                    "qarzdorlar-" + u.getId() + "-" + today);
            notifier.sendReportOne(uz.kassa.service.NotifySwitches.OT_KUNLIK_XODIM, u, report, null);
            sentUsers.add(u.getId());
        }
        // otdel rahbarlari — o'z otdeli
        Map<Long, List<Shipment>> byKassa = new LinkedHashMap<>();
        for (Shipment s : debts) byKassa.computeIfAbsent(s.getKassaId() == null ? -1L : s.getKassaId(), k -> new ArrayList<>()).add(s);
        for (var e : byKassa.entrySet()) {
            if (e.getKey() < 0) continue;
            String head = "🔔 <b>Otdel qarzdorlari</b> — " + esc(notifier.kassaName(e.getKey())) + " · " + today.format(DF);
            var report = debtReport("Otdel qarzdorlari — " + notifier.kassaName(e.getKey()), e.getValue(), true, head, "",
                    "otdel-qarzdorlari-" + e.getKey() + "-" + today);
            Set<AppUser> to = new LinkedHashSet<>(notifier.heads(e.getKey()));
            for (AppUser u : notifier.designated(e.getKey())) if (u.getKassaId() != null) to.add(u);
            notifier.sendReport(uz.kassa.service.NotifySwitches.OT_KUNLIK_RAHBAR, to, report, null);
        }
        // SuperAdmin + belgilanganlar (otdelsiz) — umumiy: PNG jadval (otdel→xodim jamlama) + 2 ta Excel (jamlama + to'liq)
        long total = 0;
        for (Shipment s : debts) total += s.remain();
        List<TableImage.Row> aggRows = new ArrayList<>();
        List<Object[]> aggExcel = new ArrayList<>();
        for (var e : byKassa.entrySet()) {
            long sum = 0;
            String otdelName = e.getKey() < 0 ? "Otdel bog'lanmagan" : notifier.kassaName(e.getKey());
            Map<String, long[]> byEmp = new LinkedHashMap<>();
            for (Shipment s : e.getValue()) {
                sum += s.remain();
                long[] v = byEmp.computeIfAbsent(ownerLabel(s), k -> new long[2]);
                v[0]++; v[1] += s.remain();
            }
            aggRows.add(TableImage.Row.group(otdelName + " — " + e.getValue().size() + " ta · " + fmt(sum) + " so'm"));
            for (var x : byEmp.entrySet()) {
                aggRows.add(TableImage.Row.of(x.getKey(), String.valueOf(x.getValue()[0]), fmt(x.getValue()[1])));
                aggExcel.add(new Object[]{otdelName, x.getKey(), x.getValue()[0], x.getValue()[1]});
            }
        }
        TableImage.Spec aggSpec = new TableImage.Spec("Qarzdorlar — umumiy · " + today.format(DF),
                new TableImage.Col[]{TableImage.Col.of("Xodim"), TableImage.Col.right("Soni"), TableImage.Col.right("Summa")},
                aggRows, null);
        List<Shipment> overdue = debts.stream().filter(s -> s.getDueAt() != null && s.getDueAt().isBefore(today)).toList();
        long noDue = debts.stream().filter(s -> s.getDueAt() == null).count();
        long issN = debts.stream().filter(s -> !s.getIssues().isEmpty()).count();
        String adminCaption = capCaption("🔔 <b>Qarzdorlar — umumiy</b> · " + today.format(DF) + "\n"
                + "Jami: <b>" + debts.size() + "</b> ta otgruzka · <b>" + fmt(total) + "</b> so'm\n"
                + (overdue.isEmpty() ? "" : "⚠️ Muddati o'tgan: <b>" + overdue.size() + "</b> ta\n")
                + (noDue > 0 ? "❗ Muddati kiritilmagan: <b>" + noDue + "</b> ta\n" : "")
                + (quietN > 0 ? "🏦 Перечисление (bank, jim): <b>" + quietN + "</b> ta · " + fmt(quietSum) + " so'm — faqat ro'yxatda\n" : "")
                + (issN > 0 ? "📦 Kamchilikli otgruzkalar: <b>" + issN + "</b> ta (⚠️ Хатолар → 📦 Otgruzkalar)\n" : "")
                + "\nTo'liq ro'yxat — biriktirilgan Excel'da.");
        StringBuilder fb = new StringBuilder("🔔 <b>Qarzdorlar — umumiy</b> · " + today.format(DF) + "\n");
        fb.append("Jami: <b>").append(debts.size()).append("</b> ta otgruzka · <b>").append(fmt(total)).append("</b> so'm\n\n");
        for (var e : byKassa.entrySet()) {
            long sum = 0;
            Map<String, long[]> byEmp = new LinkedHashMap<>();
            for (Shipment s : e.getValue()) {
                sum += s.remain();
                long[] v = byEmp.computeIfAbsent(ownerLabel(s), k -> new long[2]);
                v[0]++; v[1] += s.remain();
            }
            fb.append("🏪 <b>").append(esc(e.getKey() < 0 ? "Otdel bog'lanmagan" : notifier.kassaName(e.getKey())))
              .append("</b>: ").append(e.getValue().size()).append(" ta · ").append(fmt(sum)).append(" so'm\n");
            for (var x : byEmp.entrySet())
                fb.append("   • ").append(esc(x.getKey())).append(": ").append(x.getValue()[0]).append(" ta · ")
                  .append(fmt(x.getValue()[1])).append("\n");
        }
        if (!overdue.isEmpty()) fb.append("\n⚠️ <b>Muddati o'tganlar</b>:").append(digestLines(overdue, 15, true));
        if (noDue > 0) fb.append("\n❗ Muddati kiritilmagan: <b>").append(noDue).append("</b> ta");
        if (quietN > 0) fb.append("\n🏦 Перечисление (bank, jim): <b>").append(quietN).append("</b> ta · ").append(fmt(quietSum)).append(" so'm — faqat ro'yxatda");
        if (issN > 0) fb.append("\n📦 Kamchilikli otgruzkalar: <b>").append(issN).append("</b> ta (⚠️ Хатолар → 📦 Otgruzkalar)");
        byte[] aggXlsx = excel.buildTable("Umumiy", new String[]{"Otdel", "Xodim", "Soni", "Summa"}, aggExcel);
        byte[] fullXlsx = excel.buildDebts(debts, notifier::userName, notifier::kassaName, cfg.zone());
        var adminReport = new ReportDispatcher.Report(TableImage.render(aggSpec), "qarzdorlar-umumiy-" + today + ".png",
                adminCaption, fb.toString(), List.of(
                        new ReportDispatcher.Doc(aggXlsx, "qarzdorlar-umumiy-" + today + ".xlsx"),
                        new ReportDispatcher.Doc(fullXlsx, "qarzdorlar-toliq-" + today + ".xlsx")));
        Set<AppUser> admins = new LinkedHashSet<>(notifier.superadmins());
        for (AppUser u : notifier.designated(null)) if (u.getKassaId() == null) admins.add(u);
        notifier.sendReport(uz.kassa.service.NotifySwitches.OT_KUNLIK_ADMIN, admins, adminReport, null);
    }


    /* ==================== 🔔 QARZDOR ESLATMALARI (takror, davr) ==================== */

    /**
     * Har 10 daqiqada (Jobs): remind_time dan keyin, kuniga bir. Har qarzdor otgruzka uchun eslatma kuni:
     * muddatdan N kun oldin (remind_before), muddat kuni, muddat o'tgach har remind_repeat kunda — to'languncha.
     * Muddatsiz otgruzkada hujjat sanasi muddat o'rnida. Xodim (ega + Масъул) ga kuniga BITTA guruhlangan xabar;
     * jim statuslar va Telegram'siz xodimlar o'tkaziladi (ular kunlik jamlamada).
     */
    public void remindTick() {
        if (!cfg.enabled()) return;
        LocalDate today = LocalDate.now(cfg.zone());
        if (LocalTime.now(cfg.zone()).isBefore(cfg.remindTime())) return;
        if (today.toString().equals(cfg.get(ControlConfig.REMIND_SENT).orElse(""))) return;
        cfg.set(ControlConfig.REMIND_SENT, today.toString());

        Set<Integer> before = cfg.remindBefore();
        int repeat = cfg.remindRepeatDays();
        Map<Long, List<Shipment>> byUser = new LinkedHashMap<>();
        for (Shipment s : repo.findByControlStatusOrderByDueAtAscMomentAsc(Shipment.Status.QARZ)) {
            if (s.isSilent() || cfg.isQuietState(s.getState())) continue;
            if (today.equals(s.getRemindSent())) continue;
            LocalDate due = s.getDueAt() != null ? s.getDueAt() : s.getMoment() != null ? s.getMoment().toLocalDate() : null;
            if (due == null) continue;
            long left = ChronoUnit.DAYS.between(today, due);
            boolean send = left == 0 || (left > 0 && before.contains((int) left))
                    || (left < 0 && repeat > 0 && (-left) % repeat == 0);
            if (!send) continue;
            boolean any = false;
            if (s.getOwnerUserId() != null) { byUser.computeIfAbsent(s.getOwnerUserId(), k -> new ArrayList<>()).add(s); any = true; }
            if (s.getMasulUserId() != null && !s.getMasulUserId().equals(s.getOwnerUserId())) {
                byUser.computeIfAbsent(s.getMasulUserId(), k -> new ArrayList<>()).add(s); any = true;
            }
            if (any) { s.setRemindSent(today); repo.save(s); }
        }
        int sent = 0;
        for (var e : byUser.entrySet()) {
            AppUser u = userRepo.findById(e.getKey()).orElse(null);
            if (u == null || u.getTelegramId() == null) continue;
            List<Shipment> list = e.getValue();
            long overdue = list.stream().filter(x -> x.getDueAt() != null && x.getDueAt().isBefore(today)).count();
            String head = "🔔 <b>Qarz eslatmasi</b> — " + today.format(DF);
            String tail = (overdue > 0 ? "⚠️ Muddati o'tgan: <b>" + overdue + "</b> ta" + (repeat > 0 ? " — har " + repeat + " kunda eslatiladi" : "") + "\n" : "")
                    + "\nMijoz bilan bog'lanib to'lovni undiring. To'langach bot o'zi yopadi.\n"
                    + "Ro'yxat: 🤝 КОНТРАГЕНТ → 🧾 Қарздорлар";
            var report = debtReport("Qarz eslatmasi — " + today.format(DF), list, false, head, tail,
                    "qarz-eslatmasi-" + u.getId() + "-" + today);
            notifier.sendReportOne(uz.kassa.service.NotifySwitches.OT_QARZ_ESLATMA, u, report, null);
            sent++;
        }
        if (sent > 0) log.info("Qarzdor eslatmalari: {} xodimga yuborildi", sent);
    }


    /** Xodimning barcha ochiq qarzdorlari (ega + Масъул), kunlik jamlama ko'rinishida — Telegram ulanganda. Bo'sh — null. */
    public ReportDispatcher.Report debtorsDigest(AppUser u) {
        List<Shipment> list = new ArrayList<>(repo.findByControlStatusAndOwnerUserIdOrderByDueAtAscMomentAsc(Shipment.Status.QARZ, u.getId()));
        for (Shipment s : repo.findByControlStatusAndMasulUserIdOrderByDueAtAscMomentAsc(Shipment.Status.QARZ, u.getId()))
            if (list.stream().noneMatch(x -> x.getId().equals(s.getId()))) list.add(s);
        long quietN = 0, quietSum = 0;
        List<Shipment> loud = new ArrayList<>();
        for (Shipment s : list) {
            if (cfg.isQuietState(s.getState())) { quietN++; quietSum += s.remain(); } else loud.add(s);
        }
        if (loud.isEmpty() && quietN == 0) return null;
        loud.sort(Comparator.comparing((Shipment s) -> s.getDueAt() == null ? LocalDate.MAX : s.getDueAt())
                .thenComparing(s -> s.getMoment() == null ? LocalDateTime.MIN : s.getMoment()));
        LocalDate today = LocalDate.now(cfg.zone());
        String head = "🧾 <b>Qarzdorlaringiz</b> — " + today.format(DF);
        String tail = (quietN == 0 ? "" : "🏦 Перечисление (bank): " + quietN + " ta · " + fmt(quietSum) + " so'm — faqat ro'yxatda\n")
                + "\nEslatmalar: muddatdan " + (cfg.remindBefore().isEmpty() ? "" : cfg.remindBefore() + " kun oldin, ")
                + "muddat kuni" + (cfg.remindRepeatDays() > 0 ? ", o'tgach har " + cfg.remindRepeatDays() + " kunda" : "")
                + " · kunlik jamlama " + cfg.dailyTime() + "\nRo'yxat: 🤝 КОНТРАГЕНТ → 🧾 Қарздорлар";
        return debtReport("Qarzdorlaringiz — " + today.format(DF), loud, false, head, tail, "qarzdorlaringiz-" + u.getId() + "-" + today);
    }


    private String digestLines(List<Shipment> list, int max, boolean withOwner) {
        StringBuilder sb = new StringBuilder();
        long total = 0;
        for (Shipment s : list) total += s.remain();
        sb.append(" (").append(list.size()).append(" ta, jami <b>").append(fmt(total)).append("</b> so'm)\n");
        LocalDate today = LocalDate.now(cfg.zone());
        int n = 0;
        for (Shipment s : list) {
            if (++n > max) { sb.append("… yana ").append(list.size() - max).append(" ta\n"); break; }
            sb.append(n).append(". ").append(esc(s.getAgentName())).append(" · №").append(esc(s.getDocNo()))
              .append(" · <b>").append(fmt(s.remain())).append("</b> · ").append(dueLabel(s, today));
            if (s.getAgentBalance() != null)
                sb.append(" · 📊 balans: ").append(s.getAgentBalance() < 0 ? "−" : "")
                  .append(fmt(Math.abs(s.getAgentBalance())));
            if (withOwner) sb.append(" · 👤 ").append(esc(ownerLabel(s)));
            sb.append("\n");
        }
        return sb.toString();
    }


    /* ==================== 🖼 RASM+EXCEL HISOBOTLAR ==================== */

    private static final int IMG_ROW_CAP = 60;

    private static TableImage.Col[] shipmentCols(boolean withOwner) {
        List<TableImage.Col> c = new ArrayList<>(List.of(TableImage.Col.of("Kontragent"), TableImage.Col.of("№"),
                TableImage.Col.right("Qoldiq"), TableImage.Col.of("Muddat"), TableImage.Col.right("Balans")));
        if (withOwner) c.add(TableImage.Col.of("Xodim"));
        return c.toArray(new TableImage.Col[0]);
    }

    /** dueLabel() kabi, lekin emojisiz — rasm jadvalida headless shrift emoji chizmaydi (bo'sh katakcha bo'lib qoladi), rang bilan yetarli. */
    private static String dueLabelPlain(Shipment s, LocalDate today) {
        if (s.getDueAt() == null) return "muddat yo'q";
        long left = ChronoUnit.DAYS.between(today, s.getDueAt());
        if (left > 0) return left + " kun qoldi";
        if (left == 0) return "BUGUN";
        return (-left) + " kun o'tdi";
    }

    private TableImage.Row shipmentRow(Shipment s, boolean withOwner, LocalDate today) {
        List<String> cells = new ArrayList<>(List.of(s.getAgentName(), s.getDocNo(), fmt(s.remain()), dueLabelPlain(s, today),
                s.getAgentBalance() == null ? "—" : (s.getAgentBalance() < 0 ? "−" : "") + fmt(Math.abs(s.getAgentBalance()))));
        if (withOwner) cells.add(ownerLabel(s));
        Color[] colors = new Color[cells.size()];
        if (s.getDueAt() == null || s.getDueAt().isBefore(today)) colors[3] = TableImage.WARN;
        return TableImage.Row.colored(colors, cells.toArray(new String[0]));
    }

    private List<TableImage.Row> shipmentRows(List<Shipment> list, boolean withOwner) {
        LocalDate today = LocalDate.now(cfg.zone());
        List<TableImage.Row> rows = new ArrayList<>();
        int n = 0;
        for (Shipment s : list) {
            if (++n > IMG_ROW_CAP) {
                rows.add(TableImage.Row.group("… yana " + (list.size() - IMG_ROW_CAP) + " ta — to'liq ro'yxat Excel faylda"));
                break;
            }
            rows.add(shipmentRow(s, withOwner, today));
        }
        return rows;
    }

    /**
     * Qarzdorlar ro'yxati — PNG jadval + to'liq Excel. {@code captionHead}/{@code captionTail} — hozirgi
     * matn xabaridagi sarlavha/eslatma qismlari (ro'yxatsiz — u endi rasmda); {@code fallbackText} rasm
     * ketmasa eski to'liq matn ko'rinishida qoladi (hech narsa yo'qolmasin).
     */
    private ReportDispatcher.Report debtReport(String title, List<Shipment> list, boolean withOwner,
                                                String captionHead, String captionTail, String fileBase) {
        TableImage.Spec spec = new TableImage.Spec(title, shipmentCols(withOwner), shipmentRows(list, withOwner), null);
        long total = 0; for (Shipment s : list) total += s.remain();
        String summary = " (" + list.size() + " ta, jami <b>" + fmt(total) + "</b> so'm)\n";
        String caption = capCaption(captionHead + summary + captionTail);
        String fallback = captionHead + digestLines(list, 60, withOwner) + captionTail;
        byte[] xlsx = excel.buildDebts(list, notifier::userName, notifier::kassaName, cfg.zone());
        return new ReportDispatcher.Report(TableImage.render(spec), fileBase + ".png", caption, fallback,
                List.of(new ReportDispatcher.Doc(xlsx, fileBase + ".xlsx")));
    }

    private static TableImage.Col[] issueCols() {
        return new TableImage.Col[]{TableImage.Col.of("№Otgruzka"), TableImage.Col.of("Kontragent"),
                TableImage.Col.right("Qoldiq"), TableImage.Col.of("Kamchilik")};
    }

    private TableImage.Row issueRow(Shipment s) {
        return TableImage.Row.of(s.getDocNo(), s.getAgentName(), fmt(s.remain()), issueLabelsPlain(s));
    }

    /** Kamchilikli otgruzkalar — PNG jadval + Excel. {@code extraHead} — ustiga qo'shimcha ogohlantirish (masalan "xodim bog'lanmagan"), null — yo'q. */
    private ReportDispatcher.Report issuesReport(List<Shipment> list, String extraHead, String fileBase) {
        list.sort(Comparator.comparing((Shipment s) -> s.getMoment() == null ? LocalDateTime.MIN : s.getMoment()).reversed());
        List<TableImage.Row> rows = new ArrayList<>();
        int n = 0;
        for (Shipment s : list) {
            if (++n > IMG_ROW_CAP) { rows.add(TableImage.Row.group("… yana " + (list.size() - IMG_ROW_CAP) + " ta — to'liq ro'yxat Excel faylda")); break; }
            rows.add(issueRow(s));
        }
        TableImage.Spec spec = new TableImage.Spec("Otgruzkalarda kamchilik bor", issueCols(), rows, null);
        String prefix = extraHead == null ? "" : extraHead + "\n\n";
        String head = prefix + "📦 <b>Otgruzkalarda kamchilik bor</b> — " + list.size() + " ta (" + issueSummary(list) + ")";
        String tail = "\nMoySklad'da otgruzkani ochib to'ldiring: «Тўлов муддати» — mijoz qachon to'laydi"
                + (cfg.ruleOn("O2") ? ", «Масъул»" : "") + ". Bot o'zi tekshiradi.\n"
                + "Ro'yxat: 🤝 КОНТРАГЕНТ → ⚠️ Хатолар → 📦 Otgruzkalar";
        String caption = capCaption(head + "\n" + tail);
        String fallback = prefix + issuesMessage(list);
        byte[] xlsx = excel.buildDebts(list, notifier::userName, notifier::kassaName, cfg.zone());
        return new ReportDispatcher.Report(TableImage.render(spec), fileBase + ".png", caption, fallback,
                List.of(new ReportDispatcher.Doc(xlsx, fileBase + ".xlsx")));
    }

    /** Eskalatsiya — xodim kesimida guruhlangan PNG jadval (👤 Xodim — N ta band + qatorlar) + Excel. */
    private ReportDispatcher.Report escalationReport(String title, List<Shipment> list, String head, String tail, String fileBase) {
        Map<String, List<Shipment>> byOwner = new LinkedHashMap<>();
        for (Shipment s : list) {
            String who = s.getOwnerUserId() != null ? notifier.userName(s.getOwnerUserId())
                    : (s.getOwnerName().isBlank() ? "noma'lum xodim" : s.getOwnerName());
            byOwner.computeIfAbsent(who, k -> new ArrayList<>()).add(s);
        }
        List<TableImage.Row> rows = new ArrayList<>();
        int n = 0;
        outer:
        for (var e : byOwner.entrySet()) {
            rows.add(TableImage.Row.group(e.getKey() + " — " + e.getValue().size() + " ta"));
            for (Shipment s : e.getValue()) {
                if (++n > IMG_ROW_CAP) {
                    rows.add(TableImage.Row.group("… yana " + (list.size() - IMG_ROW_CAP) + " ta — to'liq ro'yxat Excel faylda"));
                    break outer;
                }
                rows.add(issueRow(s));
            }
        }
        TableImage.Spec spec = new TableImage.Spec(title, issueCols(), rows, null);
        String caption = capCaption(head + "\n" + tail);
        String fallback = head + "\n" + escalationLines(list) + tail;
        byte[] xlsx = excel.buildDebts(list, notifier::userName, notifier::kassaName, cfg.zone());
        return new ReportDispatcher.Report(TableImage.render(spec), fileBase + ".png", caption, fallback,
                List.of(new ReportDispatcher.Doc(xlsx, fileBase + ".xlsx")));
    }


    /* ==================== 📦 OTGRUZKA KAMCHILIKLARI (O1..O5) ==================== */

    /** Qarzdagi otgruzka uchun kamchilik kodlari (sozlamada yoqilgan qoidalar). */
    public List<String> evaluateIssues(Shipment s) {
        List<String> out = new ArrayList<>();
        if (cfg.ruleOn("O1") && s.getDueAt() == null && s.remain() > 0) out.add("O1");
        if (cfg.ruleOn("O2") && s.getMasul().isBlank()) out.add("O2");
        if (cfg.ruleOn("O3") && s.getState().isBlank()) out.add("O3");
        if (cfg.ruleOn("O4") && (s.getComment() == null || s.getComment().isBlank())) out.add("O4");
        if (cfg.ruleOn("O5") && s.getAgentPhone().isBlank()) out.add("O5");
        String st = MoySkladClient.normAttr(s.getState());
        // O6 — qaytarishlar haqiqatan o'qilgan (returnsKey bor; null — hali o'qilmagan/o'qishda xato) va hujjat yo'q
        if (cfg.ruleOn("O6") && st.contains("возврат") && s.getReturnsKey() != null && s.getReturnsN() == 0) out.add("O6");
        if (cfg.ruleOn("O7") && st.contains("тулов") && (st.contains("килинди") || st.contains("қилинди"))
                && s.getPayedSum() < s.getSum() - s.getReturnSum()) out.add("O7");
        return out;
    }


    /**
     * Faqat QARZ holatida tekshiriladi; o'zgarsa saqlanadi, yangi paydo bo'lsa xabar navbatiga (issues_notified_at=null).
     * Q8/Q6 birinchi qo'llashda (fixMode) yangi paydo bo'lgan kamchilik «xabar qilingan» va ikkala eskalatsiya bosqichi
     * «o'tgan» deb belgilanadi (escalateIssues faqat bo'sh belgilarni oladi) — xabar, eskalatsiya, ⚖️ jarima yo'q.
     */
    void updateIssues(Shipment s) {
        String codes = s.getControlStatus() == Shipment.Status.QARZ ? String.join(",", evaluateIssues(s)) : "";
        if (codes.equals(s.getIssues())) return;
        boolean wasEmpty = s.getIssues().isEmpty();
        String before = s.getIssues();
        s.setIssues(codes);
        if (codes.isEmpty()) { s.setIssuesSince(null); s.setIssuesNotifiedAt(null); s.setIssuesEscalatedAt(null); s.setIssuesEscalated2At(null); }
        else if (wasEmpty) {
            Instant now = Instant.now(), mark = fixMode ? now : null;
            s.setIssuesSince(now); s.setIssuesNotifiedAt(mark); s.setIssuesEscalatedAt(mark); s.setIssuesEscalated2At(mark);
        }
        repo.save(s);
        // 📊 statistika uchun: kamchilik topildi / xodim tuzatdi (qarz yopilib ketgani tuzatish emas)
        if (wasEmpty && !codes.isEmpty()) {
            audit.log(s.getOwnerUserId(), "OTG_KAMCHILIK_TOPILDI", "shipment", s.getId(), "№" + s.getDocNo() + " " + codes);
            // ⚖️ jarima.xato_payt=TOPILDI bo'lsa darhol; jim statuslar, tarixiy (silent), ommaviy qayta baholash va
            // birinchi qo'llash (Q8) — yo'q
            if (!bulkReeval && !fixMode && !s.isSilent() && !cfg.isQuietState(s.getState()))
                try { jarima.otgruzka(s, false); } catch (Exception e) { log.warn("Jarima (otgruzka №{}): {}", s.getDocNo(), e.getMessage()); }
        }
        else if (!wasEmpty && codes.isEmpty() && s.getControlStatus() == Shipment.Status.QARZ)
            audit.log(s.getOwnerUserId(), "OTG_KAMCHILIK_TUZATILDI", "shipment", s.getId(), "№" + s.getDocNo() + " " + before);
    }


    /** Q8: {@link FixApplier} — birinchi qo'llash rejimi (try/finally bilan yoqiladi va o'chiriladi). */
    void setFixMode(boolean on) { fixMode = on; }

    /**
     * Q8: birinchi qo'llash hali tugamagan — balans bo'yicha taqsimot/yopilish (balanceTick, decide, 🔄, ✅ Yopish)
     * kutadi; UI'da «⏳ Qarz hisobi tuzatilmoqda».
     */
    public boolean fixPending() { return cfg.get(ControlConfig.FIX_APPLIED).isEmpty(); }

    /** Q12 verify_only (test bot): tick/balanceTick/🔄/✅ Yopish hech narsa qilmaydi; UI shu bilan oldindan tekshiradi. */
    public boolean verifyOnly() { return cfg.verifyOnly(); }


    /** Qoidalar o'zgarganda / V25 dan keyin: barcha qarzlar qayta baholanadi (MoySklad'siz). */
    public void reevaluateAllIssues() {
        int n = 0;
        bulkReeval = true;
        try {
            for (Shipment s : repo.findByControlStatusOrderByDueAtAscMomentAsc(Shipment.Status.QARZ)) { updateIssues(s); n++; }
            for (Shipment s : repo.findByIssuesNotOrderByMomentDesc(""))
                if (s.getControlStatus() != Shipment.Status.QARZ) updateIssues(s);
        } finally { bulkReeval = false; }
        log.info("Otgruzka kamchiliklari qayta baholandi: {} ta qarz, kamchilikli {} ta", n, repo.countByIssuesNot(""));
    }


    /** Xabar berilmagan kamchiliklar — xodimga BITTA guruhlangan xabar; bog'lanmagan xodimlar — SuperAdmin'ga jamlab. */
    public void notifyIssues() {
        List<Shipment> found = repo.findByIssuesNotAndIssuesNotifiedAtIsNull("");
        if (found.isEmpty()) return;
        List<Shipment> list = new ArrayList<>();
        Instant mark = Instant.now();
        for (Shipment s : found) {
            if (cfg.isQuietState(s.getState())) { s.setIssuesNotifiedAt(mark); repo.save(s); }   // faqat ro'yxatda
            else list.add(s);
        }
        if (list.isEmpty()) return;
        Map<Long, List<Shipment>> byUser = new LinkedHashMap<>();
        Map<String, List<Shipment>> unlinked = new LinkedHashMap<>();
        for (Shipment s : list) {
            if (s.getOwnerUserId() != null) byUser.computeIfAbsent(s.getOwnerUserId(), k -> new ArrayList<>()).add(s);
            else unlinked.computeIfAbsent(s.getOwnerName().isBlank() ? "noma'lum" : s.getOwnerName(), k -> new ArrayList<>()).add(s);
        }
        Instant now = Instant.now();
        String today = LocalDateTime.now(cfg.zone()).format(FDF);   // FDF soatli — LocalDate "HourOfDay" xatosi berardi (15–18.09)
        for (var e : byUser.entrySet()) {
            AppUser u = userRepo.findById(e.getKey()).orElse(null);
            if (!sw.on(uz.kassa.service.NotifySwitches.OT_KAMCHILIK)) { /* 🔕 Хабарномалар — faqat belgilanadi */ }
            else if (u != null && u.getTelegramId() != null) {
                var report = issuesReport(e.getValue(), null, "kamchilikli-otgruzkalar-" + u.getId() + "-" + today);
                notifier.sendReportOne(uz.kassa.service.NotifySwitches.OT_KAMCHILIK, u, report, null);
            } else {
                String extraHead = "⚠️ <i>Xodim " + esc(u == null ? "#" + e.getKey() : u.getFullName())
                        + " Telegram'ga ulanmagan — pastdagi tugma bilan ulang.</i>" + notifier.inviteLine(u);
                var report = issuesReport(e.getValue(), extraHead, "kamchilikli-otgruzkalar-" + e.getKey() + "-" + today);
                notifier.sendReport(uz.kassa.service.NotifySwitches.OT_KAMCHILIK, notifier.superadmins(), report, ControlNotifier.withLink(null, u));
            }
            for (Shipment s : e.getValue()) { s.setIssuesNotifiedAt(now); repo.save(s); }
        }
        if (!unlinked.isEmpty()) {
            StringBuilder sb = new StringBuilder("📦 <b>Otgruzka kamchiliklari — botga bog'lanmagan xodimlar</b>\n");
            for (var e : unlinked.entrySet()) {
                sb.append("• ").append(esc(e.getKey())).append(": <b>").append(e.getValue().size()).append("</b> ta — ")
                  .append(issueSummary(e.getValue())).append("\n");
                for (Shipment s : e.getValue()) { s.setIssuesNotifiedAt(now); repo.save(s); }
            }
            sb.append("\nPastdagi tugma orqali bog'lang — xabar xodimning o'ziga boradi.");
            if (sw.on(uz.kassa.service.NotifySwitches.OT_KAMCHILIK))
                notifier.send(uz.kassa.service.NotifySwitches.OT_KAMCHILIK, notifier.superadmins(), sb.toString(), ControlNotifier.withLink(null, null));
        }
    }


    /**
     * Ikki bosqichli eskalatsiya (user 09.09.2026): xodimga xabardan esc1 daqiqa o'tsa — otdel RAHBARI
     * (otdel kesimida bitta guruhlangan xabar); esc2 daqiqa o'tsa ham tuzatilmasa — «tuzatilmadi»
     * SuperAdmin + rahbar + belgilanganlar. Jim statuslar eskalatsiya qilinmaydi.
     */
    public void escalateIssues() {
        Instant lim1 = Instant.now().minusSeconds(cfg.esc1Min() * 60L);
        Instant lim2 = Instant.now().minusSeconds(cfg.esc2Min() * 60L);
        Map<Long, List<Shipment>> st1 = new LinkedHashMap<>(), st2 = new LinkedHashMap<>();
        for (Shipment s : repo.findByIssuesNotAndIssuesNotifiedAtIsNotNull("")) {
            if (cfg.isQuietState(s.getState())) continue;
            long k = s.getKassaId() == null ? -1 : s.getKassaId();
            if (s.getIssuesEscalatedAt() == null && !s.getIssuesNotifiedAt().isAfter(lim1))
                st1.computeIfAbsent(k, x -> new ArrayList<>()).add(s);
            if (s.getIssuesEscalated2At() == null && !s.getIssuesNotifiedAt().isAfter(lim2))
                st2.computeIfAbsent(k, x -> new ArrayList<>()).add(s);
        }
        Instant now = Instant.now();
        for (var e : st1.entrySet()) {
            for (Shipment s : e.getValue()) { s.setIssuesEscalatedAt(now); repo.save(s); }
            Long kassa = e.getKey() < 0 ? null : e.getKey();
            Set<AppUser> heads = notifier.heads(kassa);
            if (heads.isEmpty()) continue;   // rahbar yo'q — 2-bosqichda admin oladi
            if (sw.on(uz.kassa.service.NotifySwitches.OT_ESKALATSIYA)) {
                String head = "⏰ <b>Otgruzka kamchiliklari " + cfg.esc1Min() + " daqiqadan beri tuzatilmadi</b> — "
                        + esc(kassa == null ? "otdel bog'lanmagan" : notifier.kassaName(kassa));
                String tail = "Xodimlar tuzatishini nazorat qiling. " + cfg.esc2Min()
                        + " daqiqada tuzatilmasa admin'ga «tuzatilmadi» xabari boradi.";
                var report = escalationReport("Otgruzka kamchiliklari — eskalatsiya", e.getValue(), head, tail,
                        "otgruzka-eskalatsiya-" + (kassa == null ? 0 : kassa) + "-" + LocalDateTime.now(cfg.zone()).format(FDF));
                notifier.sendReport(uz.kassa.service.NotifySwitches.OT_ESKALATSIYA, heads, report, null);
            }
            audit.log(null, "OTG_KAMCHILIK_ESKALATSIYA", "kassa", kassa, e.getValue().size() + " ta -> rahbar");
        }
        for (var e : st2.entrySet()) {
            for (Shipment s : e.getValue()) {
                s.setIssuesEscalated2At(now); repo.save(s);
                if (!s.isSilent()) try { jarima.otgruzka(s, true); } catch (Exception ex) { log.warn("Jarima (otgruzka №{}): {}", s.getDocNo(), ex.getMessage()); }   // ⚖️ jarima.xato_payt=TUZATILMADI
            }
            Long kassa = e.getKey() < 0 ? null : e.getKey();
            if (sw.on(uz.kassa.service.NotifySwitches.OT_ESKALATSIYA)) {
                String head = "❌ <b>TUZATILMADI — otgruzka kamchiliklari " + cfg.esc2Min()
                        + " daqiqadan beri ochiq</b> — " + esc(kassa == null ? "otdel bog'lanmagan" : notifier.kassaName(kassa));
                String tail = "Xodim ham, otdel rahbari ham tuzatmadi.";
                var report = escalationReport("Otgruzka kamchiliklari — tuzatilmadi", e.getValue(), head, tail,
                        "otgruzka-tuzatilmadi-" + (kassa == null ? 0 : kassa) + "-" + LocalDateTime.now(cfg.zone()).format(FDF));
                notifier.sendReport(uz.kassa.service.NotifySwitches.OT_ESKALATSIYA, notifier.escalation(kassa), report, null);
            }
            audit.log(null, "OTG_KAMCHILIK_TUZATILMADI", "kassa", kassa, e.getValue().size() + " ta -> admin");
        }
    }

    /** Eskalatsiya xabari qatorlari: xodim kesimida otgruzkalar. */
    private String escalationLines(List<Shipment> list) {
        Map<String, List<Shipment>> byOwner = new LinkedHashMap<>();
        for (Shipment s : list) {
            String who = s.getOwnerUserId() != null ? notifier.userName(s.getOwnerUserId())
                    : (s.getOwnerName().isBlank() ? "noma'lum xodim" : s.getOwnerName());
            byOwner.computeIfAbsent(who, k -> new ArrayList<>()).add(s);
        }
        StringBuilder sb = new StringBuilder();
        int n = 0;
        for (var e : byOwner.entrySet()) {
            sb.append("\uD83D\uDC64 <b>").append(esc(e.getKey())).append("</b> — ").append(e.getValue().size()).append(" ta\n");
            for (Shipment s : e.getValue()) {
                if (++n > 25) { sb.append("… yana ").append(list.size() - 25).append(" ta\n"); return sb.toString(); }
                sb.append("  • №").append(esc(s.getDocNo())).append(" · ").append(esc(s.getAgentName()))
                  .append(" · ").append(fmt(s.remain())).append(" · ").append(issueLabels(s)).append("\n");
            }
        }
        return sb.toString();
    }

    /**
     * Xodimga tegishli (ega yoki Масъул) kamchilikli otgruzkalar — Telegram ulanganda bir marta yuborish uchun.
     * Jim statuslar chiqarib tashlanadi. Bo'sh bo'lsa null.
     */
    public ReportDispatcher.Report pendingIssuesReport(AppUser u) {
        List<Shipment> list = new ArrayList<>(repo.findByIssuesNotAndOwnerUserIdOrderByMomentDesc("", u.getId()));
        for (Shipment s : repo.findByIssuesNotAndMasulUserIdOrderByMomentDesc("", u.getId()))
            if (list.stream().noneMatch(x -> x.getId().equals(s.getId()))) list.add(s);
        list.removeIf(s -> cfg.isQuietState(s.getState()));
        return list.isEmpty() ? null : issuesReport(list, null, "kamchilikli-otgruzkalar-" + u.getId() + "-" + LocalDateTime.now(cfg.zone()).format(FDF));
    }

    private String issuesMessage(List<Shipment> list) {
        list.sort(Comparator.comparing((Shipment s) -> s.getMoment() == null ? LocalDateTime.MIN : s.getMoment()).reversed());
        StringBuilder sb = new StringBuilder("📦 <b>Otgruzkalarda kamchilik bor</b> — " + list.size() + " ta ("
                + issueSummary(list) + ")\n");
        int n = 0;
        for (Shipment s : list) {
            if (++n > 20) { sb.append("… yana ").append(list.size() - 20).append(" ta\n"); break; }
            sb.append(n).append(". №").append(esc(s.getDocNo())).append(" · ").append(esc(s.getAgentName()))
              .append(" · ").append(fmt(s.remain())).append(" · ").append(issueLabels(s)).append("\n");
        }
        sb.append("\nMoySklad'da otgruzkani ochib to'ldiring: «Тўлов муддати» — mijoz qachon to'laydi"
                + (cfg.ruleOn("O2") ? ", «Масъул»" : "") + ". Bot o'zi tekshiradi.\n"
                + "Ro'yxat: 🤝 КОНТРАГЕНТ → ⚠️ Хатолар → 📦 Otgruzkalar");
        return sb.toString();
    }


    /** "muddat 12 · telefon 3" ko'rinishida. */
    public static String issueSummary(List<Shipment> list) {
        Map<String, Integer> c = new LinkedHashMap<>();
        for (Shipment s : list) for (String code : s.issueList()) c.merge(code, 1, Integer::sum);
        List<String> parts = new ArrayList<>();
        for (var e : c.entrySet()) parts.add(issueShort(e.getKey()) + " " + e.getValue());
        return String.join(" · ", parts);
    }

    /** Otgruzka bilan render: O7 matni to'lov bog'langan-bog'lanmaganini ko'rsatadi. */
    public static String issueLabels(Shipment s) {
        return String.join(", ", s.issueList().stream()
                .map(c -> "O7".equals(c) ? (s.getPaymentsN() > 0 ? "💳 to'lov bog'langan, o'tkazilmagan" : "💳 to'lov bog'lanmagan") : issueShort(c))
                .toList());
    }


    public static String issueShort(String code) {
        return switch (code) {
            case "O1" -> "❗ muddat yo'q";
            case "O2" -> "👔 Масъул yo'q";
            case "O3" -> "🏷 status yo'q";
            case "O4" -> "💬 izoh yo'q";
            case "O5" -> "📞 kontragent telefoni yo'q";
            case "O6" -> "↩️ qaytarish hujjati yo'q";
            case "O7" -> "💳 to'lov bog'lanmagan";
            default -> code;
        };
    }

    /** issueLabels() kabi, lekin emojisiz — rasm jadvali uchun (headless shrift emoji chizmaydi). */
    private static String issueLabelsPlain(Shipment s) {
        return String.join(", ", s.issueList().stream()
                .map(c -> "O7".equals(c) ? (s.getPaymentsN() > 0 ? "to'lov bog'langan, o'tkazilmagan" : "to'lov bog'lanmagan") : issueShortPlain(c))
                .toList());
    }


    private static String issueShortPlain(String code) {
        return switch (code) {
            case "O1" -> "muddat yo'q";
            case "O2" -> "Масъул yo'q";
            case "O3" -> "status yo'q";
            case "O4" -> "izoh yo'q";
            case "O5" -> "kontragent telefoni yo'q";
            case "O6" -> "qaytarish hujjati yo'q";
            case "O7" -> "to'lov bog'lanmagan";
            default -> code;
        };
    }


    /** Kamchilikli otgruzkalar: kassir — o'ziniki (+ Масъул, + rahbar bo'lgan otdeli); bux/SA — hammasi. */
    public List<Shipment> visibleIssuesFor(AppUser u, Long kassaFilter) {
        List<Shipment> all;
        if (u.getRole() == Role.SUPERADMIN || u.getRole() == Role.BUXGALTER) {
            all = kassaFilter == null ? repo.findByIssuesNotOrderByMomentDesc("")
                    : repo.findByIssuesNotAndKassaIdOrderByMomentDesc("", kassaFilter);
        } else {
            all = new ArrayList<>(repo.findByIssuesNotAndOwnerUserIdOrderByMomentDesc("", u.getId()));
            for (Shipment s : repo.findByIssuesNotAndMasulUserIdOrderByMomentDesc("", u.getId()))
                if (all.stream().noneMatch(x -> x.getId().equals(s.getId()))) all.add(s);
            for (Long k : notifier.headOf(u))
                for (Shipment s : repo.findByIssuesNotAndKassaIdOrderByMomentDesc("", k))
                    if (all.stream().noneMatch(x -> x.getId().equals(s.getId()))) all.add(s);
            if (kassaFilter != null) all.removeIf(s -> !kassaFilter.equals(s.getKassaId()));
        }
        return all;
    }

    /* ==================== UI / QO'LDA ==================== */

    /** Foydalanuvchi ko'radigan qarzlar: kassir — o'ziniki (+ rahbar bo'lgan otdeli); bux/SA — hammasi. */
    /** Status bo'yicha filtr bilan (null — hammasi). */
    public List<Shipment> visibleFor(AppUser u, Long kassaFilter, String state) {
        List<Shipment> all = visibleFor(u, kassaFilter);
        if (state == null || state.isBlank()) return all;
        String key = MoySkladClient.normAttr(state);
        return all.stream().filter(s -> MoySkladClient.normAttr(s.getState()).equals(key)).toList();
    }

    /** Kontragent turi filtri: 0 — hammasi, 1 — Юр. лицо, 2 — ИП, 3 — Физ. лицо. */
    public static final String[] TYPE_KEYS = {"", "legal", "entrepreneur", "individual"};

    public static String typeLabel(String companyType) {
        if (companyType == null) return "";
        if (companyType.startsWith("legal")) return "🏢 Юр. лицо";
        if (companyType.startsWith("entrepreneur")) return "🧑‍💼 ИП";
        if (companyType.startsWith("individual")) return "👤 Физ. лицо";
        return "";
    }

    public static boolean typeMatches(Shipment s, int type) {
        if (type <= 0 || type >= TYPE_KEYS.length) return true;
        return s.getAgentType().startsWith(TYPE_KEYS[type]);
    }

    public static long countType(List<Shipment> list, int type) {
        return list.stream().filter(s -> typeMatches(s, type)).count();
    }


    /** Ro'yxatdagi statuslar — soni bo'yicha kamayib (Перечисление, Карз, Накд …). */
    public static List<String> distinctStates(List<Shipment> list) {
        Map<String, Integer> c = new LinkedHashMap<>();
        for (Shipment s : list) c.merge(s.getState().isBlank() ? "—" : s.getState(), 1, Integer::sum);
        List<Map.Entry<String, Integer>> es = new ArrayList<>(c.entrySet());
        es.sort((a, b) -> b.getValue() - a.getValue());
        return es.stream().map(Map.Entry::getKey).toList();
    }

    public static long countState(List<Shipment> list, String state) {
        String key = MoySkladClient.normAttr(state.equals("—") ? "" : state);
        return list.stream().filter(s -> MoySkladClient.normAttr(s.getState()).equals(key)).count();
    }

    public boolean isQuietState(String state) { return cfg.isQuietState(state); }

    /** Barcha qarzdagi statuslar (sozlama ekrani uchun). */
    public List<String> allDebtStates() {
        return distinctStates(repo.findByControlStatusOrderByDueAtAscMomentAsc(Shipment.Status.QARZ));
    }

    public List<Shipment> visibleFor(AppUser u, Long kassaFilter) {
        List<Shipment> all;
        if (u.getRole() == Role.SUPERADMIN || u.getRole() == Role.BUXGALTER) {
            all = kassaFilter == null ? repo.findByControlStatusOrderByDueAtAscMomentAsc(Shipment.Status.QARZ)
                    : repo.findByControlStatusAndKassaIdOrderByDueAtAscMomentAsc(Shipment.Status.QARZ, kassaFilter);
        } else {
            all = new ArrayList<>(repo.findByControlStatusAndOwnerUserIdOrderByDueAtAscMomentAsc(Shipment.Status.QARZ, u.getId()));
            for (Shipment s : repo.findByControlStatusAndMasulUserIdOrderByDueAtAscMomentAsc(Shipment.Status.QARZ, u.getId()))
                if (all.stream().noneMatch(x -> x.getId().equals(s.getId()))) all.add(s);
            for (Long k : notifier.headOf(u))
                for (Shipment s : repo.findByControlStatusAndKassaIdOrderByDueAtAscMomentAsc(Shipment.Status.QARZ, k))
                    if (all.stream().noneMatch(x -> x.getId().equals(s.getId()))) all.add(s);
            if (kassaFilter != null) all.removeIf(s -> !kassaFilter.equals(s.getKassaId()));
        }
        all.sort(Comparator.comparing((Shipment s) -> s.getDueAt() == null ? LocalDate.MAX : s.getDueAt())
                .thenComparing(s -> s.getMoment() == null ? LocalDateTime.MIN : s.getMoment()));
        return all;
    }

    public boolean canSee(AppUser u, Shipment s) {
        if (u.getRole() == Role.SUPERADMIN || u.getRole() == Role.BUXGALTER) return true;
        if (u.getId().equals(s.getOwnerUserId()) || u.getId().equals(s.getMasulUserId())) return true;
        return s.getKassaId() != null && notifier.isHead(u, s.getKassaId());
    }

    public Optional<Shipment> find(long id) { return repo.findById(id); }

    public long debtCount() { return repo.countByControlStatus(Shipment.Status.QARZ); }

    public long debtSum() {
        long t = 0;
        for (Shipment s : repo.findByControlStatusOrderByDueAtAscMomentAsc(Shipment.Status.QARZ)) t += s.remain();
        return t;
    }


    /**
     * 🔄 MoySklad'dan qayta o'qib qo'llash (UI). false — hujjat topilmadi. verify_only — hech narsa qilinmaydi (true;
     * UI {@link #verifyOnly()} bilan oldindan tekshirib «⚠️ verify_only rejimi» deydi).
     */
    public boolean refresh(Shipment s) {
        if (cfg.verifyOnly()) return true;
        lock.lock();
        try { return refreshLocked(s); } finally { lock.unlock(); }
    }

    private boolean refreshLocked(Shipment s) {
        MsDemand d = msClient.fetchDemand(s.getMsId());
        if (d == null) { cancel(s, "MoySklad'da o'chirilgan", false); return false; }
        apply(d, false, null, false);
        // Q3: null — o'qilmadi, tegilmaydi; Q8 tuzatish tugamaguncha balans chegarasi/yopilishi yo'q
        if (s.getControlStatus() == Shipment.Status.QARZ && s.getAgentMsId() != null && !fixPending())
            applyBalance(s.getAgentMsId(), msClient.fetchAgentBalanceSom(s.getAgentMsId()), false);
        return true;
    }


    /**
     * ✅ Yopish (T8): avval MoySklad balansi qayta o'qiladi — to'langan bo'lsa yopiladi (bux/SA).
     * Aks holda faqat SuperAdmin sabab bilan. Natija: "OK" | "NEED_REASON:<balans>" | "DENIED:<balans>" | "GONE" |
     * "VERIFY_ONLY" (test bot — hech narsa qilinmadi).
     */
    public String closeManual(Shipment s, AppUser by, String reason) {
        if (cfg.verifyOnly()) return VERIFY_ONLY;
        lock.lock();
        try { return closeManualLocked(s, by, reason); } finally { lock.unlock(); }
    }

    private String closeManualLocked(Shipment s, AppUser by, String reason) {
        MsDemand d = msClient.fetchDemand(s.getMsId());
        if (d == null) { cancel(s, "MoySklad'da o'chirilgan", false); return "GONE"; }
        apply(d, false, null, false);
        Shipment cur = repo.findById(s.getId()).orElse(s);
        if (cur.getControlStatus() != Shipment.Status.QARZ) return "OK";
        // Q8 tuzatish tugamaguncha balans o'qilmaydi (chegara/BALANS yopilishi yo'q) — faqat qo'lda QOLDA, sabab bilan
        Long bal = cur.getAgentMsId() == null || fixPending() ? null : msClient.fetchAgentBalanceSom(cur.getAgentMsId());
        if (bal != null) {
            applyBalance(cur.getAgentMsId(), bal, false, cur);   // Q3: balans qoplagan (cap 0) qator BALANS bilan yopiladi
            if (cur.getControlStatus() != Shipment.Status.QARZ) return "OK";
        }
        String b = bal == null ? "?" : fmt(bal);
        if (by.getRole() != Role.SUPERADMIN) return "DENIED:" + b;
        if (reason == null || reason.isBlank()) return "NEED_REASON:" + b;
        close(cur, reason.trim(), by, true, Shipment.CloseKind.QOLDA, true);
        return "OK";
    }


    /* ==================== MATN ==================== */

    /** Otgruzka kartasi (xabar va bo'lim uchun), TZ: xodim/klient/telefon/№/komentariya + summa, muddat, havola. */
    public String render(Shipment s, boolean full) {
        LocalDate today = LocalDate.now(cfg.zone());
        StringBuilder sb = new StringBuilder();
        sb.append("👤 Xodim: <b>").append(esc(ownerLabel(s))).append("</b>");
        if (s.getKassaId() != null) sb.append(" · ").append(esc(notifier.kassaName(s.getKassaId())));
        sb.append("\n🏢 Klient: <b>").append(esc(s.getAgentName())).append("</b>")
          .append(s.getAgentType().isBlank() ? "" : " · " + typeLabel(s.getAgentType())).append("\n");
        sb.append("📞 Telefon: ").append(s.getAgentPhone().isBlank() ? "—" : esc(s.getAgentPhone())).append("\n");
        sb.append("📦 Otgruzka: <b>№").append(esc(s.getDocNo())).append("</b>");
        if (s.getMoment() != null) sb.append(" · ").append(s.getMoment().format(DTF));
        if (!s.getState().isBlank()) sb.append(" · ").append(esc(s.getState()));
        sb.append("\n💰 Summa: <b>").append(fmt(s.getSum())).append("</b> · To'langan: ").append(fmt(s.getPayedSum()))
          .append(" · Qoldiq: <b>").append(fmt(s.remain())).append("</b> so'm\n");
        if (s.getAgentBalance() != null)
            sb.append("📊 Kontragent balansi: <b>").append(s.getAgentBalance() < 0 ? "−" : "")
              .append(fmt(Math.abs(s.getAgentBalance()))).append("</b> so'm\n");
        sb.append("📅 To'lov muddati: ").append(s.getDueAt() == null
                ? "❗ <b>kiritilmagan</b> — MoySklad'da «Тўлов муддати»ni to'ldiring"
                : "<b>" + s.getDueAt().format(DF) + "</b> — " + dueLabel(s, today)).append("\n");
        sb.append("👔 Масъул: ").append(s.getMasul().isBlank() ? "—" : esc(s.getMasul())).append("\n");
        sb.append("💬 Komentariya: ").append(s.getComment() == null || s.getComment().isBlank() ? "—" : esc(s.getComment()));
        if (!s.getIssues().isEmpty())
            sb.append("\n⚠️ Kamchilik: ").append(issueLabels(s)).append(" — MoySklad'da to'ldiring");
        if (full && s.getDebtSince() != null)
            sb.append("\n🕒 Qarzda: ").append(s.daysSinceMoment(cfg.zone())).append(" kun");
        return sb.toString();
    }

    public InlineKeyboardMarkup kb(Shipment s) {
        List<InlineKeyboardButton> row = new ArrayList<>();
        row.add(ControlNotifier.urlBtn("🔗 Otgruzka", ControlNotifier.MS_DEMAND_URL + s.getMsId()));
        if (s.getAgentMsId() != null)
            row.add(ControlNotifier.urlBtn("🔗 Kontragent", ControlNotifier.MS_AGENT_URL + s.getAgentMsId()));
        return inline(List.of(row));
    }

    public String ownerLabel(Shipment s) {
        if (s.getOwnerUserId() != null) return notifier.userName(s.getOwnerUserId());
        return s.getOwnerName().isBlank() ? "noma'lum" : s.getOwnerName();
    }

    public static String dueLabel(Shipment s, LocalDate today) {
        if (s.getDueAt() == null) return "❗ muddat yo'q";
        long left = ChronoUnit.DAYS.between(today, s.getDueAt());
        if (left > 0) return "⏳ " + left + " kun qoldi";
        if (left == 0) return "❗ BUGUN";
        return "⚠️ " + (-left) + " kun O'TDI";
    }

    public static String statusLabel(Shipment.Status st) {
        return switch (st) {
            case KUTILMOQDA -> "⏳ kutilmoqda";
            case TOLANGAN -> "✅ to'langan";
            case QARZ -> "🧾 QARZ";
            case YOPILDI -> "✅ yopildi";
            case BEKOR -> "🚫 bekor";
        };
    }
}
