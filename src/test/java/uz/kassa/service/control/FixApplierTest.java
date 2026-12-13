package uz.kassa.service.control;

import org.junit.jupiter.api.Test;
import uz.kassa.domain.AppUser;
import uz.kassa.domain.Role;
import uz.kassa.domain.Shipment;
import uz.kassa.service.NotifySwitches;
import uz.kassa.service.control.ControlTestSupport.Env;
import uz.kassa.service.moysklad.MoySkladClient.MsDemand;
import uz.kassa.service.moysklad.MoySkladClient.MsReturn;
import uz.kassa.service.moysklad.MsAuthException;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static uz.kassa.service.control.ControlTestSupport.demand;

/** Q8 birinchi qo'llash (jim, bitta jamlama, closed_by_fix, uzilsa davom) va Q4 eski otgruzkalar — faqat yo'qlari. */
class FixApplierTest {

    static final String RULE = "━━━━━━━━━━━━━━━━━━━━";
    static final String PHONE = "+998901234567";

    /** Yangi build'gacha bazada turgan QARZ qator: return/cap maydonlari bo'sh (V49 default), kamchiliksiz. */
    private static Shipment old(Env e, String id, String agent, long sum, LocalDateTime moment, String state) {
        Shipment s = Shipment.builder().msId(id).docNo(id).sum(sum).payedSum(0).moment(moment).msCreated(moment)
                .agentMsId(agent).agentName("Klient " + agent).agentPhone(PHONE).dueAt(due()).state(state)
                .controlStatus(Shipment.Status.QARZ).build();
        s.setDebtSince(Instant.now().minusSeconds(30L * 86_400));
        return e.repo.save(s);
    }

    /** MoySklad'dagi shu otgruzka: telefon va muddat bor (O1/O5 chiqmasin). */
    private static MsDemand ms(String id, String agent, long sum, LocalDateTime moment, String state, List<String> returns) {
        return ms(id, agent, sum, 0, moment, state, returns);
    }

    private static MsDemand ms(String id, String agent, long sum, long payed, LocalDateTime moment, String state,
                               List<String> returns) {
        return new MsDemand(id, id, moment, moment, moment, sum, payed, agent, "Klient " + agent, PHONE, "",
                "", "", "", "", state, "", due(), "", true, returns, 0);
    }

    private static LocalDate due() { return LocalDate.now().plusDays(10); }

    /** Birinchi qo'llash hali bajarilmagan; eski yuklash va V25 qayta baholash allaqachon bo'lgan. */
    private static void fixPending(Env e) {
        when(e.ms.currentToken()).thenReturn("t");
        e.settings.remove(ControlConfig.FIX_APPLIED);
        e.settings.put(ControlConfig.LOADED_SINCE, e.cfg.since().toString());
        e.settings.put(ControlConfig.ISSUES_BACKFILLED, "1");
    }

    private static void stub(Env e, Shipment s, List<String> returns) {
        when(e.ms.fetchDemand(s.getMsId())).thenReturn(ms(s.getMsId(), s.getAgentMsId(), s.getSum(), s.getMoment(),
                s.getState(), returns));
    }

    private static String summary(long retN, long retSum, long balN, long balSum, long cutN, long cutSum,
                                  String before, String after) {
        return "🧮 <b>Qarz hisobi tuzatildi</b>\n\n"
                + "Qaytarish ayrildi: <b>" + retN + "</b> qator · <b>" + Fmt.f(retSum) + "</b> so'm\n"
                + "Balans bo'yicha yopildi: <b>" + balN + "</b> qator · <b>" + Fmt.f(balSum) + "</b> so'm\n"
                + "Qisqardi: <b>" + cutN + "</b> qator · <b>" + Fmt.f(cutSum) + "</b> so'm\n"
                + RULE + "\n"
                + "Jami qarz: <b>" + before + "</b> → <b>" + after + "</b> so'm";
    }

    private static String alert(int n, String reason) {
        return "⚠️ <b>Qarz hisobi tuzatilmadi</b>\n\nUrinish: <b>" + n + "</b> · sabab: <i>" + reason + "</i>\n"
                + "<i>MoySklad ulanishini tekshiring; tuzatish keyingi tick'da qayta uriniladi</i>";
    }

    /** Raqam ajratkichi (TextUtil.fmt kabi, lekin mustaqil — kutilgan matn koddan olinmasin). */
    static final class Fmt {
        static String f(long v) {
            String s = String.valueOf(v);
            StringBuilder b = new StringBuilder();
            for (int i = 0; i < s.length(); i++) {
                if (i > 0 && (s.length() - i) % 3 == 0) b.append(' ');
                b.append(s.charAt(i));
            }
            return b.toString();
        }
    }


