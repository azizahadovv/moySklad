package uz.kassa.service.adesk;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import uz.kassa.bot.Sender;
import uz.kassa.domain.AppUser;
import uz.kassa.domain.Role;
import uz.kassa.repo.AppUserRepo;
import uz.kassa.service.NotifySwitches;
import uz.kassa.service.adesk.AdeskHttp.AdeskException;
import uz.kassa.webapp.ExcelReportService;

import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static uz.kassa.bot.Keyboards.btn;
import static uz.kassa.bot.Keyboards.inline;
import static uz.kassa.bot.Keyboards.irow;
import static uz.kassa.bot.TextUtil.esc;

/**
 * 📒 Adesk integratsiyasini yurituvchi (docs/ADESK.md §6). O'z oqimida ishlaydi — Spring scheduler 1 oqimli,
 * birinchi to'liq yuklash (minglab kontragent/tovar) uni soatlab band qilmasin.
 *  • har {@link AdeskConfig#intervalMin()} daqiqada — inkremental sinxron (MoySklad'da o'zgarganlar);
 *  • har kuni {@link AdeskConfig#reportTime()} da — to'liq sinxron + solishtirish + hisobot (Telegram + Excel);
 *  • paneldan qo'lda: sinxron / to'liq sinxron / solishtirish / to'xtatish.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class AdeskRunner {

    private final AdeskConfig cfg;
    private final AdeskSyncService sync;
    private final AdeskCheckService check;
    private final Sender sender;
    private final AppUserRepo userRepo;
    private final NotifySwitches sw;
    private final ExcelReportService excel;
    private final AdeskCleanupService cleanup;
    /** 💳 Qarz korrektirovkalari. Konstruktorda emas: testlar 8 argumentli konstruktorni ishlatadi. */
    private AdeskDebtService debts;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setDebts(AdeskDebtService d) { this.debts = d; }

    /** 🧰 Xizmat xarajatlari — majburiyatlardan keyin (priyomka Adesk'da turgan bo'lishi kerak). */
    private AdeskServiceCostService serviceCosts;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setServiceCosts(AdeskServiceCostService s) { this.serviceCosts = s; }

    /** 📦 Списание va оприходование. */
    private AdeskStockDocService stockDocs;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setStockDocs(AdeskStockDocService s) { this.stockDocs = s; }

    /** 🏁 Boshlang'ich sonlar — ombor hujjatlaridan oldin. */
    private AdeskBatchService batches;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setBatches(AdeskBatchService s) { this.batches = s; }

    /** 🟰 Tenglik — hammasidan keyin: qarz va ombor yozuvlarining foyda tomoni. */
    private AdeskLevelService level;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setLevel(AdeskLevelService s) { this.level = s; }

    private final ScheduledExecutorService exec = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "adesk");
        t.setDaemon(true);
        return t;
    });
    private final AtomicBoolean busy = new AtomicBoolean(false);
    private final AtomicBoolean queued = new AtomicBoolean(false);
    private final AtomicBoolean stop = new AtomicBoolean(false);
    private volatile AdeskRun current;
    private volatile long lastIncAt = 0;
    /** Oxirgi tezkor Adesk → MoySklad tekshiruvi (ms). */
    private volatile long lastRevAt = 0;
    private volatile String fatalSentKey = "";
    /** B3: jarayon boshlangandan keyingi birinchi tick'da catch-up tekshiruvi (bir marta). */
    private volatile boolean startupChecked = false;
    /** Kunlik to'liq sinxron yiqilgan payt — 30 daqiqadan keyin qayta uriniladi (har daqiqada emas). */
    private volatile long fullFailedAt = 0;
    private volatile long heartbeatAt = 0;
    static final long FULL_RETRY_MS = 30 * 60_000L, HEARTBEAT_MS = 5 * 60_000L;
    static final Duration CATCH_UP_AFTER = Duration.ofHours(24);

    @PostConstruct
    void start() { exec.scheduleWithFixedDelay(this::tick, 120, 60, TimeUnit.SECONDS); }

    @PreDestroy
    void shutdown() { closing = true; stop.set(true); exec.shutdownNow(); }

    /**
     * B3: jarayon yopilmoqda (docker stop / deploy / reboot). Shu paytda tugayotgan yurish holatni OK/STOPPED/FAILED ga o'zgartirmaydi —
     * RUNNING qoladi va keyingi yonishda catch-up (to'liq sinxron) bo'ladi.
     */
    private volatile boolean closing = false;

    /** Rejadagi yurish (har daqiqa). Paket ichida ochiq — test uchun. */
    void tick() {
        if (cfg.verifyOnly()) return;   // Q12: test botda Adesk sinxroni yo'q (o'z rejalovchisi — Jobs.gate qamramaydi)
        try {
            if (!cfg.enabled() || !cfg.hasToken()) return;
            if (cfg.hostGuard() != null) return;   // B2.1: bu mashina Adesk'ni boshqarmaydi (ADESK_HOST) — jim, sababi panelda
            LocalDateTime now = LocalDateTime.now(cfg.zone());
            if (!startupChecked) {   // B3: bot yondi — oldingi jarayon qanday tugagan?
                startupChecked = true;
                catchUpAlive = parseTime(cfg.get(AdeskConfig.HEARTBEAT).orElse(""));   // yangi belgi yozilishidan OLDIN
                catchUpWhy = catchUpReason(now, catchUpAlive);
            }
            heartbeat(now);
            // catch-up muvaffaqiyatli tugaguncha kutib turadi (token hali 401, tarmoq yo'q) — 30 daqiqada bir qayta
            if (catchUpWhy != null && System.currentTimeMillis() - fullFailedAt >= FULL_RETRY_MS) { catchUp(now); return; }
            String today = now.toLocalDate().toString();
            if (!now.toLocalTime().isBefore(cfg.reportTime()) && !today.equals(cfg.get(AdeskConfig.REPORT_SENT).orElse(""))
                    && System.currentTimeMillis() - fullFailedAt >= FULL_RETRY_MS) {
                // AUDIT 3.9-10: «yuborildi» belgisi faqat sinxron VA hisobot muvaffaqiyatidan keyin — jim o'lmasin, 30 daqiqadan keyin qayta
                AdeskRun r = doRun(true, null, true);
                if (r != null && succeeded(r) && r.reportSent) cfg.set(AdeskConfig.REPORT_SENT, today);
                else if (r != null) fullFailedAt = System.currentTimeMillis();
                return;
            }
            if (System.currentTimeMillis() - lastIncAt >= cfg.intervalMin() * 60_000L) { doRun(false, null, false); return; }
            if (cfg.reverse() && System.currentTimeMillis() - lastRevAt >= cfg.reverseIntervalMin() * 60_000L) doReverse();
        } catch (Throwable t) {
            log.warn("Adesk tick: {}", t.toString());
        }
    }

    /* ==================== panel uchun ==================== */

    public boolean running() { return busy.get() || queued.get(); }

    /** Joriy yurish holati (panel): bosqich va jarayon; ishlamayapti — null. */
    public String status() {
        AdeskRun r = current;
        if (r == null) return queued.get() ? "⏳ navbatda" : null;
        long sec = Duration.between(r.startedAt, LocalDateTime.now(cfg.zone())).toSeconds();
        return "⏳ " + (r.full ? "to'liq sinxron" : "sinxron") + " · " + r.stage + (r.progress.isBlank() ? "" : " · " + r.progress)
                + " · " + (sec / 60) + " daq " + (sec % 60) + " s";
    }

    /** Qo'lda ishga tushirish. false — allaqachon ishlayapti/navbatda. */
    public boolean requestRun(boolean full, long chatId) {
        if (running() || !queued.compareAndSet(false, true)) return false;
        exec.execute(() -> { queued.set(false); doRun(full, chatId, false); });
        return true;
    }

    public boolean requestCheck(long chatId) {
        if (running() || !queued.compareAndSet(false, true)) return false;
        exec.execute(() -> {
            queued.set(false);
            if (!busy.compareAndSet(false, true)) return;
            try { sendCheck(List.of(chatId), false); }
            catch (Exception e) { sender.send(chatId, "⚠️ Solishtirish bajarilmadi — " + esc(String.valueOf(e.getMessage()))); }
            finally { busy.set(false); }
        });
        return true;
    }

    /** 🧹 Ortiqcha yozuvlar ro'yxati (faqat o'qiydi): natija, Excel va tasdiq tugmalari chatga keladi. */
    public boolean requestCleanupPlan(long chatId, String confirmData, String backData) {
        return background(chatId, "ro'yxat", () -> {
            AdeskCleanupService.Plan p = cleanup.plan();
            if (p.blocked() != null) { sender.send(chatId, "⚠️ Ro'yxat tuzilmadi — " + esc(p.blocked())); return; }
            if (p.remove().isEmpty()) {
                sender.send(chatId, "✅ Adesk'da ortiqcha yozuv yo'q." + (p.keep().isEmpty() ? "" : "\nBog'lanmagan: " + p.keep().size() + " ta (MoySklad'da bor, tegilmaydi)."));
                return;
            }
            sender.sendDocument(chatId, excel.buildSheets(cleanup.sheets(p)), "adesk-ortiqcha-" + LocalDate.now(cfg.zone()) + ".xlsx", "🧹 Adesk: ortiqcha yozuvlar ro'yxati");
            sender.send(chatId, cleanup.previewText(p), inline(List.of(irow(btn("✅ Ha, o'chirilsin", confirmData + ":" + p.remove().size()), btn("❌ Yo'q", backData)))));
        });
    }

    /** Tasdiqdan keyin o'chirish: expected dan ko'p yozuv o'chirilmaydi. */
    public boolean requestCleanupRun(long chatId, int expected) {
        return background(chatId, "o'chirish", () -> {
            AdeskRun r = current;
            AdeskCleanupService.Outcome o = cleanup.execute(expected, stop::get, n -> { if (r != null) r.progress = n + "/" + expected; });
            sender.send(chatId, cleanup.resultText(o));
        });
    }

    /** Yagona «adesk» oqimida bajaradi: sinxron bilan bir vaqtda yurmaydi. */
    private boolean background(long chatId, String stage, Runnable job) {
        if (running() || !queued.compareAndSet(false, true)) return false;
        exec.execute(() -> {
            queued.set(false);
            if (!busy.compareAndSet(false, true)) return;
            stop.set(false);
            AdeskRun r = new AdeskRun(false, LocalDateTime.now(cfg.zone()), stop);
            r.stage = "🧹 " + stage;
            current = r;
            try { job.run(); }
            catch (Exception e) {
                log.warn("Adesk tozalash: {}", e.toString());
                sender.send(chatId, "⚠️ Bajarilmadi — " + esc(String.valueOf(e.getMessage())));
            }
            finally { current = null; busy.set(false); }
        });
        return true;
    }

    /**
     * 🤖 MCP tuzatishi: yagona «adesk» oqimida, sinxron bilan bir vaqtda emas. false — sinxron yoki boshqa ish band
     * (chaqiruvchi «band» deb javob beradi va keyin qayta urinadi). Xatoni ishning o'zi qayd qiladi.
     */
    public boolean requestJob(String stage, java.util.function.Consumer<AdeskRun> job) {
        if (running() || !queued.compareAndSet(false, true)) return false;
        exec.execute(() -> {
            queued.set(false);
            if (!busy.compareAndSet(false, true)) return;
            stop.set(false);
            AdeskRun r = new AdeskRun(false, LocalDateTime.now(cfg.zone()), stop);
            r.stage = "🤖 " + stage;
            current = r;
            try { job.accept(r); }
            catch (Exception e) { log.warn("Adesk MCP ({}): {}", stage, e.toString()); }
            finally { current = null; busy.set(false); }
        });
        return true;
    }

    public boolean requestStop() {
        if (current == null) return false;
        stop.set(true);
        return true;
    }

    /* ==================== B3: server o'chsa — o'zi tiklanish ==================== */

    /** Yurish muvaffaqiyatli tugadimi: xatosiz, ⏹ to'xtatilmagan, eskirgan baza himoyasi ishlamagan. */
    static boolean succeeded(AdeskRun r) { return r.fatal == null && !r.stopped() && !r.staleDb; }

    /** Tiriklik belgisi bo'yicha shundan uzun uzilish — oxirgi to'liq sinxron yangi bo'lsa ham catch-up (2026-11-29 user qarori). */
    static final Duration OUTAGE_CATCH_UP = Duration.ofHours(1);

    /**
     * Catch-up sababi: oldingi yurish RUNNING holatda qolgan (server o'chgan), server 1 soatdan uzun o'chiq bo'lgan (tiriklik belgisi)
     * yoki oxirgi to'liq sinxron 24 soatdan eski; null — kerak emas (qisqa uzilish — inkremental kursordan davom etadi).
     */
    String catchUpReason(LocalDateTime now, LocalDateTime lastAlive) {
        if (cfg.get(AdeskConfig.RUN_STATE).orElse("").startsWith("RUNNING")) return "oldingi yurish yarmida uzilgan";
        if (lastAlive != null && Duration.between(lastAlive, now).compareTo(OUTAGE_CATCH_UP) > 0) return "server 1 soatdan uzun o'chiq bo'lgan";
        LocalDateTime last = parseTime(cfg.get(AdeskConfig.LAST_FULL_OK).orElse(""));
        if (last == null || Duration.between(last, now).compareTo(CATCH_UP_AFTER) > 0) return "oxirgi to'liq sinxron 24 soatdan eski";
        return null;
    }

    /**
     * Bot yonganda darhol TO'LIQ sinxron: davr boshidan solishtiradi — o'tmaganni yaratadi, o'zgarganni to'g'rilaydi, o'chganni oladi
     * (dublikat himoyasi B2 bilan). Tugagach SuperAdmin'larga «Server N soat o'chiq edi — X yaratildi, Y to'g'rilandi».
     */
    /** Kutilayotgan catch-up sababi (null — kerak emas yoki bajarildi) va oldingi jarayonning oxirgi tiriklik vaqti. */
    private volatile String catchUpWhy;
    private volatile LocalDateTime catchUpAlive;
    private volatile boolean catchUpFailNotified;

    private void catchUp(LocalDateTime now) {
        String why = catchUpWhy;
        log.info("Adesk: bot yondi — {}, to'liq sinxron boshlanmoqda", why);
        AdeskRun r = doRun(true, null, false);
        if (r == null) return;
        String text;
        if (succeeded(r)) {
            text = catchUpText(catchUpAlive, now, why, r);
            catchUpWhy = null;
        } else {
            fullFailedAt = System.currentTimeMillis();
            if (catchUpFailNotified) return;   // har 30 daqiqalik urinishda takrorlanmaydi
            catchUpFailNotified = true;
            text = "⚠️ <b>Adesk: bot yondi, lekin to'liq sinxron bajarilmadi</b> — " + esc(String.valueOf(r.fatal != null ? r.fatal : "to'xtatildi"))
                    + "\n<i>Muvaffaqiyatgacha har 30 daqiqada qayta uriniladi.</i>";
        }
        if (!sw.on(NotifySwitches.ADESK_XATO)) return;
        for (AppUser u : userRepo.findByRoleAndActiveTrue(Role.SUPERADMIN))
            if (u.getTelegramId() != null && sw.allow(NotifySwitches.ADESK_XATO, u)) sender.send(u.getTelegramId(), text);
    }

    static String catchUpText(LocalDateTime lastAlive, LocalDateTime now, String why, AdeskRun r) {
        int made = r.get("tx.created") + r.get("tr.created") + r.get("cm.created") + r.get("tx.restored") + r.get("cm.restored");
        int fixed = r.get("tx.updated") + r.get("tx.fixed") + r.get("cm.updated") + r.get("tx.removed") + r.get("cm.removed")
                + r.get("tx.relinked") + r.get("tr.relinked") + r.get("cm.adopted");
        java.time.format.DateTimeFormatter f = java.time.format.DateTimeFormatter.ofPattern("dd.MM HH:mm");
        String down = lastAlive == null ? "Server qancha o'chiq bo'lgani noma'lum"
                : "Server " + human(Duration.between(lastAlive, now)) + " o'chiq edi";
        return "🔄 <b>" + down + "</b> — " + made + " ta yaratildi, " + fixed + " ta to'g'rilandi\n"
                + (lastAlive == null ? "" : lastAlive.format(f) + " – " + now.format(f) + "\n")
                + "<i>Sabab: " + esc(why) + ". To'liq sinxron davr boshidan solishtirdi.</i>";
    }

    /** «3 soat», «2 soat 15 daqiqa», «40 daqiqa». */
    static String human(Duration d) {
        long h = d.toHours(), m = d.toMinutesPart();
        return h > 0 ? h + " soat" + (m > 0 ? " " + m + " daqiqa" : "") : Math.max(1, d.toMinutes()) + " daqiqa";
    }

    /** Tiriklik belgisi (5 daqiqada bir yoziladi) — keyingi yonishda server qancha o'chiq bo'lganini hisoblash uchun. */
    private void heartbeat(LocalDateTime now) {
        if (System.currentTimeMillis() - heartbeatAt < HEARTBEAT_MS) return;
        heartbeatAt = System.currentTimeMillis();
        cfg.set(AdeskConfig.HEARTBEAT, now.withNano(0).toString());
    }

    private static LocalDateTime parseTime(String v) {
        try { return v == null || v.isBlank() ? null : LocalDateTime.parse(v.trim()); } catch (Exception e) { return null; }
    }

    /* ==================== yurish ==================== */

    /** Yurish; null — boshqa ish band. RUN_STATE: boshida RUNNING, oxirida OK / FAILED / STOPPED (B3). */
    private AdeskRun doRun(boolean full, Long chatId, boolean report) {
        if (!busy.compareAndSet(false, true)) return null;
        stop.set(false);
        AdeskRun r = new AdeskRun(full, LocalDateTime.now(cfg.zone()), stop);
        current = r;
        cfg.set(AdeskConfig.RUN_STATE, "RUNNING|" + r.startedAt.withNano(0));
        try {
            try {
                sync.run(r);
                if (debts != null) debts.corrections(r);
                if (serviceCosts != null) serviceCosts.afterSync(r);
                if (batches != null) batches.afterSync(r);
                if (stockDocs != null) stockDocs.afterSync(r);
                if (level != null) level.afterSync(r);
            } catch (AdeskException e) {
                r.fatal = e.getMessage();
                if (e.fatal && !e.hostGuard()) notifyFatal(e.getMessage());
                log.warn("Adesk sinxroni to'xtadi: {}", e.getMessage());
            } catch (Exception e) {
                r.fatal = String.valueOf(e.getMessage());
                log.warn("Adesk sinxroni yiqildi", e);
            } finally {
                lastIncAt = System.currentTimeMillis();
                current = null;
                if (!closing) {   // yopilish paytida RUNNING qoladi — keyingi yonishda catch-up
                    LocalDateTime end = LocalDateTime.now(cfg.zone()).withNano(0);
                    cfg.set(AdeskConfig.RUN_STATE, (succeeded(r) ? "OK|" : r.fatal == null && r.stopped() ? "STOPPED|" : "FAILED|") + end);
                    if (full && succeeded(r)) cfg.set(AdeskConfig.LAST_FULL_OK, end.toString());
                }
            }
            if (r.staleDb) notifyStale(r.fatal);
            if (!r.massDelete.isEmpty()) notifyMassDelete(r.massDelete);
            if (!r.msFixPending.isEmpty()) notifyMsFix(r.msFixPending);
            queueStaffEvents(r);
            if (!r.adjustmentsWritten.isEmpty()) notifyAdjustments(r.adjustmentsWritten);
            if (r.capital() != 0) notifyCapital(r);
            if (!r.levelWarnings.isEmpty()) notifyLevel(r.levelWarnings);
            String summary = summary(r);
            cfg.set(AdeskConfig.LAST_RUN, summary);
            if (chatId != null) sender.send(chatId, summary);
            else if (r.fatal == null && (r.get("tx.error") + r.get("cm.error") > 0 || full))
                log.info("Adesk: {}", summary.replace('\n', ' '));
            if (report && r.fatal == null) {   // yiqilsa — reportSent=false
                List<Long> to = recipients();
                AdeskCheckService.Result res = sendCheck(to, true);
                if (!to.isEmpty()) queueCatChanges();   // B8: statyani o'zgartirgan xodimga ham (🏷 xabari ro'yxatni tozalashidan oldin)
                sendCatChanges(to);
                r.reportSent = true;
                sendStaff(res);   // B8: o'z try'ida — xodim xabari yiqilsa ham kun «yuborildi»
            }
            else if (chatId != null && full && r.fatal == null) sendCheck(List.of(chatId), false);
        } catch (Exception e) {
            log.warn("Adesk yurishi: {}", e.toString());   // hisobot/xabar xatosi — sinxron natijasi (RUN_STATE) o'zgarmaydi
        } finally {
            busy.set(false);
        }
        return r;
    }

    /** Tezkor Adesk → MoySklad: faqat qo'lda kiritilganlar; natija faqat biror narsa yozilgan/tozalangan bo'lsa saqlanadi. */
    private void doReverse() {
        if (!busy.compareAndSet(false, true)) return;
        try {
            stop.set(false);
            AdeskRun r = new AdeskRun(false, LocalDateTime.now(cfg.zone()), stop);
            sync.reverseOnly(r);
            if (r.staleDb) { notifyStale(r.fatal); return; }
            if (r.get("ad.toMs") + r.get("tx.dupRemoved") + r.get("ad.edited") + r.get("ad.deleted") + r.get("ad.unposted") > 0) {
                cfg.set(AdeskConfig.LAST_RUN, summary(r));
                log.info("Adesk → MoySklad: {}", summary(r).replace('\n', ' '));
            }
        } catch (AdeskException e) {
            if (e.fatal && !e.hostGuard()) notifyFatal(e.getMessage());
            log.warn("Adesk → MoySklad to'xtadi: {}", e.getMessage());
        } catch (Exception e) {
            log.warn("Adesk → MoySklad: {}", e.toString());
        } finally {
            lastRevAt = System.currentTimeMillis();
            busy.set(false);
        }
    }

    /** B8: yurish voqealari (Adesk hujjati MoySklad'da qaytarildi, yangi korrektirovka) — kunlik hisobotgacha navbatda. */
    private void queueStaffEvents(AdeskRun r) {
        try {
            List<StaffIssue> add = new ArrayList<>();
            synchronized (r.staffEvents) { add.addAll(r.staffEvents); }
            synchronized (r.adjustmentsWritten) {
                for (AdeskRun.AdjNote a : r.adjustmentsWritten)
                    add.add(new StaffIssue(StaffIssue.MS_ADJ, null, null, a.account(), a.date(),
                            "MoySklad қолдиғида корректировка: " + (a.signedTiyin() < 0 ? "−" : "+") + uz.kassa.bot.TextUtil.fmtTiyin(Math.abs(a.signedTiyin()))
                                    + " сўм" + (a.number() == null || a.number().isBlank() ? " (сабаби номаълум)" : " · №" + a.number()),
                            "Сабабини текширинг: 01.09 дан олдинги ҳужжат ўзгарганми", false));
            }
            if (add.isEmpty()) return;
            cfg.set(AdeskConfig.STAFF_QUEUE, StaffIssue.append(cfg.get(AdeskConfig.STAFF_QUEUE).orElse(""), add));
        } catch (Exception e) {
            log.warn("Adesk: xodim voqealari navbatga yozilmadi: {}", e.toString());
        }
    }

    /** B5 statya o'zgarishlari → statyani o'zgartirgan xodimga (B8). */
    private void queueCatChanges() {
        try {
            List<StaffIssue> add = new ArrayList<>();
            for (AdeskSyncService.CatChange c : AdeskSyncService.parseCatChanges(cfg.get(AdeskConfig.CAT_CHANGES).orElse("")))
                add.add(new StaffIssue(StaffIssue.MS_CAT, c.entity() == null || c.entity().isBlank() ? null : c.entity(), c.msId(), c.number(), c.date(),
                        "MoySklad'да статья ўзгарди: " + c.from() + " → " + c.to(),
                        "Adesk'да статья ўзгармади — керак бўлса Adesk'да ўзгартиринг", false));
            if (!add.isEmpty()) cfg.set(AdeskConfig.STAFF_QUEUE, StaffIssue.append(cfg.get(AdeskConfig.STAFF_QUEUE).orElse(""), add));
        } catch (Exception e) {
            log.warn("Adesk: statya o'zgarishlari navbatga yozilmadi: {}", e.toString());
        }
    }

    /** B8: holat xatolari (solishtirishdan) + navbatdagi voqealar; muvaffaqiyatdan keyingina navbat tozalanadi. */
    private void sendStaff(AdeskCheckService.Result res) {
        if (staff == null) return;
        try {
            List<StaffIssue> all = new ArrayList<>(StaffIssue.parse(cfg.get(AdeskConfig.STAFF_QUEUE).orElse("")));   // voqealar birinchi
            if (res != null && res.issues() != null) all.addAll(res.issues());
            if (staff.notify(all)) cfg.set(AdeskConfig.STAFF_QUEUE, "");   // bugun yuborilgan / o'chiq — navbat saqlanadi
        } catch (Exception e) {
            log.warn("Adesk: xodim xatolari yuborilmadi: {}", e.toString());
        }
    }

    /** Solishtirish natijasi: matn + Excel. auto — kunlik hisobot (🔕 kaliti hisobga olinadi). */
    private AdeskCheckService.Result sendCheck(List<Long> chats, boolean auto) {
        AdeskCheckService.Result res = check.check();
        cfg.set(AdeskConfig.LAST_CHECK, LocalDateTime.now(cfg.zone()).format(java.time.format.DateTimeFormatter.ofPattern("dd.MM HH:mm")) + " · " + res.shortLine());
        byte[] xls = excel.buildSheets(res.sheets());
        String file = "adesk-solishtirish-" + LocalDate.now(cfg.zone()) + ".xlsx";
        for (Long c : chats) {
            sender.send(c, res.html());
            sender.sendDocument(c, xls, file, "📒 Adesk ↔ MoySklad — батафсил");
        }
        if (auto) log.info("Adesk kunlik solishtirish yuborildi: {} chat · {}", chats.size(), res.shortLine());
        return res;
    }

    /** B5: MoySklad'da o'zgargan statyalar — kunlik hisobot bilan bir marta, yuborilgach tozalanadi. */
    private void sendCatChanges(List<Long> chats) {
        List<AdeskSyncService.CatChange> list = AdeskSyncService.parseCatChanges(cfg.get(AdeskConfig.CAT_CHANGES).orElse(""));
        if (list.isEmpty() || chats.isEmpty()) return;   // oluvchi yo'q — ro'yxat keyingi hisobotgacha saqlanadi
        String text = catChangesText(list);
        for (Long c : chats) sender.send(c, text);
        cfg.set(AdeskConfig.CAT_CHANGES, "");
    }

    static final int CAT_CHANGES_SHOWN = 30;

    static String catChangesText(List<AdeskSyncService.CatChange> list) {
        java.time.format.DateTimeFormatter df = java.time.format.DateTimeFormatter.ofPattern("dd.MM");
        StringBuilder sb = new StringBuilder("🏷 <b>MoySklad'да статья ўзгарди</b> — ").append(list.size()).append(" та\n\n");
        int n = 0;
        for (AdeskSyncService.CatChange c : list) {
            if (++n > CAT_CHANGES_SHOWN) { sb.append("… яна ").append(list.size() - CAT_CHANGES_SHOWN).append(" та\n"); break; }
            sb.append("• №").append(esc(c.number())).append(" · ").append(c.date().format(df)).append(" · ")
                    .append(esc(c.from())).append(" → ").append(esc(c.to())).append('\n');
        }
        return sb.append("\n<i>Adesk'га кўчирилмади — Adesk'даги статья қолди. Керак бўлса Adesk'да қўлда ўзгартиринг.</i>").toString();
    }

    /** Kunlik hisobot oluvchilari: belgilangan chatlar + (🔕 ADESK_HISOBOT yoqiq bo'lsa) SuperAdmin/buxgalterlar. */
    private List<Long> recipients() {
        LinkedHashSet<Long> out = new LinkedHashSet<>(cfg.reportChats());
        if (sw.on(NotifySwitches.ADESK_HISOBOT))
            for (Role role : List.of(Role.SUPERADMIN, Role.BUXGALTER))
                for (AppUser u : userRepo.findByRoleAndActiveTrue(role))
                    if (u.getTelegramId() != null && sw.allow(NotifySwitches.ADESK_HISOBOT, u)) out.add(u.getTelegramId());
        return new ArrayList<>(out);
    }

    /** Token/obuna xatosi — SuperAdmin'larga kuniga bir marta. */
    private void notifyFatal(String msg) {
        String key = LocalDate.now(cfg.zone()) + "|" + msg;
        if (key.equals(fatalSentKey) || !sw.on(NotifySwitches.ADESK_XATO)) return;
        fatalSentKey = key;
        String text = "⚠️ <b>Adesk sinxroni to'xtadi</b> — " + esc(msg)
                + "\n\n<i>Tokenni tekshiring: ⚙️ Настройка → 🔗 MoySklad → 📒 Adesk → 🔑 Token.</i>";
        for (AppUser u : userRepo.findByRoleAndActiveTrue(Role.SUPERADMIN))
            if (u.getTelegramId() != null && sw.allow(NotifySwitches.ADESK_XATO, u)) sender.send(u.getTelegramId(), text);
    }

    /** Eskirgan baza — SuperAdmin'larga kuniga bir marta: avtomatik yurish jim to'xtab qolmasin. */
    private void notifyStale(String msg) {
        String key = LocalDate.now(cfg.zone()) + "|stale";
        if (key.equals(fatalSentKey) || !sw.on(NotifySwitches.ADESK_XATO)) return;
        fatalSentKey = key;
        for (AppUser u : userRepo.findByRoleAndActiveTrue(Role.SUPERADMIN))
            if (u.getTelegramId() != null && sw.allow(NotifySwitches.ADESK_XATO, u))
                sender.send(u.getTelegramId(), "⚠️ <b>Adesk sinxroni to'xtadi</b> — " + esc(msg));
    }

    private volatile String massSentKey = "";
    private volatile long massSentAt = 0;

    /**
     * B2.7: chegaradan ko'p o'chirish to'xtatildi — SuperAdmin'larga tasdiq so'rovi (🔕 «📒 Adesk xatosi»). Bir xil so'rov 6 soatda
     * bir marta (har 10 daqiqalik yurish takrorlamasin); son o'zgarsa — yangisi.
     */
    private void notifyMassDelete(Map<String, int[]> m) {
        StringBuilder key = new StringBuilder();
        new TreeMap<>(m).forEach((k, v) -> key.append(key.length() == 0 ? "" : ",").append(k).append('.').append(v[0]));
        if (key.toString().equals(massSentKey) && System.currentTimeMillis() - massSentAt < 6 * 3_600_000L) return;
        if (!sw.on(NotifySwitches.ADESK_XATO)) return;
        massSentKey = key.toString();
        massSentAt = System.currentTimeMillis();
        var kb = inline(List.of(irow(btn("✅ Ha, o'chirilsin", "a:addly:" + key), btn("❌ Yo'q", "a:addln"))));
        String text = massDeleteText(m);
        for (AppUser u : userRepo.findByRoleAndActiveTrue(Role.SUPERADMIN))
            if (u.getTelegramId() != null && sw.allow(NotifySwitches.ADESK_XATO, u)) sender.send(u.getTelegramId(), text, kb);
    }

    /** B8: xodim xatolari (bo'lmasa — yuborilmaydi; navbat saqlanadi). */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private AdeskStaffNotifier staff;

    private volatile String msFixSentKey = "";
    private volatile long msFixSentAt = 0;
    static final int MS_FIX_SHOWN = 10;

    /**
     * 2026-11-30 user: MoySklad'ni Adesk bo'yicha ommaviy qaytarish to'xtatildi — SuperAdmin'larga tasdiq: soni, 10 ta misol (№, eski → yangi),
     * to'liq ro'yxat Excel faylda. Bir xil so'rov 6 soatda bir marta.
     */
    private void notifyMsFix(List<AdeskRun.MsFix> list) {
        List<AdeskRun.MsFix> l;
        synchronized (list) { l = new ArrayList<>(list); }
        String key = AdeskReverseService.MS_FIX + "." + l.size();
        if (key.equals(msFixSentKey) && System.currentTimeMillis() - msFixSentAt < 6 * 3_600_000L) return;
        if (!sw.on(NotifySwitches.ADESK_XATO)) return;
        msFixSentKey = key;
        msFixSentAt = System.currentTimeMillis();
        var kb = inline(List.of(irow(btn("✅ Ha, qaytarilsin", "a:addly:" + key), btn("❌ Yo'q", "a:addln:" + AdeskReverseService.MS_FIX))));
        String text = msFixText(l);
        List<Object[]> rows = new ArrayList<>();
        for (AdeskRun.MsFix f : l) rows.add(new Object[]{f.number(), f.document(), String.join("; ", f.changes())});
        byte[] xls = excel.buildSheets(List.of(new uz.kassa.webapp.ExcelReportService.SheetDef("Qaytariladi",
                new String[]{"№", "Hujjat", "O'zgarish (MoySklad → Adesk)"}, rows)));
        String file = "adesk-ms-qaytarish-" + LocalDate.now(cfg.zone()) + ".xlsx";
        for (AppUser u : userRepo.findByRoleAndActiveTrue(Role.SUPERADMIN))
            if (u.getTelegramId() != null && sw.allow(NotifySwitches.ADESK_XATO, u)) {
                sender.send(u.getTelegramId(), text, kb);
                sender.sendDocument(u.getTelegramId(), xls, file, "📒 MoySklad'da qaytariladigan hujjatlar — to'liq ro'yxat");
            }
    }

    static String msFixText(List<AdeskRun.MsFix> l) {
        StringBuilder sb = new StringBuilder("⚠️ <b>MoySklad'da ko'p hujjat Adesk bo'yicha qaytarilishi kerak</b>\n\n")
                .append("Adesk'da kiritilgan, MoySklad'da o'zgartirilgan hujjatlar: <b>").append(l.size()).append("</b> ta.\n")
                .append("Tasdiqlanmaguncha MoySklad'da hech narsa o'zgarmaydi.\n━━━━━━━━━━━━━━━━━━━━\n");
        int i = 0;
        for (AdeskRun.MsFix f : l) {
            if (++i > MS_FIX_SHOWN) { sb.append("… yana ").append(l.size() - MS_FIX_SHOWN).append(" ta — to'liq ro'yxat faylda\n"); break; }
            sb.append("• №").append(esc(f.number())).append(" · ").append(esc(f.document())).append(" — ")
              .append(esc(String.join(", ", f.changes()))).append("\n");
        }
        sb.append("\n<i>Tasdiqlansa to'liq sinxron darhol boshlanadi va shu sondan ko'p bo'lmasa qaytaradi (tasdiq 2 soat amal qiladi).</i>\n\n")
          .append("Tasdiqlaysizmi?");
        return sb.toString();
    }

    /** B4 (2026-11-29 user qo'shimchasi): yangi korrektirovka yozildi — SuperAdmin'larga (🔕 «📒 Adesk xatosi»). */
    private void notifyCapital(AdeskRun r) {
        if (!sw.on(NotifySwitches.ADESK_XATO)) return;
        String text = "⚖️ <b>Adesk balansi</b>" + capitalText(r, cfg.start());
        for (AppUser u : userRepo.findByRoleAndActiveTrue(Role.SUPERADMIN))
            if (u.getTelegramId() != null && sw.allow(NotifySwitches.ADESK_XATO, u)) sender.send(u.getTelegramId(), text);
    }

    private void notifyLevel(List<String> l) {
        if (!sw.on(NotifySwitches.ADESK_XATO)) return;
        String text = levelText(l);
        for (AppUser u : userRepo.findByRoleAndActiveTrue(Role.SUPERADMIN))
            if (u.getTelegramId() != null && sw.allow(NotifySwitches.ADESK_XATO, u)) sender.send(u.getTelegramId(), text);
    }

    public static String levelText(List<String> l) {
        StringBuilder sb = new StringBuilder("⚠️ <b>Adesk balansi teng chiqmasligi mumkin</b>\n\n");
        for (String w : l.subList(0, Math.min(10, l.size()))) sb.append("• ").append(esc(w)).append("\n");
        if (l.size() > 10) sb.append("• yana ").append(l.size() - 10).append(" ta\n");
        return sb.append("\nBot bularni o'zi tuzata olmadi, tekshirib chiqing.").toString();
    }

    /** Davr boshidagi yozuv o'zgargan bo'lsa — nega va nima qilish kerakligi; o'zgarmagan bo'lsa bo'sh. */
    public static String capitalText(AdeskRun r, LocalDate start) {
        if (r.capital() == 0) return "";
        java.time.format.DateTimeFormatter f = java.time.format.DateTimeFormatter.ofPattern("dd.MM.yyyy");
        List<String> why = r.capitalWhy();
        StringBuilder sb = new StringBuilder("\n\n" + start.minusDays(1).format(f) + " sanali yozuvlar o'zgardi, Активы va Пассивы farqi taxminan <b>"
                + (r.capital() < 0 ? "−" : "+") + uz.kassa.bot.TextUtil.fmtTiyin(Math.abs(r.capital())) + "</b> so'mga siljiydi:\n");
        for (String w : why.subList(0, Math.min(5, why.size()))) sb.append("• ").append(esc(w)).append("\n");
        if (why.size() > 5) sb.append("• yana ").append(why.size() - 5).append(" ta\n");
        return sb.append("\nTenglash uchun: Adesk → Баланс → «Собрать заново», ").append(start.format(f)).append(" dan.").toString();
    }

    private void notifyAdjustments(List<AdeskRun.AdjNote> l) {
        if (!sw.on(NotifySwitches.ADESK_XATO)) return;
        String text = adjustmentText(l);
        for (AppUser u : userRepo.findByRoleAndActiveTrue(Role.SUPERADMIN))
            if (u.getTelegramId() != null && sw.allow(NotifySwitches.ADESK_XATO, u)) sender.send(u.getTelegramId(), text);
    }

    static String adjustmentText(List<AdeskRun.AdjNote> l) {
        java.time.format.DateTimeFormatter f = java.time.format.DateTimeFormatter.ofPattern("dd.MM.yyyy");
        StringBuilder sb = new StringBuilder("🧮 <b>Adesk: yangi korrektirovka</b>\n\n");
        synchronized (l) {
            for (AdeskRun.AdjNote a : l) {
                sb.append("• ").append(esc(a.account())).append(" · ").append(a.date().format(f)).append(" · <b>")
                  .append(a.signedTiyin() < 0 ? "−" : "+").append(uz.kassa.bot.TextUtil.fmtTiyin(Math.abs(a.signedTiyin()))).append("</b> — ")
                  .append(a.number() == null || a.number().isBlank()
                          ? "sababi noma'lum: 01.09 dan oldingi hujjat o'zgarganmi, tekshiring"
                          : "MoySklad korrektirovkasi №" + esc(a.number()))
                  .append("\n");
            }
        }
        sb.append("\n<i>MoySklad qoldig'i bilan hujjatlar orasidagi farq «Корректировка остатков» bo'lib Adesk'ka yozildi.</i>");
        return sb.toString();
    }

    static String massDeleteText(Map<String, int[]> m) {
        StringBuilder sb = new StringBuilder("⚠️ <b>Adesk: ko'p yozuv o'chirilishi kerak</b>\n\n");
        new TreeMap<>(m).forEach((k, v) -> sb.append("• ").append(uz.kassa.domain.AdeskLink.COMMIT.equals(k) ? "Otgruzka/priyomka" : "Operatsiyalar")
                .append(": <b>").append(v[0]).append("</b> ta (chegara ").append(v[1]).append(")\n"));
        sb.append("\nMoySklad'da yo'q yoki o'tkazilmagan deb topildi. O'chirish to'xtatildi — chala o'qilgan ro'yxat Adesk'ni bo'shatib yubormasin.\n")
          .append("<i>MoySklad'da haqiqatan o'chirilgan bo'lsa tasdiqlang: to'liq sinxron darhol boshlanadi va shu sondan ko'p bo'lmasa o'chiradi.</i>\n\n")
          .append("Tasdiqlaysizmi?");
        return sb.toString();
    }

    /* ==================== natija matni ==================== */

    String summary(AdeskRun r) {
        long sec = Duration.between(r.startedAt, LocalDateTime.now(cfg.zone())).abs().toSeconds();
        StringBuilder sb = new StringBuilder();
        String head = r.fatal != null ? "⚠️ <b>Sinxron to'xtadi</b> — " + esc(r.fatal)
                : r.stage.equals("to'xtatildi") ? "❌ <b>Sinxron to'xtatildi</b>"
                : "✅ <b>Sinxron tugadi</b>" + (r.full ? " (to'liq)" : "");
        sb.append(head).append(" · ").append(r.startedAt.format(java.time.format.DateTimeFormatter.ofPattern("dd.MM HH:mm")))
          .append(" · ").append(sec / 60).append(" daq ").append(sec % 60).append(" s\n");
        part(sb, r, "Yuridik shaxslar", "le.created", "yangi", "le.linked", "bog'landi");
        part(sb, r, "Hisoblar", "acc.created", "yangi", "acc.linked", "bog'landi", "acc.renamed", "nomi o'zgartirildi", "acc.opening", "qoldiq yangilandi",
                "acc.openingDiff", "qoldiq farqi (🧊 kerak)", "acc.openingShift", "qoldiq surildi");
        // 2026-12-03: korrektirovka hisoblagichlari avval xulosada yo'q edi — o'chirilgan yurish «O'zgarish yo'q» derdi
        part(sb, r, "Korrektirovka", "adj.created", "yangi", "adj.updated", "yangilandi", "adj.removed", "o'chirildi",
                "adj.restored", "tiklandi", "adj.fixed", "to'g'rilandi");
        part(sb, r, "Statyalar", "cat.created", "yangi", "cat.linked", "bog'landi");
        part(sb, r, "Kontragentlar", "ct.created", "yangi", "ct.linked", "bog'landi", "ct.updated", "yangilandi", "ct.error", "xato");
        part(sb, r, "Tovar/xizmat", "pr.created", "yangi", "pr.batch", "boshlang'ich partiya", "pr.linked", "bog'landi", "pr.updated", "yangilandi", "pr.error", "xato");
        part(sb, r, "Operatsiyalar", "tx.created", "yangi", "tx.updated", "yangilandi", "tx.relinked", "qayta bog'landi", "tx.removed", "o'chirildi",
                "tx.restored", "tiklandi", "tx.fixed", "to'g'rilandi", "tx.dupRemoved", "dublikat o'chirildi", "tx.error", "xato",
                "tx.rehashed", "izi yangilandi (B5)", "tx.catChanged", "MoySklad'da statya o'zgardi",
                "tx.agent", "kontragenti almashtirildi", "tx.agentError", "kontragenti almashmadi");
        part(sb, r, "Perevodlar", "tr.created", "yangi", "tr.relinked", "qayta bog'landi", "tr.oldRemoved", "eski qator o'chirildi",
                "tr.dropped", "bekor qilindi", "tr.fixed", "Adesk'da o'zgargani MoySklad bo'yicha tiklandi",
                "tr.msFixed", "MoySklad'da o'zgargani Adesk bo'yicha qaytarildi", "tr.error", "xato");
        part(sb, r, "Otgruzka/priyomka", "cm.created", "yangi", "cm.updated", "yangilandi", "cm.adopted", "bog'landi", "cm.removed", "o'chirildi", "cm.restored", "tiklandi", "cm.error", "xato");
        part(sb, r, "Qarz korrektirovkasi", "db.created", "yangi", "db.updated", "yangilandi", "db.removed", "o'chirildi", "db.error", "xato");
        part(sb, r, "Xizmat xarajati", "sc.created", "yangi", "sc.updated", "yangilandi", "sc.removed", "o'chirildi", "sc.error", "xato");
        part(sb, r, "Ombor hujjatlari", "st.created", "yangi", "st.updated", "yangilandi", "st.removed", "o'chirildi", "st.error", "xato");
        part(sb, r, "To'lov tuzatish", "pf.updated", "tuzatildi", "pf.error", "xato");
        part(sb, r, "Adesk'da qo'lda", "ad.manual", "operatsiya", "ad.toMs", "MoySklad'ga yozildi", "ad.transferToMs", "perevod", "ad.toMsError", "yozilmadi", "ad.manualTransfer", "o'tkazma",
                "ad.edited", "MoySklad'da tahrirlandi", "ad.deleted", "MoySklad korzinasiga", "ad.unposted", "проведение olib tashlandi",
                "ad.msFixed", "MoySklad'da o'zgargani Adesk bo'yicha qaytarildi");
        boolean any = sb.indexOf("•") >= 0;
        if (!any && r.fatal == null) sb.append("O'zgarish yo'q — hammasi bir xil.\n");
        synchronized (r.notes) {
            for (String n : r.notes.stream().limit(8).toList()) sb.append("ℹ️ ").append(esc(n)).append("\n");
        }
        return sb.toString().trim();
    }

    private static void part(StringBuilder sb, AdeskRun r, String title, String... kv) {
        List<String> ps = new ArrayList<>();
        for (int i = 0; i + 1 < kv.length; i += 2) {
            int n = r.get(kv[i]);
            if (n > 0) ps.add(n + " " + kv[i + 1]);
        }
        if (!ps.isEmpty()) sb.append("• ").append(title).append(": ").append(String.join(", ", ps)).append("\n");
    }
}
