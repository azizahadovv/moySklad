package uz.kassa.service.control;

import org.junit.jupiter.api.Test;
import uz.kassa.domain.AppUser;
import uz.kassa.domain.Role;
import uz.kassa.domain.Setting;
import uz.kassa.domain.Shipment;
import uz.kassa.service.control.ControlTestSupport.Env;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static uz.kassa.service.control.ControlTestSupport.demand;

/** Q3 balans chegarasi — ShipmentControlService integratsiyasi (balanceTick, decide, apply, closeManual, refresh). */
class ShipmentControlBalanceTest {

    static final String BALANS_REASON = "MoySklad: kontragent balansi bo'yicha to'langan (bog'lanmagan to'lov)";

    /** Bazada turgan qator (klient A1). */
    private static Shipment row(Env e, String id, long sum, long payed, LocalDateTime moment, Shipment.Status st) {
        Shipment s = Shipment.builder().msId(id).docNo(id).sum(sum).payedSum(payed).moment(moment).msCreated(moment)
                .agentMsId("A1").agentName("Klient").state("Накд").controlStatus(st).build();
        if (st == Shipment.Status.QARZ) s.setDebtSince(Instant.now().minusSeconds(86_400));
        return e.repo.save(s);
    }

    /** Qator BALANS bilan yopilgan; capAt — yangi kod yopgan (null = V49 back-fill). */
    private static Shipment balansClosed(Env e, String id, long sum, LocalDateTime moment, Instant capAt) {
        Shipment s = row(e, id, sum, 0, moment, Shipment.Status.YOPILDI);
        s.setCloseKind(Shipment.CloseKind.BALANS);
        s.setCapAt(capAt);
        s.setClosedAt(Instant.now().minusSeconds(7_200));
        s.setCloseReason(capAt == null ? "MoySklad: kontragent balansi 0" : BALANS_REASON);
        s.setDebtSince(Instant.now().minusSeconds(864_000));
        if (capAt != null) { s.setBalanceCap(0L); s.setUnlinkedSum(sum); }
        return e.repo.save(s);
    }

    /** balanceTick 1-qismi QARZ hujjatlarni qayta o'qiydi — mock null qaytarsa qator BEKOR bo'lardi. */
    private static void stubDemands(Env e, Shipment... rows) {
        when(e.ms.currentToken()).thenReturn("t");
        for (Shipment s : rows)
            when(e.ms.fetchDemand(s.getMsId())).thenReturn(demand(s.getMsId(), s.getSum(), s.getPayedSum(), s.getMoment(), s.getState()));
    }

    /** Review Focus 1: balans to'plamida klient yo'q → chegara qo'llanmaydi, hech narsa yopilmaydi. */
    @Test void nullBalanceLeavesRowsUntouched() {
        Env e = ControlTestSupport.env();
        Shipment s = row(e, "d1", 2_000_000, 0, e.now().minusDays(10), Shipment.Status.QARZ);
        stubDemands(e, s);
        when(e.ms.fetchAgentBalancesSom(any())).thenReturn(Map.of("BOSHQA", -5_000_000L));

        e.svc.balanceTick();

        verify(e.ms).fetchAgentBalancesSom(any());
        Shipment r = e.store.get("d1");
        assertEquals(Shipment.Status.QARZ, r.getControlStatus());
        assertNull(r.getBalanceCap());
        assertNull(r.getCapAt());
        assertNull(r.getAgentBalance());
        assertEquals(2_000_000, r.remain());
    }

    @Test void qarzRowCapZeroClosesAsBalans() {
        Env e = ControlTestSupport.env();
        Shipment newer = row(e, "n", 1_000_000, 0, e.now().minusDays(2), Shipment.Status.QARZ);
        Shipment older = row(e, "o", 2_000_000, 0, e.now().minusDays(30), Shipment.Status.QARZ);
        stubDemands(e, newer, older);
        when(e.ms.fetchAgentBalancesSom(any())).thenReturn(Map.of("A1", -1_000_000L));

        e.svc.balanceTick();

        Shipment o = e.store.get("o");
        assertEquals(Shipment.Status.YOPILDI, o.getControlStatus());
        assertEquals(Shipment.CloseKind.BALANS, o.getCloseKind());
        assertNotNull(o.getCapAt());
        assertNotNull(o.getClosedAt());
        assertEquals(BALANS_REASON, o.getCloseReason());
        assertEquals(0L, o.getBalanceCap());
        assertEquals(2_000_000, o.getUnlinkedSum());
        assertEquals(0, o.remain());

        Shipment n = e.store.get("n");
        assertEquals(Shipment.Status.QARZ, n.getControlStatus());
        assertEquals(1_000_000L, n.getBalanceCap());
        assertEquals(0, n.getUnlinkedSum());
        assertEquals(-1_000_000L, n.getAgentBalance());
        assertNotNull(n.getCapAt());
    }

