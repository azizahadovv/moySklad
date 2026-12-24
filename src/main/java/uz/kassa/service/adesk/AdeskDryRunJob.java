package uz.kassa.service.adesk;

import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import uz.kassa.bot.Sender;
import uz.kassa.domain.AppUser;
import uz.kassa.domain.Role;
import uz.kassa.repo.AppUserRepo;
import uz.kassa.webapp.ExcelReportService;

import java.time.Instant;
import java.time.LocalDate;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * 🧪 DRY RUN fon ishi: bir vaqtda bitta, sinxron yurayotganda boshlanmaydi. Tugagach Excel SuperAdmin'larga Telegram'da yuboriladi,
 * natija xotirada (MCP adesk_dry_run qatorlarni sahifalab beradi). Hech narsa yozmaydi — {@link AdeskDryRunService} ga qarang.
 */
@Service
@Slf4j
public class AdeskDryRunJob {

    public record State(Instant startedAt, Instant finishedAt, String stage, String error, boolean running) {}

    private final AdeskDryRunService service;
    private final AdeskRunner runner;
    private final AdeskConfig cfg;
    private final ExcelReportService excel;
    private final Sender sender;
    private final AppUserRepo users;
    private final ExecutorService bg = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "adesk-dryrun");
        t.setDaemon(true);
        return t;
    });

    private volatile Instant startedAt, finishedAt;
    private volatile String stage = "", error;
    private volatile AdeskDryRunService.Result result;
    private volatile Future<?> future;

    public AdeskDryRunJob(AdeskDryRunService service, AdeskRunner runner, AdeskConfig cfg, ExcelReportService excel, Sender sender,
                          AppUserRepo users) {
        this.service = service; this.runner = runner; this.cfg = cfg; this.excel = excel; this.sender = sender; this.users = users;
    }

    @PreDestroy
    void shutdown() { bg.shutdownNow(); }

    public boolean running() { return startedAt != null && finishedAt == null; }

    public State state() {
        return startedAt == null ? null : new State(startedAt, finishedAt, stage, error, running());
    }

    /** Oxirgi tayyor natija (bo'lmasa null). */
    public AdeskDryRunService.Result result() { return result; }

    /** Yangi yurish. false — allaqachon yurmoqda. Sinxron yurayotgan bo'lsa — IllegalStateException. */
    public synchronized boolean start() {
        if (running()) return false;
        if (runner.running()) throw new IllegalStateException("Sinxron yurmoqda: " + runner.status() + " — tugagach qayta urining");
        startedAt = Instant.now();
        finishedAt = null;
        error = null;
        stage = "boshlanmoqda";
        future = bg.submit(() -> {
            try {
                AdeskDryRunService.Result r = service.run(s -> stage = s);
                result = r;
                send(r);
            } catch (Throwable e) {
                error = e.getMessage() != null ? e.getMessage() : e.toString();
                log.warn("Adesk DRY RUN: {}", e.toString());
            } finally {
                finishedAt = Instant.now();
                stage = "tugadi";
            }
        });
        return true;
    }

    private void send(AdeskDryRunService.Result r) {
        byte[] xls = excel.buildSheets(r.sheets());
        String file = "adesk-dry-run-" + LocalDate.now(cfg.zone()) + ".xlsx";
        String caption = "🧪 Adesk DRY RUN — ҳеч нарса ўзгартирилмади. " + r.rows().size() + " та қатор.";
        for (AppUser u : users.findByRoleAndActiveTrue(Role.SUPERADMIN))
            if (u.getTelegramId() != null) {
                try { sender.sendDocument(u.getTelegramId(), xls, file, caption); }
                catch (Exception e) { log.warn("Adesk DRY RUN: Excel yuborilmadi: {}", e.toString()); }
            }
    }
}