    @Test void firstRunClosesSilentlyAndSummarises() {
        Env e = ControlTestSupport.detachedEnv();
        fixPending(e);
        // A: balans faqat eng yangisini qoplaydi → eskisi BALANS yopiladi
        Shipment a1 = old(e, "a1", "A", 1_000_000, e.now().minusDays(2), "Накд");
        Shipment a2 = old(e, "a2", "A", 2_000_000, e.now().minusDays(30), "Накд");
        // B: 1 mln qaytarish (qoldiq 2 mln), balans 1,5 mln → qisqardi 0,5 mln
        Shipment b1 = old(e, "b1", "B", 3_000_000, e.now().minusDays(5), "Карз");
        // C: MoySklad'da to'langan, bot hali yangilamagan — TOLOV, haqiqiy undirish (closed_by_fix emas), xabarsiz
        Shipment p1 = old(e, "p1", "C", 1_000_000, e.now().minusDays(7), "Накд");
        stub(e, a1, List.of());
        stub(e, a2, List.of());
        stub(e, b1, List.of("r1"));
        when(e.ms.fetchDemand("p1")).thenReturn(ms("p1", "C", 1_000_000, 1_000_000, p1.getMoment(), "Накд", List.of()));
        when(e.ms.fetchSalesReturn("r1")).thenReturn(new MsReturn("r1", 1_000_000, true, "b1", null));
        when(e.ms.fetchAgentBalancesSom(any())).thenReturn(Map.of("A", -1_000_000L, "B", -1_500_000L));

        e.svc.tick();

        Shipment ra2 = e.store.get("a2");
        assertEquals(Shipment.Status.YOPILDI, ra2.getControlStatus());
        assertEquals(Shipment.CloseKind.BALANS, ra2.getCloseKind());
        assertTrue(ra2.isClosedByFix());
        Shipment ra1 = e.store.get("a1");
        assertEquals(Shipment.Status.QARZ, ra1.getControlStatus());
        assertFalse(ra1.isClosedByFix());
        assertEquals(1_000_000, ra1.remain());
        Shipment rb1 = e.store.get("b1");
        assertEquals(Shipment.Status.QARZ, rb1.getControlStatus());
        assertEquals(1_000_000, rb1.getReturnSum());
        assertEquals(2_000_000, rb1.remainDoc());
        assertEquals(1_500_000, rb1.remain());
        Shipment rp1 = e.store.get("p1");
        assertEquals(Shipment.Status.YOPILDI, rp1.getControlStatus());
        assertEquals(Shipment.CloseKind.TOLOV, rp1.getCloseKind());
        assertFalse(rp1.isClosedByFix());

        assertTrue(e.cfg.get(ControlConfig.FIX_APPLIED).isPresent());
        verify(e.notifier, never()).send(eq(NotifySwitches.OT_QARZ_YOPILDI), any(), anyString(), any());
        verify(e.notifier, times(1)).send(eq(NotifySwitches.OT_HISOB_TUZATISH), any(),
                eq(summary(1, 1_000_000, 1, 2_000_000, 1, 500_000, "7 000 000", "2 500 000")), isNull());
        verify(e.audit).log(any(), eq("OTG_QARZ_YOPILDI"), eq("shipment"), eq(a2.getId()), anyString());
        verify(e.audit, times(1)).log(any(), eq("OTG_HISOB_TUZATILDI"), anyString(), any(), anyString());
        verifyNoInteractions(e.jarima);
        verify(e.ms, never()).fetchDemandsUpdated(any());   // tuzatish tugagan tick oddiy oqimga o'tmaydi

        // bir martalik: keyingi tick tuzatishni qaytarmaydi, oddiy oqim shu tick'dan
        e.svc.tick();
        verify(e.ms, times(1)).fetchAgentBalancesSom(any());
        verify(e.notifier, times(1)).send(eq(NotifySwitches.OT_HISOB_TUZATISH), any(), anyString(), any());
        verify(e.ms, times(1)).fetchDemandsUpdated(any());
    }