    @Test void tolanganBalansDoesNotRevertOnReread() {
        Env e = ControlTestSupport.env();
        Shipment t = row(e, "t", 1_000_000, 400_000, e.now().minusDays(5), Shipment.Status.TOLANGAN);
        t.setCloseKind(Shipment.CloseKind.BALANS);
        t.setCapAt(Instant.now().minusSeconds(3_600));
        t.setBalanceCap(0L);
        t.setUnlinkedSum(600_000);

        e.apply(demand("t", 1_000_000, 400_000, t.getMoment(), "Накд"), false);   // payedSum o'zgarmagan
        assertEquals(Shipment.Status.TOLANGAN, e.store.get("t").getControlStatus());
        assertEquals(Shipment.CloseKind.BALANS, e.store.get("t").getCloseKind());

        e.apply(demand("t", 1_000_000, 300_000, t.getMoment(), "Накд"), false);   // to'lov o'chirilgan
        Shipment r = e.store.get("t");
        assertEquals(Shipment.Status.KUTILMOQDA, r.getControlStatus());
        assertNull(r.getCloseKind());
        assertNull(r.getBalanceCap());
        assertNull(r.getCapAt());
        assertEquals(0, r.getUnlinkedSum());
        assertEquals(700_000, r.remain());
        assertNotNull(r.getCheckAt());
    }

    /** Mavjud xatti-harakat: BALANS bo'lmagan TOLANGAN qator to'liq to'lanmagan bo'lsa kutishga qaytadi. */
    @Test void tolanganTolovRevertsWhenUnpaid() {
        Env e = ControlTestSupport.env();
        Shipment t = row(e, "t", 1_000_000, 1_000_000, e.now().minusDays(5), Shipment.Status.TOLANGAN);
        t.setCloseKind(Shipment.CloseKind.TOLOV);

        e.apply(demand("t", 1_000_000, 900_000, t.getMoment(), "Накд"), false);

        assertEquals(Shipment.Status.KUTILMOQDA, e.store.get("t").getControlStatus());
        assertNull(e.store.get("t").getCloseKind());
    }

    /** Review Focus 2: faqat cap_at bor BALANS-yopiq qator, xabarsiz qayta ochiladi; V49 back-fill (cap_at yo'q) ochilmaydi. */
    @Test void balansClosedRowReopensSilently() {
        Env e = ControlTestSupport.env();
        Shipment open = row(e, "open", 1_000_000, 0, e.now().minusDays(1), Shipment.Status.QARZ);
        Instant oldCapAt = Instant.now().minusSeconds(3_600);
        Shipment capped = balansClosed(e, "cap", 500_000, LocalDateTime.of(2025, 1, 10, 10, 0), oldCapAt);
        balansClosed(e, "legacy", 700_000, LocalDateTime.of(2025, 6, 1, 10, 0), null);   // yangiroq, lekin cap_at yo'q
        stubDemands(e, open);
        when(e.ms.fetchAgentBalancesSom(any())).thenReturn(Map.of("A1", -1_300_000L));

        e.svc.balanceTick();

        Shipment o = e.store.get("open");
        assertEquals(Shipment.Status.QARZ, o.getControlStatus());
        assertEquals(1_000_000L, o.getBalanceCap());

        Shipment c = e.store.get("cap");
        assertEquals(Shipment.Status.QARZ, c.getControlStatus());
        assertNull(c.getCloseKind());
        assertNull(c.getClosedAt());
        assertNull(c.getCloseReason());
        assertNull(c.getClosedBy());
        assertEquals(300_000L, c.getBalanceCap());
        assertEquals(200_000, c.getUnlinkedSum());
        assertEquals(300_000, c.remain());
        assertTrue(c.isSilent());
        assertTrue(c.getCapAt().isAfter(oldCapAt));

        Shipment l = e.store.get("legacy");
        assertEquals(Shipment.Status.YOPILDI, l.getControlStatus());
        assertEquals(Shipment.CloseKind.BALANS, l.getCloseKind());
        assertNull(l.getBalanceCap());
        assertNull(l.getCapAt());

        verify(e.audit).log(any(), eq("OTG_QARZ_QAYTA_OCHILDI"), eq("shipment"), eq(capped.getId()), anyString());
        verify(e.notifier, never()).send(anyString(), any(), anyString(), any());
    }

