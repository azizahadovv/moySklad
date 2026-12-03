package uz.kassa.service.adesk;

import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.*;

/**
 * 🤖 adesk_check uchun tekshiruv ishi (2026-12-03). {@link AdeskCheckService#check()} 1–3 daqiqa yuradi; avval MCP so'rovi uni kutib
 * qolardi va claude.ai «502 Bad Gateway» berardi. Endi:
 *  • tekshiruv fon ishida, bir vaqtda bitta (ish yurayotganda kelgan so'rovlar, refresh ham, o'shani kutadi);
 *  • so'rov ishni waitMs kutadi, ulgurmasa — result=null (preparing) va ish holati;
 *  • natija 10 daqiqa saqlanadi; xato ham 10 daqiqa qaytadi (o'zi qayta boshlanmaydi), refresh=true qayta boshlaydi;
 *  • maxRun dan uzoq yurgan ish bekor qilinadi — so'ragan odam «vaqt tugadi» xatosini oladi;
 *  • sinxron yurayotganda yangi tekshiruv boshlanmaydi (avvalgidek).
 * Holat xotirada — bot qayta ishga tushsa yo'qoladi.
 */
@Service
@Slf4j
public class AdeskCheckJob {

    public record State(Instant startedAt, Instant finishedAt, String error, boolean running) {}

    /** result == null — hali tayyor emas (preparing). */
    public record Outcome(AdeskCheckService.Result result, Instant builtAt, State state) {}

    static final Duration TTL = Duration.ofMinutes(10);

    private final AdeskCheckService check;
    private final AdeskRunner runner;
    private final ExecutorService bg = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "adesk-check");
        t.setDaemon(true);
        return t;
    });

    /** So'rov ishni shuncha kutadi (ms). */
    volatile long waitMs = 40_000;
    /** Ish shundan uzoq yursa — osilgan deb bekor qilinadi. */
    volatile Duration maxRun = Duration.ofMinutes(10);

    private static final class Run {
        final Instant startedAt = Instant.now();
        volatile Future<?> future;
        volatile AdeskCheckService.Result result;
        volatile Instant finishedAt;
        volatile String error;
        volatile boolean cancelled;
        boolean running() { return finishedAt == null; }
        State state() { return new State(startedAt, finishedAt, error, running()); }
    }

    private volatile Run run;

    public AdeskCheckJob(AdeskCheckService check, AdeskRunner runner) {
        this.check = check;
        this.runner = runner;
    }

    @PreDestroy
    void shutdown() { bg.shutdownNow(); }

    /** Oxirgi yoki joriy ishning holati; bo'lmasa null. */
    public State state() {
        Run j = run;
        return j == null ? null : j.state();
    }

    /** Tayyor natija, yoki result=null (ish yurmoqda). Xato yoki «vaqt tugadi» — IllegalStateException. */
    public Outcome get(boolean refresh) {
        Run j;
        synchronized (this) {
            j = run;
            if (j != null && j.running() && Duration.between(j.startedAt, Instant.now()).compareTo(maxRun) > 0) {
                j.cancelled = true;
                if (j.future != null) j.future.cancel(true);
                j.error = "vaqt tugadi (" + maxRun.toSeconds() + " s dan ortiq) — bekor qilindi";
                j.finishedAt = Instant.now();
                log.warn("Adesk tekshiruvi osilib qoldi — bekor qilindi");
            }
            boolean recent = j != null && !j.running() && Duration.between(j.finishedAt, Instant.now()).compareTo(TTL) <= 0;
            if (recent && !refresh) {
                if (j.error != null) throw new IllegalStateException("Tekshiruv bajarilmadi: " + j.error);
                return new Outcome(j.result, j.finishedAt, j.state());
            }
            if (j == null || !j.running()) {
                if (runner.running()) throw new IllegalStateException("Sinxron yurmoqda: " + runner.status() + " — tugagach qayta urining");
                j = start();
            }
        }
        try {
            j.future.get(waitMs, TimeUnit.MILLISECONDS);
        } catch (TimeoutException | CancellationException e) {
            return new Outcome(null, null, j.state());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new Outcome(null, null, j.state());
        } catch (ExecutionException e) {
            throw new IllegalStateException("Tekshiruv bajarilmadi: " + msg(e.getCause()));
        }
        if (j.error != null) throw new IllegalStateException("Tekshiruv bajarilmadi: " + j.error);
        return new Outcome(j.result, j.finishedAt, j.state());
    }

    private Run start() {
        Run j = new Run();
        run = j;
        j.future = bg.submit(() -> {
            try {
                AdeskCheckService.Result res = check.check();
                if (!j.cancelled) j.result = res;
            } catch (Throwable e) {   // Error ham — aks holda iz qolmaydi
                if (!j.cancelled) {
                    j.error = msg(e);
                    log.warn("Adesk tekshiruvi (MCP): {}", e.toString());
                }
            } finally {
                if (!j.cancelled) j.finishedAt = Instant.now();
            }
        });
        return j;
    }

    private static String msg(Throwable e) {
        return e == null ? "noma'lum xato" : e.getMessage() != null ? e.getMessage() : e.toString();
    }

    /** Testlar uchun: joriy ish tugashini kutadi. */
    void awaitBackground() throws Exception {
        Run j = run;
        if (j != null && j.future != null) j.future.get(2, TimeUnit.MINUTES);
    }
}