    /** Review Focus 5: o'rtada xato / qisman balans → applied_at yo'q, oddiy oqim kutadi; qayta — yakun, jamlama bitta. */
    @Test void fixResumesAfterError() {
        Env e = ControlTestSupport.detachedEnv();
        fixPending(e);
        Shipment a1 = old(e, "a1", "A", 1_000_000, e.now().minusDays(2), "Накд");
        Shipment a2 = old(e, "a2", "A", 2_000_000, e.now().minusDays(30), "Накд");
        Shipment b1 = old(e, "b1", "B", 1_000_000, e.now().minusDays(3), "Накд");
        Shipment b2 = old(e, "b2", "B", 3_000_000, e.now().minusDays(40), "Накд");
        for (Shipment s : List.of(a1, a2, b1, b2)) stub(e, s, List.of());
        when(e.ms.fetchAgentBalancesSom(any()))
                .thenThrow(new IllegalStateException("MoySklad HTTP 503: xato"))   // 1: to'plam yiqildi
                .thenReturn(Map.of("A", -1_000_000L))                              // 2: B o'qilmadi (429 kabi qisman)
                .thenReturn(Map.of("A", -1_000_000L, "B", -4_000_000L));           // 3: hammasi

        e.svc.tick();
        assertTrue(e.cfg.get(ControlConfig.FIX_APPLIED).isEmpty());
        assertEquals(Shipment.Status.QARZ, e.store.get("a2").getControlStatus());
        e.svc.balanceTick();   // tuzatish tugamaguncha balans tekshiruvi ishlamaydi (xabarli yopilish yo'q)
        verify(e.ms, times(1)).fetchAgentBalancesSom(any());

        e.svc.tick();
        assertTrue(e.cfg.get(ControlConfig.FIX_APPLIED).isEmpty());
        assertEquals(Shipment.Status.YOPILDI, e.store.get("a2").getControlStatus());
        assertTrue(e.store.get("a2").isClosedByFix());
        verify(e.ms, never()).fetchDemandsUpdated(any());   // oddiy oqim kutadi
        verify(e.notifier, never()).send(eq(NotifySwitches.OT_HISOB_TUZATISH), any(), anyString(), any());

        e.svc.tick();
        assertTrue(e.cfg.get(ControlConfig.FIX_APPLIED).isPresent());
        assertEquals(Shipment.Status.QARZ, e.store.get("b2").getControlStatus());
        verify(e.audit, times(1)).log(any(), eq("OTG_QARZ_YOPILDI"), eq("shipment"), eq(a2.getId()), anyString());
        verify(e.notifier, times(1)).send(eq(NotifySwitches.OT_HISOB_TUZATISH), any(),
                eq(summary(0, 0, 1, 2_000_000, 0, 0, "7 000 000", "5 000 000")), isNull());
        verify(e.notifier, never()).send(eq(NotifySwitches.OT_QARZ_YOPILDI), any(), anyString(), any());
        verify(e.ms, times(1)).fetchDemand("a1");   // qaytarishi o'qilgan qator qayta so'ralmaydi
        verify(e.ms, never()).fetchDemandsUpdated(any());   // tugagan tick ham oddiy oqimga o'tmaydi
        e.svc.tick();
        verify(e.ms, times(1)).fetchDemandsUpdated(any());
        assertTrue(e.cfg.get(ControlConfig.FIX_ATTEMPTS).isEmpty());   // yakunda hisoblagichlar tozalanadi
    }


    /** Balansi hech o'qilmaydigan klient modulni to'xtatib qo'ymaydi: MAX_ATTEMPTS dan keyin usiz yakunlanadi. */
    @Test void unreadableBalanceCompletesAfterMaxAttempts() {
        Env e = ControlTestSupport.detachedEnv();
        fixPending(e);
        Shipment a1 = old(e, "a1", "A", 1_000_000, e.now().minusDays(2), "Накд");
        Shipment a2 = old(e, "a2", "A", 2_000_000, e.now().minusDays(30), "Накд");
        Shipment b1 = old(e, "b1", "B", 3_000_000, e.now().minusDays(3), "Накд");
        for (Shipment s : List.of(a1, a2, b1)) stub(e, s, List.of());
        when(e.ms.fetchAgentBalancesSom(any())).thenReturn(Map.of("A", -1_000_000L));   // B hech qachon yo'q

        for (int i = 1; i < FixApplier.MAX_ATTEMPTS; i++) e.svc.tick();
        assertTrue(e.cfg.get(ControlConfig.FIX_APPLIED).isEmpty());
        verify(e.ms, never()).fetchDemandsUpdated(any());

        e.svc.tick();
        assertTrue(e.cfg.get(ControlConfig.FIX_APPLIED).isPresent());
        assertEquals(Shipment.Status.YOPILDI, e.store.get("a2").getControlStatus());
        Shipment rb1 = e.store.get("b1");
        assertEquals(Shipment.Status.QARZ, rb1.getControlStatus());
        assertNull(rb1.getBalanceCap());   // o'qilmagan balans — chegara yo'q, remain = remain_doc
        assertEquals(3_000_000, rb1.remain());
        verify(e.notifier, times(1)).send(eq(NotifySwitches.OT_HISOB_TUZATISH), any(),
                eq(summary(0, 0, 1, 2_000_000, 0, 0, "6 000 000", "4 000 000")), isNull());
        verify(e.notifier, times(1)).send(eq(NotifySwitches.OT_HISOB_TUZATISH), any(),
                eq(alert(3, "1 ta kontragent balansi o'qilmadi")), isNull());
        assertTrue(e.cfg.get(ControlConfig.FIX_ALERTED).isEmpty());   // yakunda tozalandi
        verify(e.ms, never()).fetchDemandsUpdated(any());
        e.svc.tick();
        verify(e.ms, times(1)).fetchDemandsUpdated(any());   // oddiy oqim keyingi tick'dan
    }