    /** decide: balans ≥ 0 → TOLANGAN + BALANS, cap 0 va cap_at bilan (keyin qayta ochilishi mumkin). */
    @Test void decideNonNegativeBalanceMakesTolanganBalans() {
        Env e = ControlTestSupport.env();
        when(e.ms.fetchAgentBalanceSom("A1")).thenReturn(0L);

        e.apply(demand("a", 2_000_000, 0, e.now().minusDays(3), "Накд"), false);   // kutish oynasi o'tgan

        Shipment a = e.store.get("a");
        assertEquals(Shipment.Status.TOLANGAN, a.getControlStatus());
        assertEquals(Shipment.CloseKind.BALANS, a.getCloseKind());
        assertEquals(0L, a.getBalanceCap());
        assertNotNull(a.getCapAt());
        assertNull(a.getCheckAt());
        assertEquals(2_000_000, a.getUnlinkedSum());
        assertEquals(0L, a.getAgentBalance());
    }

    /**
     * decide: avval taqsimot, so'ng toDebt (faqat hali KUTILMOQDA bo'lsa). Yangiroq KUTILMOQDA qator balansni o'ziga
     * olsa, decide qilingan qator QARZ ga tushmaydi — to'g'ridan-to'g'ri TOLANGAN + BALANS, xabarsiz.
     */
    @Test void decideCapZeroSettlesWithoutDebt() {
        Env e = ControlTestSupport.env();
        e.apply(demand("b", 1_000_000, 0, e.now(), "Накд"), false);                // kutish oynasida
        when(e.ms.fetchAgentBalanceSom("A1")).thenReturn(-1_000_000L);

        e.apply(demand("a", 2_000_000, 0, e.now().minusDays(3), "Накд"), false);   // kutish oynasi o'tgan

        Shipment a = e.store.get("a"), b = e.store.get("b");
        assertEquals(Shipment.Status.TOLANGAN, a.getControlStatus());
        assertEquals(Shipment.CloseKind.BALANS, a.getCloseKind());
        assertEquals(0L, a.getBalanceCap());
        assertNotNull(a.getCapAt());
        assertNull(a.getDebtSince());
        assertEquals(Shipment.Status.KUTILMOQDA, b.getControlStatus());
        assertEquals(1_000_000L, b.getBalanceCap());
        verify(e.audit, never()).log(any(), eq("OTG_QARZ_QOSHILDI"), any(), any(), anyString());
        verify(e.audit, never()).log(any(), eq("OTG_QARZ_YOPILDI"), any(), any(), anyString());
        verify(e.notifier, never()).send(anyString(), any(), anyString(), any());
    }

    /** decide: balans < 0 va qatorga cap > 0 → toDebt; xabar/audit qoldig'i chegaralangan (remain = cap). */
    @Test void decideCappedRowGoesToDebtWithCappedRemain() {
        Env e = ControlTestSupport.env();
        when(e.ms.fetchAgentBalanceSom("A1")).thenReturn(-500_000L);

        e.apply(demand("a", 2_000_000, 0, e.now().minusDays(3), "Накд"), false);   // kutish oynasi o'tgan

        Shipment a = e.store.get("a");
        assertEquals(Shipment.Status.QARZ, a.getControlStatus());
        assertNull(a.getCloseKind());
        assertEquals(500_000L, a.getBalanceCap());
        assertEquals(1_500_000, a.getUnlinkedSum());
        assertEquals(500_000, a.remain());
        assertNotNull(a.getDebtSince());
        verify(e.audit).log(any(), eq("OTG_QARZ_QOSHILDI"), eq("shipment"), eq(a.getId()), eq("№a Klient 500000"));
    }

