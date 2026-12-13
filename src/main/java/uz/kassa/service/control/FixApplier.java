package uz.kassa.service.control;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import uz.kassa.domain.Shipment;
import uz.kassa.repo.ShipmentRepo;
import uz.kassa.service.AuditService;
import uz.kassa.service.NotifySwitches;
import uz.kassa.service.moysklad.MoySkladClient;
import uz.kassa.service.moysklad.MoySkladClient.MsDemand;
import uz.kassa.service.moysklad.MsAuthException;

import java.time.LocalDateTime;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static uz.kassa.bot.TextUtil.esc;
import static uz.kassa.bot.TextUtil.fmt;

/**
 * Q8 (qarz hisobini tuzatish, spec 2026-12-12): yangi build birinchi ishga tushganda ({@code control.fix.applied_at}
 * bo'sh) yangi qoidalar barcha {@code QARZ} qatorlarga XABARSIZ qo'llanadi:
 * (1) har qator otgruzkasi qayta o'qiladi va qaytarishlari majburiy yig'iladi (Q1/Q2/Q9 — {@code apply(..., force)});
 * (2) klientlar balansi bitta to'plam bilan o'qilib taqsimlanadi (Q3 — {@code applyBalance(..., silent)});
 * (3) kamchiliklar qayta baholanadi (Q6 — yangi O6/O7 «xabar qilingan» deb belgilanadi).
 * Shu vaqtda {@code ShipmentControlService.fixMode}: BALANS/QAYTARISH yopilishlari {@code closed_by_fix}, «✅ Qarz
 * to'landi» yo'q, jarima yo'q. Yakunda {@code applied_at} yoziladi va SuperAdmin'larga bitta jamlama.
 * <p>Uzilsa — {@code applied_at} yozilmaydi, keyingi tick qaytadan (qilingan ish takrorlanganda natija o'zgarmaydi,
 * jamlama bazadagi holatdan — bitta, to'liq):
 * <ul>
 *   <li>token/ruxsat (401/403) yoki balanslar umuman o'qilmadi — uzilish, chegaraga sanalmaydi (hech qachon «bo'sh»
 *       holda yakunlanmaydi);</li>
 *   <li>boshqa xato (429, 5xx) yoki balans qisman o'qildi — {@link #MAX_ATTEMPTS} ga sanaladi; chegaradan keyin
 *       o'qilmagan klientlar soni {@code max(5, o'qilganlarning 10%)} dan oshmasa — ularsiz yakunlanadi;</li>
 *   <li>{@link #ALERT_AFTER} ta tugamagan urinishdan keyin SuperAdmin'larga bitta «⚠️ Qarz hisobi tuzatilmadi».</li>
 * </ul>
 * Bot MoySklad'ga yozmaydi; so'rovlar ketma-ket (36/3 s darvozasi), balanslar to'plam bilan.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class FixApplier {

    /** run() natijasi: tick oddiy oqimni faqat ALREADY_DONE da davom ettiradi. */
    enum Result { PENDING, COMPLETED_NOW, ALREADY_DONE }

    /** Chegaraga sanaladigan tugamagan urinishlar soni, undan keyin o'qilmagan oz klientlarsiz yakunlanadi (≈20 daqiqa). */
    static final int MAX_ATTEMPTS = 10;
    /** Shuncha tugamagan urinishdan keyin SuperAdmin'larga bitta ogohlantirish. */
    static final int ALERT_AFTER = 3;

    private final ShipmentRepo repo;
    private final MoySkladClient ms;
    private final ControlConfig cfg;
    private final ControlNotifier notifier;
    private final AuditService audit;

    /** (2) natijasi: o'qilgan va qo'llanmay qolgan klientlar soni; qo'llanmaganlar id'lari (yakunda pending_agents). */
    private record Balances(int read, int missing, Set<String> missingIds) {}

    /** Servis qulfi ichida, {@code tickLocked} boshida chaqiriladi. */
    Result run(ShipmentControlService svc) {
        if (cfg.get(ControlConfig.FIX_APPLIED).isPresent()) return Result.ALREADY_DONE;
        List<Shipment> start = debts();
        if (cfg.get(ControlConfig.FIX_TOTAL_BEFORE).isEmpty())   // birinchi urinish — hech narsa o'zgarmasidan OLDIN
            cfg.set(ControlConfig.FIX_TOTAL_BEFORE, String.valueOf(total(start)));
        log.info("Qarz hisobini tuzatish (birinchi qo'llash): {} ta qarz qatori …", start.size());
        Balances b;
        svc.setFixMode(true);
        try {
            refreshDemands(svc);
            b = applyBalances(svc);
            for (Shipment s : debts()) {
                try { svc.updateIssues(s); }
                catch (RuntimeException e) { log.warn("Tuzatish: №{} kamchiliklari baholanmadi: {}", s.getDocNo(), e.getMessage()); }
            }
        } catch (MsAuthException e) {
            return failed(e.getMessage(), false);   // token/ruxsat — ulanish tiklanguncha, chegaraga sanalmaydi
        } catch (RuntimeException e) {
            return failed(e.getMessage(), true);
        } finally {
            svc.setFixMode(false);
        }
        if (b.missing() > 0) {
            // hech biri o'qilmadi — uzilish (401 bo'lsa ham to'plam alohida GET'larga o'tib bo'sh qaytadi): sanalmaydi
            if (b.read() == 0) return failed("kontragent balanslari o'qilmadi (bo'sh javob)", false);
            int attempts = counter(ControlConfig.FIX_ATTEMPTS) + 1;
            int tolerated = Math.max(5, b.read() / 10);
            if (attempts < MAX_ATTEMPTS || b.missing() > tolerated)
                return failed(b.missing() + " ta kontragent balansi o'qilmadi", true);
            log.warn("Tuzatish: {} ta kontragent balansi {} urinishda ham o'qilmadi (chegara {}) — ularsiz yakunlanadi "
                    + "(keyin birinchi o'qilgan balansi tuzatish sifatida — jim, closed_by_fix)", b.missing(), attempts, tolerated);
        }
        summarise(b.missingIds());
        return Result.COMPLETED_NOW;
    }


    /** Tugamagan urinish: hisoblagichlar, {@link #ALERT_AFTER} dan keyin bitta SuperAdmin ogohlantirishi. */
    private Result failed(String reason, boolean countAttempt) {
        if (countAttempt) cfg.set(ControlConfig.FIX_ATTEMPTS, String.valueOf(counter(ControlConfig.FIX_ATTEMPTS) + 1));
        int failures = counter(ControlConfig.FIX_FAILURES) + 1;
        cfg.set(ControlConfig.FIX_FAILURES, String.valueOf(failures));
        log.warn("Qarz hisobini tuzatish tugamadi ({}-urinish, keyingi tick qayta): {}", failures, reason);
        if (failures >= ALERT_AFTER && cfg.get(ControlConfig.FIX_ALERTED).isEmpty()) {
            cfg.set(ControlConfig.FIX_ALERTED, "1");
            notifier.send(NotifySwitches.OT_HISOB_TUZATISH, notifier.superadmins(),
                    "⚠️ <b>Qarz hisobi tuzatilmadi</b>\n\nUrinish: <b>" + failures + "</b> · sabab: <i>"
                            + esc(ShipmentControlService.cut(String.valueOf(reason), 150)) + "</i>\n"
                            + "<i>MoySklad ulanishini tekshiring; tuzatish keyingi tick'da qayta uriniladi</i>", null);
        }
        return Result.PENDING;
    }

    private int counter(String key) {
        try { return Integer.parseInt(cfg.get(key).orElse("0").trim()); }
        catch (NumberFormatException e) { return 0; }
    }


    /**
     * (1) Har QARZ qator otgruzkasi — qaytarishlar (returns bo'sh bo'lsa salesreturn so'rovi yo'q), to'lov, status.
     * returnsKey bor qator o'tkazib yuboriladi: uni shu build allaqachon o'qigan (oldingi uzilgan urinish yoki qatorda
     * qaytarish bor — oddiy oqim kalit bilan kuzatadi); V49 gacha bo'lgan barcha qatorlarda u bo'sh (null).
     * Token/ruxsat (MsAuthException, otgruzka yoki qaytarish o'qishida) va «HTTP 429» — uzilish (qolgani keyingi tick).
     * Qaytarishi o'qilmagan qator (boshqa xato) — yangilanmagan: qolganlari o'qiladi, lekin urinish yakunlanmaydi
     * (sanaladi, kaliti bo'sh qolgani uchun keyingi urinishda qayta o'qiladi). Otgruzkaning o'zi o'qilmasa yoki
     * qo'llanmasa — avvalgidek shu qator o'tkaziladi.
     */
    private void refreshDemands(ShipmentControlService svc) {
        int n = 0, unread = 0;
        for (Shipment s : debts()) {
            if (s.getReturnsKey() != null) continue;
            MsDemand d;
            try {
                d = ms.fetchDemand(s.getMsId());
            } catch (MsAuthException e) {
                throw e;
            } catch (RuntimeException e) {
                if (String.valueOf(e.getMessage()).contains("HTTP 429")) throw e;
                log.warn("Tuzatish: otgruzka №{} o'qilmadi: {}", s.getDocNo(), e.getMessage());
                continue;
            }
            if (d == null) continue;   // MoySklad'da o'chirilgan — oddiy oqim (balanceTick) bekor qiladi
            try {
                svc.apply(d, true, null, false, true);
                n++;
            } catch (MsAuthException e) {
                throw e;   // qaytarish o'qishida 401/403 — uzilish, chegaraga sanalmaydi
            } catch (ReturnSync.ReturnReadException e) {
                if (String.valueOf(e.getMessage()).contains("HTTP 429")) throw e;   // limit — qolgani keyingi tick
                unread++;
                log.warn("Tuzatish: otgruzka №{} qaytarishlari o'qilmadi: {}", s.getDocNo(), e.getMessage());
            } catch (RuntimeException e) {
                log.warn("Tuzatish: otgruzka №{} qo'llanmadi: {}", s.getDocNo(), e.getMessage());
            }
        }
        log.info("Tuzatish: {} ta otgruzka qayta o'qildi", n);
        if (unread > 0) throw new IllegalStateException(unread + " ta otgruzka qaytarishlari o'qilmadi");
    }


    /**
     * (2) Klient balanslari bitta to'plam bilan. Balansi to'plamda yo'q (429 qisman javob, o'qib bo'lmaydigan
     * kontragent) yoki applyBalance xato bergan klient — missing; ularning qatorlariga tegilmaydi.
     */
    private Balances applyBalances(ShipmentControlService svc) {
        Set<String> agents = new LinkedHashSet<>();
        for (Shipment s : debts())
            if (s.getAgentMsId() != null && !s.getAgentMsId().isBlank()) agents.add(s.getAgentMsId());
        if (agents.isEmpty()) return new Balances(0, 0, Set.of());
        Map<String, Long> balances = ms.fetchAgentBalancesSom(agents);   // xato → uzilish (run ushlaydi)
        int read = 0;
        Set<String> missing = new LinkedHashSet<>();
        for (String agent : agents) {
            Long bal = balances.get(agent);
            if (bal == null) { missing.add(agent); continue; }
            read++;
            try {
                svc.applyBalance(agent, bal, true);
            } catch (RuntimeException e) {
                missing.add(agent);
                log.warn("Tuzatish: kontragent {} balansi qo'llanmadi: {}", agent, e.getMessage());
            }
        }
        return new Balances(read, missing.size(), missing);
    }


    /**
     * Yakun: applied_at, SuperAdmin'larga spec Q8 jamlamasi, audit. Raqamlar bazadagi holatdan (uzilishlar sanaladi).
     * unreadAgents — balansi qo'llanmay qolgan klientlar: {@code control.fix.pending_agents} ga yoziladi (applied_at
     * dan OLDIN — oradagi uzilishda ham yo'qolmasin; bo'sh bo'lsa tozalanadi), keyin ularning birinchi o'qilgan
     * balansi tuzatish sifatida qo'llanadi (ShipmentControlService.applyBalance). Xabar matni spec bo'yicha o'zgarmas.
     */
    private void summarise(Set<String> unreadAgents) {
        int unread = unreadAgents.size();
        List<Shipment> debts = debts();
        List<Shipment> fixed = repo.findByClosedByFixTrue();
        long retN = 0, retSum = 0, balN = 0, balSum = 0, cutN = 0, cutSum = 0, after = 0, marked = 0;
        Set<Long> seen = new HashSet<>();
        for (List<Shipment> part : List.of(debts, fixed))
            for (Shipment s : part)
                if (seen.add(s.getId()) && s.getReturnSum() > 0) { retN++; retSum += s.getReturnSum(); }
        for (Shipment s : fixed)
            if (s.getControlStatus() == Shipment.Status.YOPILDI && s.getCloseKind() == Shipment.CloseKind.BALANS) {
                balN++;
                balSum += s.getUnlinkedSum();   // cap 0 bilan yopilganda = remain_doc
            }
        for (Shipment s : debts) {
            after += s.remain();
            long cut = s.remainDoc() - s.remain();   // = unlinked_sum
            if (cut > 0) { cutN++; cutSum += cut; }
            // birinchi qo'llash belgisi: uchala vaqt bir xil (oddiy oqimda eskalatsiya xabardan keyin keladi)
            if (!s.getIssues().isEmpty() && s.getIssuesNotifiedAt() != null
                    && s.getIssuesNotifiedAt().equals(s.getIssuesEscalatedAt())
                    && s.getIssuesNotifiedAt().equals(s.getIssuesEscalated2At())) marked++;
        }
        long before = after;
        try { before = Long.parseLong(cfg.get(ControlConfig.FIX_TOTAL_BEFORE).orElse(String.valueOf(after)).trim()); }
        catch (NumberFormatException ignored) { }

        cfg.set(ControlConfig.FIX_PENDING_AGENTS, String.join(",", unreadAgents));
        cfg.set(ControlConfig.FIX_APPLIED, LocalDateTime.now(cfg.zone()));   // xabardan OLDIN — qayta yuborilmasin
        cfg.set(ControlConfig.FIX_ATTEMPTS, "");
        cfg.set(ControlConfig.FIX_FAILURES, "");
        cfg.set(ControlConfig.FIX_ALERTED, "");
        log.info("Qarz hisobi tuzatildi: qaytarish {} ta / {}, balans {} ta / {}, qisqardi {} ta / {}, jami {} → {}, "
                + "kamchilik belgilandi {} ta, balansi o'qilmagan klient {} ta",
                retN, retSum, balN, balSum, cutN, cutSum, before, after, marked, unread);
        if (before != 0 || after != 0 || retN != 0 || balN != 0) {   // bo'sh baza (yangi o'rnatish) — xabar yo'q
            String text = "🧮 <b>Qarz hisobi tuzatildi</b>\n\n"
                    + "Qaytarish ayrildi: <b>" + fmt(retN) + "</b> qator · <b>" + fmt(retSum) + "</b> so'm\n"
                    + "Balans bo'yicha yopildi: <b>" + fmt(balN) + "</b> qator · <b>" + fmt(balSum) + "</b> so'm\n"
                    + "Qisqardi: <b>" + fmt(cutN) + "</b> qator · <b>" + fmt(cutSum) + "</b> so'm\n"
                    + "━━━━━━━━━━━━━━━━━━━━\n"
                    + "Jami qarz: <b>" + fmt(before) + "</b> → <b>" + fmt(after) + "</b> so'm";
            notifier.send(NotifySwitches.OT_HISOB_TUZATISH, notifier.superadmins(), text, null);
        }
        try {   // audit yiqilsa ham bir martalik jamlama yo'qolmaydi (u yuqorida yuborilgan)
            audit.log(null, "OTG_HISOB_TUZATILDI", "shipment", null, "qaytarish " + retN + " ta " + retSum
                    + "; balans " + balN + " ta " + balSum + "; qisqardi " + cutN + " ta " + cutSum
                    + "; jami " + before + " -> " + after + "; kamchilik belgilandi " + marked + " ta"
                    + (unread > 0 ? "; balansi o'qilmagan klient " + unread + " ta" : ""));
        } catch (RuntimeException e) {
            log.warn("Tuzatish audit yozuvi yozilmadi: {}", e.getMessage());
        }
    }


    private List<Shipment> debts() { return repo.findByControlStatusOrderByDueAtAscMomentAsc(Shipment.Status.QARZ); }

    private static long total(List<Shipment> rows) {
        long t = 0;
        for (Shipment s : rows) t += s.remain();
        return t;
    }
}