    /**
     * F1: balansi o'qilmay qolgan (chegara ichida) klient — tuzatish usiz yakunlanadi, klient pending_agents'da;
     * keyingi balans tekshiruvida uning balansi tuzatish sifatida (jim, closed_by_fix) qo'llanadi, ro'yxat tozalanadi.
     */
    @Test void pendingAgentCapsSilentlyOnLaterBalanceTick() {
        Env e = ControlTestSupport.detachedEnv();
        fixPending(e);
        Shipment a1 = old(e, "a1", "A", 1_000_000, e.now().minusDays(2), "Накд");
        Shipment a2 = old(e, "a2", "A", 2_000_000, e.now().minusDays(30), "Накд");
        Shipment b1 = old(e, "b1", "B", 1_000_000, e.now().minusDays(3), "Накд");
        Shipment b2 = old(e, "b2", "B", 3_000_000, e.now().minusDays(40), "Накд");
        for (Shipment s : List.of(a1, a2, b1, b2)) stub(e, s, List.of());
        when(e.ms.fetchAgentBalancesSom(any())).thenReturn(Map.of("A", -1_000_000L));   // B hech o'qilmaydi

        for (int i = 0; i < FixApplier.MAX_ATTEMPTS; i++) e.svc.tick();

        assertTrue(e.cfg.get(ControlConfig.FIX_APPLIED).isPresent());
        assertEquals("B", e.cfg.get(ControlConfig.FIX_PENDING_AGENTS).orElse(""));
        assertNull(e.store.get("b2").getBalanceCap());

        // B balansi endi o'qildi: faqat eng yangisi (b1) qarzda, eskisi (b2) yopiladi — tuzatish, undirish emas
        when(e.ms.fetchAgentBalancesSom(any())).thenReturn(Map.of("A", -1_000_000L, "B", -1_000_000L));
        e.svc.balanceTick();

        Shipment rb2 = e.store.get("b2");
        assertEquals(Shipment.Status.YOPILDI, rb2.getControlStatus());
        assertEquals(Shipment.CloseKind.BALANS, rb2.getCloseKind());
        assertTrue(rb2.isClosedByFix());
        Shipment rb1 = e.store.get("b1");
        assertEquals(Shipment.Status.QARZ, rb1.getControlStatus());
        assertEquals(1_000_000L, rb1.getBalanceCap());
        verify(e.notifier, never()).send(eq(NotifySwitches.OT_QARZ_YOPILDI), any(), anyString(), any());
        assertTrue(e.cfg.get(ControlConfig.FIX_PENDING_AGENTS).isEmpty());
        verify(e.audit, times(1)).log(any(), eq("OTG_QARZ_YOPILDI"), eq("shipment"), eq(b2.getId()), anyString());

        // keyingi tekshiruv — oddiy oqim (B endi pending emas), o'zgarish yo'q
        e.svc.balanceTick();
        assertTrue(e.store.get("b2").isClosedByFix());
        verify(e.notifier, never()).send(eq(NotifySwitches.OT_QARZ_YOPILDI), any(), anyString(), any());
    }


    /** F1: pending klientning balansi birinchi bo'lib 🔄 (refresh) orqali o'qilsa ham — tuzatish sifatida, xabarsiz. */
    @Test void pendingAgentAlsoAppliedAsFixOnManualRefresh() {
        Env e = ControlTestSupport.detachedEnv();   // tuzatish allaqachon yakunlangan (Env standarti)
        when(e.ms.currentToken()).thenReturn("t");
        Shipment b1 = old(e, "b1", "B", 1_000_000, e.now().minusDays(3), "Накд");
        Shipment b2 = old(e, "b2", "B", 3_000_000, e.now().minusDays(40), "Накд");
        stub(e, b1, List.of());
        stub(e, b2, List.of());
        e.settings.put(ControlConfig.FIX_PENDING_AGENTS, "B");
        when(e.ms.fetchAgentBalanceSom("B")).thenReturn(-1_000_000L);

        assertTrue(e.svc.refresh(b2));

        Shipment rb2 = e.store.get("b2");
        assertEquals(Shipment.Status.YOPILDI, rb2.getControlStatus());
        assertEquals(Shipment.CloseKind.BALANS, rb2.getCloseKind());
        assertTrue(rb2.isClosedByFix());
        verify(e.notifier, never()).send(eq(NotifySwitches.OT_QARZ_YOPILDI), any(), anyString(), any());
        assertTrue(e.cfg.get(ControlConfig.FIX_PENDING_AGENTS).isEmpty());
    }