    /** balanceTick: ochiq qarzi yo'q, faqat chegara bilan yopilgan klient ham o'qiladi — balans yomonlashsa qayta ochiladi. */
    @Test void capClosedClientReopensWithoutOpenDebt() {
        Env e = ControlTestSupport.env();
        when(e.ms.currentToken()).thenReturn("t");
        balansClosed(e, "cap", 500_000, LocalDateTime.of(2025, 1, 10, 10, 0), Instant.now().minusSeconds(3_600));
        when(e.ms.fetchAgentBalancesSom(any())).thenReturn(Map.of("A1", -300_000L));

        e.svc.balanceTick();

        verify(e.ms).fetchAgentBalancesSom(java.util.Set.of("A1"));
        Shipment c = e.store.get("cap");
        assertEquals(Shipment.Status.QARZ, c.getControlStatus());
        assertNull(c.getCloseKind());
        assertEquals(300_000L, c.getBalanceCap());
        assertEquals(200_000, c.getUnlinkedSum());
        assertTrue(c.isSilent());
        verify(e.audit).log(any(), eq("OTG_QARZ_QAYTA_OCHILDI"), eq("shipment"), eq(c.getId()), anyString());
        verify(e.notifier, never()).send(anyString(), any(), anyString(), any());
    }

    /** dueChecks: oldingi qator taqsimoti TOLANGAN qilgan qator qayta decide qilinmaydi. */
    @Test void dueChecksSkipsRowSettledByEarlierAllocation() {
        Env e = ControlTestSupport.env();
        when(e.ms.currentToken()).thenReturn("t");
        Shipment y = row(e, "y", 1_000_000, 0, e.now().minusDays(1), Shipment.Status.KUTILMOQDA);
        y.setCheckAt(Instant.now().minusSeconds(60));
        Shipment x = row(e, "x", 2_000_000, 0, e.now().minusDays(5), Shipment.Status.KUTILMOQDA);
        x.setCheckAt(Instant.now().minusSeconds(60));
        when(e.ms.fetchAgentBalancesSom(any())).thenReturn(Map.of("A1", -1_000_000L));

        e.svc.tick();   // birinchi yuklash → dueChecks(false)

        assertEquals(Shipment.Status.QARZ, e.store.get("y").getControlStatus());
        assertEquals(1_000_000L, e.store.get("y").getBalanceCap());
        Shipment rx = e.store.get("x");
        assertEquals(Shipment.Status.TOLANGAN, rx.getControlStatus());
        assertEquals(Shipment.CloseKind.BALANS, rx.getCloseKind());
        verify(e.audit, never()).log(any(), eq("OTG_QARZ_QOSHILDI"), eq("shipment"), eq(x.getId()), anyString());
    }

    /** ✅ Yopish: balans qoplagan qator (cap 0) BALANS bilan yopiladi — buxgalterga DENIED emas. */
    @Test void closeManualClosesRowCoveredByBalance() {
        Env e = ControlTestSupport.env();
        row(e, "n", 1_000_000, 0, e.now().minusDays(2), Shipment.Status.QARZ);
        Shipment older = row(e, "o", 2_000_000, 0, e.now().minusDays(30), Shipment.Status.QARZ);
        stubDemands(e, older);
        when(e.ms.fetchAgentBalanceSom("A1")).thenReturn(-1_000_000L);
        AppUser bux = AppUser.builder().id(7L).role(Role.BUXGALTER).fullName("Bux").build();

        assertEquals("OK", e.svc.closeManual(older, bux, null));

        assertEquals(Shipment.Status.YOPILDI, e.store.get("o").getControlStatus());
        assertEquals(Shipment.CloseKind.BALANS, e.store.get("o").getCloseKind());
        assertEquals(Shipment.Status.QARZ, e.store.get("n").getControlStatus());
        assertEquals(1_000_000L, e.store.get("n").getBalanceCap());
    }

    @Test void closeManualDeniedWhenRowStillOwed() {
        Env e = ControlTestSupport.env();
        Shipment older = row(e, "o", 2_000_000, 0, e.now().minusDays(30), Shipment.Status.QARZ);
        stubDemands(e, older);
        when(e.ms.fetchAgentBalanceSom("A1")).thenReturn(-3_000_000L);
        AppUser bux = AppUser.builder().id(7L).role(Role.BUXGALTER).fullName("Bux").build();

        assertTrue(e.svc.closeManual(older, bux, null).startsWith("DENIED:"));
        assertEquals(Shipment.Status.QARZ, e.store.get("o").getControlStatus());
        assertEquals(2_000_000L, e.store.get("o").getBalanceCap());
    }

    /** 🔄 Yangilash: klient balansi qolgan qatorlarga ham taqsimlanadi. */
    @Test void refreshAppliesBalanceToSiblings() {
        Env e = ControlTestSupport.env();
        Shipment newer = row(e, "n", 1_000_000, 0, e.now().minusDays(2), Shipment.Status.QARZ);
        row(e, "o", 2_000_000, 0, e.now().minusDays(30), Shipment.Status.QARZ);
        stubDemands(e, newer);
        when(e.ms.fetchAgentBalanceSom("A1")).thenReturn(-1_000_000L);

        assertTrue(e.svc.refresh(newer));

        assertEquals(Shipment.Status.QARZ, e.store.get("n").getControlStatus());
        assertEquals(1_000_000L, e.store.get("n").getBalanceCap());
        assertEquals(Shipment.Status.YOPILDI, e.store.get("o").getControlStatus());
        assertEquals(Shipment.CloseKind.BALANS, e.store.get("o").getCloseKind());
    }

    /** Qatorlar holati (taqqoslash uchun). */
    private static String snapshot(Env e) {
        StringBuilder sb = new StringBuilder();
        for (Shipment s : e.store.values())
            sb.append(s.getMsId()).append(':').append(s.getControlStatus()).append(',').append(s.getBalanceCap())
              .append(',').append(s.getUnlinkedSum()).append(',').append(s.getCapAt()).append(',').append(s.getCloseKind())
              .append(',').append(s.getClosedAt()).append(',').append(s.isSilent()).append(',').append(s.getAgentBalance())
              .append(';');
        return sb.toString();
    }

    /** Review (takroriy taqsimot): qayta ochilgan yangi qator eski ochiq qatordan oldin turadi — BITTA chaqiruvda. */
    @Test void reopenedRowOutranksOlderOpenRowInOneCall() {
        Env e = ControlTestSupport.env();
        row(e, "A", 1_000_000, 0, LocalDateTime.of(2025, 1, 10, 10, 0), Shipment.Status.QARZ);
        balansClosed(e, "B", 5_000_000, LocalDateTime.of(2025, 6, 10, 10, 0), Instant.now().minusSeconds(3_600));

        assertEquals(0, e.svc.applyBalance("A1", -1_500_000L, false));

        Shipment b = e.store.get("B"), a = e.store.get("A");
        assertEquals(Shipment.Status.QARZ, b.getControlStatus());
        assertEquals(1_500_000L, b.getBalanceCap());
        assertEquals(3_500_000, b.getUnlinkedSum());
        assertEquals(Shipment.Status.YOPILDI, a.getControlStatus());
        assertEquals(Shipment.CloseKind.BALANS, a.getCloseKind());
        assertEquals(0L, a.getBalanceCap());

        String snap = snapshot(e);
        clearInvocations(e.repo, e.audit, e.notifier);
        assertEquals(0, e.svc.applyBalance("A1", -1_500_000L, false));
        assertEquals(snap, snapshot(e));
        verify(e.repo, never()).save(any());
        verify(e.audit, never()).log(any(), any(), any(), any(), any());
        verify(e.notifier, never()).send(anyString(), any(), anyString(), any());
    }