    /** F1: hamma balans o'qilib yakunlangan tuzatish pending_agents'ni bo'sh qoldiradi. */
    @Test void completedFixLeavesNoPendingAgents() {
        Env e = ControlTestSupport.detachedEnv();
        fixPending(e);
        stub(e, old(e, "a1", "A", 1_000_000, e.now().minusDays(2), "Накд"), List.of());
        e.settings.put(ControlConfig.FIX_PENDING_AGENTS, "X");   // oldingi (qayta ishga tushirilgan) tuzatishdan qolgan
        when(e.ms.fetchAgentBalancesSom(any())).thenReturn(Map.of("A", -1_000_000L));

        e.svc.tick();

        assertTrue(e.cfg.get(ControlConfig.FIX_APPLIED).isPresent());
        assertTrue(e.cfg.get(ControlConfig.FIX_PENDING_AGENTS).isEmpty());
    }


    /** Uzilish: balanslar umuman o'qilmadi (401 → alohida GET'lar ham bo'sh) — hech qachon «bo'sh» yakunlanmaydi. */
    @Test void balanceOutageNeverCompletes() {
        Env e = ControlTestSupport.detachedEnv();
        fixPending(e);
        Shipment a1 = old(e, "a1", "A", 1_000_000, e.now().minusDays(2), "Накд");
        Shipment b1 = old(e, "b1", "B", 2_000_000, e.now().minusDays(3), "Накд");
        for (Shipment s : List.of(a1, b1)) stub(e, s, List.of());
        when(e.ms.fetchAgentBalancesSom(any())).thenReturn(Map.of());

        for (int i = 0; i < FixApplier.MAX_ATTEMPTS + 2; i++) e.svc.tick();

        assertTrue(e.cfg.get(ControlConfig.FIX_APPLIED).isEmpty());
        assertTrue(e.cfg.get(ControlConfig.FIX_ATTEMPTS).isEmpty());   // chegaraga sanalmadi
        assertEquals(String.valueOf(FixApplier.MAX_ATTEMPTS + 2), e.cfg.get(ControlConfig.FIX_FAILURES).orElse(""));
        assertNull(e.store.get("b1").getBalanceCap());
        verify(e.notifier, times(1)).send(eq(NotifySwitches.OT_HISOB_TUZATISH), any(), anyString(), any());
        verify(e.notifier).send(eq(NotifySwitches.OT_HISOB_TUZATISH), any(),
                eq(alert(3, "kontragent balanslari o'qilmadi (bo'sh javob)")), isNull());
        verify(e.ms, never()).fetchDemandsUpdated(any());
    }


    /** O'qilmagan klientlar ko'p (chegaradan oshdi) — MAX_ATTEMPTS dan keyin ham yakunlanmaydi. */
    @Test void tooManyUnreadNeverCompletes() {
        Env e = ControlTestSupport.detachedEnv();
        fixPending(e);
        for (String ag : List.of("A", "B1", "B2", "B3", "B4", "B5", "B6"))
            stub(e, old(e, "r" + ag, ag, 1_000_000, e.now().minusDays(3), "Накд"), List.of());
        when(e.ms.fetchAgentBalancesSom(any())).thenReturn(Map.of("A", -1_000_000L));   // 6 ta > max(5, 1/10)

        for (int i = 0; i < FixApplier.MAX_ATTEMPTS + 2; i++) e.svc.tick();

        assertTrue(e.cfg.get(ControlConfig.FIX_APPLIED).isEmpty());
        assertEquals(String.valueOf(FixApplier.MAX_ATTEMPTS + 2), e.cfg.get(ControlConfig.FIX_ATTEMPTS).orElse(""));
        verify(e.notifier, times(1)).send(eq(NotifySwitches.OT_HISOB_TUZATISH), any(), anyString(), any());   // faqat ⚠️
    }


    /** Xato bilan uzilgan urinishlar sanaladi; 3-sidan keyin SuperAdmin'ga bitta ⚠️ (sabab esc bilan). */
    @Test void thrownAttemptsAlertOnce() {
        Env e = ControlTestSupport.detachedEnv();
        fixPending(e);
        stub(e, old(e, "a1", "A", 1_000_000, e.now().minusDays(2), "Накд"), List.of());
        when(e.ms.fetchAgentBalancesSom(any())).thenThrow(new IllegalStateException("MoySklad HTTP 503: <html>"));

        for (int i = 0; i < 5; i++) e.svc.tick();

        assertTrue(e.cfg.get(ControlConfig.FIX_APPLIED).isEmpty());
        assertEquals("5", e.cfg.get(ControlConfig.FIX_ATTEMPTS).orElse(""));
        verify(e.notifier, times(1)).send(eq(NotifySwitches.OT_HISOB_TUZATISH), any(), anyString(), any());
        verify(e.notifier).send(eq(NotifySwitches.OT_HISOB_TUZATISH), any(),
                eq(alert(3, "MoySklad HTTP 503: &lt;html&gt;")), isNull());
    }