    /** Bir xil balans bilan ikkinchi chaqiruv hech narsani o'zgartirmaydi: saqlash, audit, xabar yo'q. */
    @Test void applyBalanceIsIdempotent() {
        Env e = ControlTestSupport.env();
        row(e, "k1", 500_000, 0, LocalDateTime.of(2026, 12, 1, 10, 0), Shipment.Status.KUTILMOQDA);
        balansClosed(e, "c1", 800_000, LocalDateTime.of(2026, 6, 1, 10, 0), Instant.now().minusSeconds(3_600));
        row(e, "o1", 2_000_000, 0, LocalDateTime.of(2025, 3, 1, 10, 0), Shipment.Status.QARZ);
        row(e, "o0", 300_000, 0, LocalDateTime.of(2024, 6, 1, 10, 0), Shipment.Status.QARZ);
        balansClosed(e, "legacy", 300_000, LocalDateTime.of(2025, 10, 1, 10, 0), null);

        assertEquals(0, e.svc.applyBalance("A1", -3_000_000L, false));

        assertEquals(Shipment.Status.KUTILMOQDA, e.store.get("k1").getControlStatus());
        assertEquals(500_000L, e.store.get("k1").getBalanceCap());
        assertEquals(Shipment.Status.QARZ, e.store.get("c1").getControlStatus());          // qayta ochildi
        assertEquals(800_000L, e.store.get("c1").getBalanceCap());
        assertEquals(Shipment.Status.QARZ, e.store.get("o1").getControlStatus());
        assertEquals(1_700_000L, e.store.get("o1").getBalanceCap());
        assertEquals(Shipment.Status.YOPILDI, e.store.get("o0").getControlStatus());        // eng eskisi yopildi
        assertEquals(Shipment.CloseKind.BALANS, e.store.get("o0").getCloseKind());
        assertNull(e.store.get("legacy").getCapAt());                                       // tegilmadi
        verify(e.audit, times(1)).log(any(), eq("OTG_QARZ_QAYTA_OCHILDI"), any(), any(), anyString());
        verify(e.audit, times(1)).log(any(), eq("OTG_QARZ_YOPILDI"), any(), any(), anyString());

        String snap = snapshot(e);
        clearInvocations(e.repo, e.audit, e.notifier);
        assertEquals(0, e.svc.applyBalance("A1", -3_000_000L, false));
        assertEquals(snap, snapshot(e));
        verify(e.repo, never()).save(any());
        verify(e.audit, never()).log(any(), any(), any(), any(), any());
        verify(e.notifier, never()).send(anyString(), any(), anyString(), any());
    }

    /**
     * Review (dueChecks refresh): fill() yangi raqamlari taqsimotdan OLDIN bazaga yoziladi. Prod kabi detached harness:
     * y da to'lov tushgan (haqiqiy qoldiq 400 000), bazada eski 1 000 000 — x jim qarzga aylanmasligi kerak.
     */
    @Test void dueChecksRefreshAllocatesOnFreshSiblings() {
        Env e = ControlTestSupport.detachedEnv();
        when(e.ms.currentToken()).thenReturn("t");
        when(e.settingRepo.findById(ControlConfig.LOADED_SINCE)).thenReturn(Optional.of(
                Setting.builder().key(ControlConfig.LOADED_SINCE).value(e.cfg.since().toString()).build()));
        when(e.settingRepo.findById(ControlConfig.ISSUES_BACKFILLED)).thenReturn(Optional.of(
                Setting.builder().key(ControlConfig.ISSUES_BACKFILLED).value("1").build()));
        LocalDateTime xm = e.now().minusDays(5), ym = e.now().minusDays(1);
        Instant due = Instant.now().minusSeconds(60);
        e.repo.save(Shipment.builder().msId("x").docNo("x").sum(2_000_000).moment(xm).msCreated(xm).agentMsId("A1")
                .agentName("Klient").state("Накд").checkAt(due).build());
        e.repo.save(Shipment.builder().msId("y").docNo("y").sum(1_000_000).moment(ym).msCreated(ym).agentMsId("A1")
                .agentName("Klient").state("Накд").checkAt(due).build());
        when(e.ms.fetchDemand("x")).thenReturn(demand("x", 2_000_000, 0, xm, "Накд"));
        when(e.ms.fetchDemand("y")).thenReturn(demand("y", 1_000_000, 600_000, ym, "Накд"));
        when(e.ms.fetchAgentBalancesSom(any())).thenReturn(Map.of("A1", -1_000_000L));

        e.svc.tick();

        Shipment x = e.store.get("x"), y = e.store.get("y");
        assertEquals(Shipment.Status.QARZ, x.getControlStatus());
        assertEquals(600_000L, x.getBalanceCap());
        assertFalse(x.isSilent());
        assertEquals(Shipment.Status.QARZ, y.getControlStatus());
        assertEquals(400_000L, y.getBalanceCap());
        verify(e.audit).log(any(), eq("OTG_QARZ_QOSHILDI"), eq("shipment"), eq(x.getId()), anyString());
        verify(e.audit, never()).log(any(), eq("OTG_QARZ_QAYTA_OCHILDI"), any(), any(), anyString());
    }
}