    /** Token/ruxsat (401/403) — urinish uziladi, chegaraga sanalmaydi; ogohlantirish baribir bitta. */
    @Test void authFailureAbortsWithoutCounting() {
        Env e = ControlTestSupport.detachedEnv();
        fixPending(e);
        old(e, "a1", "A", 1_000_000, e.now().minusDays(2), "Накд");
        old(e, "a2", "A", 2_000_000, e.now().minusDays(9), "Накд");
        when(e.ms.fetchDemand(anyString())).thenThrow(new MsAuthException(401, "https://api.moysklad.ru/api/remap/1.2/entity/demand/a1"));

        for (int i = 0; i < 4; i++) e.svc.tick();

        assertTrue(e.cfg.get(ControlConfig.FIX_APPLIED).isEmpty());
        assertTrue(e.cfg.get(ControlConfig.FIX_ATTEMPTS).isEmpty());
        verify(e.ms, never()).fetchAgentBalancesSom(any());   // 1-qadamda uzildi
        verify(e.ms, times(4)).fetchDemand(anyString());       // har urinishda birinchi qatorda to'xtaydi
        verify(e.notifier, times(1)).send(eq(NotifySwitches.OT_HISOB_TUZATISH), any(),
                eq(alert(3, "MoySklad tokeni ishlamayapti (HTTP 401)")), isNull());
    }


    /** Tuzatish tugamaguncha 🔄 va ✅ Yopish balans o'qimaydi (chegara/BALANS yo'q); qo'lda QOLDA — ishlaydi. */
    @Test void refreshAndCloseManualWhilePending() {
        Env e = ControlTestSupport.detachedEnv();
        fixPending(e);
        Shipment q = old(e, "q1", "A", 2_000_000, e.now().minusDays(6), "Накд");
        stub(e, q, List.of());
        assertTrue(e.svc.fixPending());

        assertTrue(e.svc.refresh(q));
        verify(e.ms).fetchDemand("q1");
        assertEquals(Shipment.Status.QARZ, e.store.get("q1").getControlStatus());
        assertNull(e.store.get("q1").getBalanceCap());

        AppUser bux = AppUser.builder().id(7L).role(Role.BUXGALTER).fullName("Bux").build();
        assertEquals("DENIED:?", e.svc.closeManual(q, bux, null));
        assertEquals(Shipment.Status.QARZ, e.store.get("q1").getControlStatus());

        AppUser sa = AppUser.builder().id(1L).role(Role.SUPERADMIN).fullName("SA").build();
        assertEquals("OK", e.svc.closeManual(q, sa, "kassada naqd"));
        Shipment r = e.store.get("q1");
        assertEquals(Shipment.Status.YOPILDI, r.getControlStatus());
        assertEquals(Shipment.CloseKind.QOLDA, r.getCloseKind());
        assertEquals("kassada naqd", r.getCloseReason());
        assertFalse(r.isClosedByFix());
        verify(e.ms, never()).fetchAgentBalanceSom(anyString());
        verify(e.ms, never()).fetchAgentBalancesSom(any());
    }


    /** Q6: birinchi qo'llashda chiqqan O6 — xabar qilingan + eskalatsiya bosqichlari o'tgan deb, jarimasiz. */
    @Test void o6MarkedNotifiedOnFix() {
        Env e = ControlTestSupport.detachedEnv();
        fixPending(e);
        Shipment v = old(e, "v1", "A", 2_000_000, e.now().minusDays(20), "Возврат");
        stub(e, v, List.of());
        when(e.ms.fetchAgentBalancesSom(any())).thenReturn(Map.of("A", -5_000_000L));
        // notifyIssues / escalateIssues so'rovlari store ustida — belgilanmasa OT_KAMCHILIK ketardi
        when(e.repo.findByIssuesNotAndIssuesNotifiedAtIsNull(anyString())).thenAnswer(inv -> e.store.values().stream()
                .filter(s -> !s.getIssues().isEmpty() && s.getIssuesNotifiedAt() == null).map(Env::copy).toList());
        when(e.repo.findByIssuesNotAndIssuesNotifiedAtIsNotNull(anyString())).thenAnswer(inv -> e.store.values().stream()
                .filter(s -> !s.getIssues().isEmpty() && s.getIssuesNotifiedAt() != null).map(Env::copy).toList());

        e.svc.tick();   // tuzatish
        e.svc.tick();   // oddiy oqim: notifyIssues / escalateIssues

        Shipment r = e.store.get("v1");
        assertEquals(Shipment.Status.QARZ, r.getControlStatus());
        assertEquals("O6", r.getIssues());
        assertNotNull(r.getIssuesNotifiedAt());
        assertNotNull(r.getIssuesEscalatedAt());
        assertNotNull(r.getIssuesEscalated2At());
        verifyNoInteractions(e.jarima);
        verify(e.notifier, never()).sendReportOne(eq(NotifySwitches.OT_KAMCHILIK), any(), any(), any());
        verify(e.notifier, never()).sendReport(eq(NotifySwitches.OT_KAMCHILIK), any(), any(), any());
        verify(e.notifier, never()).send(eq(NotifySwitches.OT_KAMCHILIK), any(), anyString(), any());

        // tuzatishdan keyin oddiy oqim: status «Возврат» ga o'zgardi — yangi O6 xabar navbatida (fixMode qolib ketmagan)
        old(e, "v2", "C", 1_000_000, e.now().minusDays(4), "Накд");
        e.apply(ms("v2", "C", 1_000_000, e.now().minusDays(4), "Возврат", List.of()), false);
        Shipment r2 = e.store.get("v2");
        assertEquals("O6", r2.getIssues());
        assertNull(r2.getIssuesNotifiedAt());
    }


    /** F2: qaytarish o'qishda 403 — uzilish (chegaraga sanalmaydi), tuzatish yakunlanmaydi, «o'qilmagan» qatorda O6 yo'q. */
    @Test void salesReturn403AbortsAttempt() {
        Env e = ControlTestSupport.detachedEnv();
        fixPending(e);
        Shipment v = old(e, "v1", "A", 2_000_000, e.now().minusDays(20), "Возврат");
        stub(e, v, List.of("r1"));
        when(e.ms.fetchSalesReturn("r1")).thenThrow(
                new MsAuthException(403, "https://api.moysklad.ru/api/remap/1.2/entity/salesreturn/r1"));
        when(e.ms.fetchAgentBalancesSom(any())).thenReturn(Map.of("A", -5_000_000L));

        e.svc.tick();

        assertTrue(e.cfg.get(ControlConfig.FIX_APPLIED).isEmpty());
        assertTrue(e.cfg.get(ControlConfig.FIX_ATTEMPTS).isEmpty());   // token/ruxsat — sanalmaydi
        assertEquals("1", e.cfg.get(ControlConfig.FIX_FAILURES).orElse(""));
        Shipment r = e.store.get("v1");
        assertNull(r.getReturnsKey());
        assertEquals("", r.getIssues());
        assertFalse(e.svc.evaluateIssues(r).contains("O6"));
        verify(e.ms, never()).fetchAgentBalancesSom(any());
        verify(e.notifier, never()).send(eq(NotifySwitches.OT_HISOB_TUZATISH), any(), anyString(), any());
    }


    /** F2: qaytarish o'qishda 429 — urinish uziladi va sanaladi; keyingi tick o'qib, qaytarishni ayirib yakunlaydi. */
    @Test void salesReturn429DoesNotCompleteFix() {
        Env e = ControlTestSupport.detachedEnv();
        fixPending(e);
        Shipment b = old(e, "b1", "B", 3_000_000, e.now().minusDays(5), "Карз");
        stub(e, b, List.of("r1"));
        when(e.ms.fetchSalesReturn("r1"))
                .thenThrow(new IllegalStateException("MoySklad HTTP 429: limit"))
                .thenReturn(new MsReturn("r1", 1_000_000, true, "b1", null));
        when(e.ms.fetchAgentBalancesSom(any())).thenReturn(Map.of("B", -2_000_000L));

        e.svc.tick();

        assertTrue(e.cfg.get(ControlConfig.FIX_APPLIED).isEmpty());
        assertEquals("1", e.cfg.get(ControlConfig.FIX_ATTEMPTS).orElse(""));
        Shipment r1 = e.store.get("b1");
        assertNull(r1.getReturnsKey());
        assertEquals(0, r1.getReturnSum());
        verify(e.ms, never()).fetchAgentBalancesSom(any());
        verify(e.notifier, never()).send(eq(NotifySwitches.OT_HISOB_TUZATISH), any(), anyString(), any());

        e.svc.tick();

        assertTrue(e.cfg.get(ControlConfig.FIX_APPLIED).isPresent());
        Shipment r2 = e.store.get("b1");
        assertEquals(1_000_000, r2.getReturnSum());
        assertEquals(2_000_000, r2.remainDoc());
        assertEquals(Shipment.Status.QARZ, r2.getControlStatus());
        verify(e.notifier, times(1)).send(eq(NotifySwitches.OT_HISOB_TUZATISH), any(),
                eq(summary(1, 1_000_000, 0, 0, 0, 0, "3 000 000", "2 000 000")), isNull());
    }


    /** F2: boshqa o'qish xatosi (5xx) — shu qator o'tkaziladi, qolganlari o'qiladi, urinish sanaladi va yakunlanmaydi. */
    @Test void salesReturn5xxSkipsRowAndFailsAttempt() {
        Env e = ControlTestSupport.detachedEnv();
        fixPending(e);
        Shipment x = old(e, "x1", "A", 2_000_000, e.now().minusDays(9), "Накд");
        Shipment y = old(e, "y1", "B", 1_000_000, e.now().minusDays(3), "Накд");
        stub(e, x, List.of("r1"));
        stub(e, y, List.of());
        when(e.ms.fetchSalesReturn("r1"))
                .thenThrow(new IllegalStateException("MoySklad HTTP 503: xato"))
                .thenReturn(new MsReturn("r1", 500_000, true, "x1", null));
        when(e.ms.fetchAgentBalancesSom(any())).thenReturn(Map.of("A", -1_500_000L, "B", -1_000_000L));

        e.svc.tick();

        assertTrue(e.cfg.get(ControlConfig.FIX_APPLIED).isEmpty());
        assertEquals("1", e.cfg.get(ControlConfig.FIX_ATTEMPTS).orElse(""));
        assertNull(e.store.get("x1").getReturnsKey());
        assertEquals("", e.store.get("y1").getReturnsKey());   // shu urinishda o'qildi — keyingisida so'ralmaydi
        verify(e.ms, never()).fetchAgentBalancesSom(any());

        e.svc.tick();

        assertTrue(e.cfg.get(ControlConfig.FIX_APPLIED).isPresent());
        assertEquals(500_000, e.store.get("x1").getReturnSum());
        verify(e.ms, times(2)).fetchDemand("x1");
        verify(e.ms, times(1)).fetchDemand("y1");
    }


    /** Q4: eski yuklash bazadagi qatorga tegmaydi (to'langan bo'lsa ham — oddiy refresh ishi), faqat yangisini qo'shadi. */
    @Test void initialLoadSkipsExistingRows() {
        Env e = ControlTestSupport.detachedEnv();
        when(e.ms.currentToken()).thenReturn("t");
        e.settings.put(ControlConfig.ISSUES_BACKFILLED, "1");   // LOADED_SINCE yo'q — yuklash ishlaydi
        LocalDateTime em = e.now().minusDays(10), nm = e.now().minusDays(200), pm = e.now().minusDays(150);
        Shipment ex = e.repo.save(Shipment.builder().msId("e1").docNo("e1").sum(1_000_000).moment(em).msCreated(em)
                .agentMsId("A1").agentName("Klient").state("Накд").controlStatus(Shipment.Status.QARZ)
                .debtSince(Instant.now().minusSeconds(86_400)).build());
        when(e.ms.fetchDemandsByMoment(any(), any()))
                .thenReturn(List.of(
                        demand("e1", 1_000_000, 1_000_000, em, "Накд"),   // MoySklad'da to'langan — yuklash yopmaydi
                        demand("n1", 2_000_000, 0, nm, "Накд"),           // yangi, to'lanmagan
                        demand("n2", 500_000, 500_000, pm, "Накд")))      // yangi, to'langan
                .thenReturn(List.of());
        when(e.ms.fetchAgentBalancesSom(any())).thenReturn(Map.of("A1", -3_000_000L));

        e.svc.tick();

        Shipment re = e.store.get("e1");
        assertEquals(Shipment.Status.QARZ, re.getControlStatus());
        assertEquals(0, re.getPayedSum());
        assertNull(re.getCloseKind());
        verify(e.audit, never()).log(any(), eq("OTG_QARZ_YOPILDI"), eq("shipment"), eq(ex.getId()), anyString());
        assertEquals(Shipment.Status.QARZ, e.store.get("n1").getControlStatus());
        assertTrue(e.store.get("n1").isSilent());
        assertEquals(Shipment.Status.TOLANGAN, e.store.get("n2").getControlStatus());
        assertEquals(e.cfg.since().toString(), e.cfg.get(ControlConfig.LOADED_SINCE).orElse(""));
        verify(e.notifier, times(1)).send(eq(NotifySwitches.OT_HISOB_TUZATISH), any(),
                eq("🧮 <b>Eski otgruzkalar yuklandi</b>\n\nYangi qator: <b>1</b> · <b>2 000 000</b> so'm\n"
                        + RULE + "\nJami qarz: <b>3 000 000</b> so'm"), isNull());
    }
}
