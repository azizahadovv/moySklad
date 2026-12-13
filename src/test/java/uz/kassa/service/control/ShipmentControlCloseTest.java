package uz.kassa.service.control;

import org.junit.jupiter.api.Test;
import uz.kassa.domain.Setting;
import uz.kassa.domain.Shipment;
import uz.kassa.service.NotifySwitches;
import uz.kassa.service.control.ControlTestSupport.Env;
import uz.kassa.service.moysklad.MoySkladClient.MsDemand;
import uz.kassa.service.moysklad.MoySkladClient.MsReturn;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static uz.kassa.bot.TextUtil.fmt;
import static uz.kassa.service.control.ControlTestSupport.demand;

/** Q9/Q11 yopilish turlari (close_kind) va salesreturn poll — ShipmentControlService. */
class ShipmentControlCloseTest {

    static final String RETURN_REASON = "MoySklad: tovar qaytarilgan";
    static final String PAID_REASON = "MoySklad: otgruzka to'lovi to'liq";

    /** Bazada turgan qarz qatori (klient A1), kecha qarzga tushgan. */
    private static Shipment.ShipmentBuilder qarz(String id, long sum, long payed, LocalDateTime moment) {
        return Shipment.builder().msId(id).docNo(id).sum(sum).payedSum(payed).moment(moment).msCreated(moment)
                .agentMsId("A1").agentName("Klient").state("Накд").controlStatus(Shipment.Status.QARZ)
                .debtSince(Instant.now().minusSeconds(86_400));
    }

    /** O'tkazilmagan (applicable=false) otgruzka — harness demand() doim o'tkazilgan. */
    private static MsDemand unposted(String id, long sum, long payed, LocalDateTime moment) {
        return new MsDemand(id, id, moment, moment, moment, sum, payed, "A1", "Klient", "", "",
                "", "", "", "", "Накд", "", null, "", false, List.of(), 0);
    }

    /** tick() birinchi yuklash va V25 qayta baholashsiz ishlashi uchun. */
    private static void tickReady(Env e) {
        when(e.ms.currentToken()).thenReturn("t");
        when(e.settingRepo.findById(ControlConfig.LOADED_SINCE)).thenReturn(Optional.of(
                Setting.builder().key(ControlConfig.LOADED_SINCE).value(e.cfg.since().toString()).build()));
        when(e.settingRepo.findById(ControlConfig.ISSUES_BACKFILLED)).thenReturn(Optional.of(
                Setting.builder().key(ControlConfig.ISSUES_BACKFILLED).value("1").build()));
    }

    /* ==================== apply: QAYTARISH / TOLOV ==================== */

    /** Q9: qoldiqni qaytarish 0 ga tushirdi — QAYTARISH, xabarsiz (undirish emas). */
    @Test void fullReturnClosesSilently() {
        Env e = ControlTestSupport.env();
        LocalDateTime m = e.now().minusDays(10);
        Shipment s = e.repo.save(qarz("d1", 3_000_000, 0, m).build());
        when(e.ms.fetchSalesReturn("r1")).thenReturn(new MsReturn("r1", 3_000_000, true, "d1", null));

        e.apply(demand("d1", 3_000_000, 0, m, "Накд", List.of("r1"), 0), false);

        Shipment r = e.store.get("d1");
        assertEquals(Shipment.Status.YOPILDI, r.getControlStatus());
        assertEquals(Shipment.CloseKind.QAYTARISH, r.getCloseKind());
        assertEquals(RETURN_REASON, r.getCloseReason());
        assertNotNull(r.getClosedAt());
        assertEquals(3_000_000, r.getReturnSum());
        verify(e.notifier, never()).send(anyString(), any(), anyString(), any());
        verify(e.audit).log(any(), eq("OTG_QARZ_YOPILDI"), eq("shipment"), eq(s.getId()),
                eq("№d1 Klient " + RETURN_REASON + " [QAYTARISH]"));
    }

    /** Q9: qisman qaytarishdan keyin to'lov qoldiqni yopdi — TOLOV, «✅ Qarz to'landi» (matn o'zgarmagan). */
    @Test void paymentAfterPartialReturnClosesAsTolov() {
        Env e = ControlTestSupport.env();
        LocalDateTime m = e.now().minusDays(10);
        Shipment s = e.repo.save(qarz("d1", 3_000_000, 0, m).returnSum(1_000_000).returnsN(1)
                .returnsKey(ReturnSync.key(List.of("r1"))).build());

        e.apply(demand("d1", 3_000_000, 2_000_000, m, "Накд", List.of("r1"), 1), false);

        Shipment r = e.store.get("d1");
        assertEquals(Shipment.Status.YOPILDI, r.getControlStatus());
        assertEquals(Shipment.CloseKind.TOLOV, r.getCloseKind());
        assertEquals(PAID_REASON, r.getCloseReason());
        verify(e.ms, never()).fetchSalesReturn(anyString());   // kalit o'zgarmagan — qayta o'qilmaydi
        verify(e.notifier, times(1)).send(eq(NotifySwitches.OT_QARZ_YOPILDI), any(),
                eq("✅ <b>Qarz to'landi</b> — №d1 · Klient · <b>" + fmt(3_000_000) + "</b> so'm\n👤 Xodim: noma'lum"
                        + " · 🕒 qarzda 10 kun"), any());
        verify(e.audit).log(any(), eq("OTG_QARZ_YOPILDI"), eq("shipment"), eq(s.getId()),
                eq("№d1 Klient " + PAID_REASON + " [TOLOV]"));
    }

    /** Otgruzka summasi to'langandan pastga tushirildi — TOLOV (qaytarish o'smagan). */
    @Test void sumBelowPayedClosesAsTolov() {
        Env e = ControlTestSupport.env();
        LocalDateTime m = e.now().minusDays(10);
        e.repo.save(qarz("d1", 11_070_000, 10_647_000, m).build());

        e.apply(demand("d1", 10_600_000, 10_647_000, m, "Накд"), false);

        Shipment r = e.store.get("d1");
        assertEquals(Shipment.Status.YOPILDI, r.getControlStatus());
        assertEquals(Shipment.CloseKind.TOLOV, r.getCloseKind());
        assertEquals(PAID_REASON, r.getCloseReason());
        verify(e.notifier, times(1)).send(eq(NotifySwitches.OT_QARZ_YOPILDI), any(), anyString(), any());
    }

    /** Bir o'qishda ham to'lov, ham qaytarish o'sdi — to'lov tushgan, TOLOV. */
    @Test void paymentAndReturnTogetherCloseAsTolov() {
        Env e = ControlTestSupport.env();
        LocalDateTime m = e.now().minusDays(10);
        e.repo.save(qarz("d1", 3_000_000, 0, m).build());
        when(e.ms.fetchSalesReturn("r1")).thenReturn(new MsReturn("r1", 1_000_000, true, "d1", null));

        e.apply(demand("d1", 3_000_000, 2_000_000, m, "Накд", List.of("r1"), 1), false);

        assertEquals(Shipment.CloseKind.TOLOV, e.store.get("d1").getCloseKind());
        verify(e.notifier, times(1)).send(eq(NotifySwitches.OT_QARZ_YOPILDI), any(), anyString(), any());
    }

    /** Q9: to'lov kamaydi, qaytarish o'sdi va qoldiq 0 — qaytarish olib keldi: QAYTARISH, xabarsiz. */
    @Test void paymentDecreaseWithReturnClosesAsQaytarish() {
        Env e = ControlTestSupport.env();
        LocalDateTime m = e.now().minusDays(10);
        e.repo.save(qarz("d1", 3_000_000, 1_000_000, m).build());
        when(e.ms.fetchSalesReturn("r1")).thenReturn(new MsReturn("r1", 2_500_000, true, "d1", null));

        e.apply(demand("d1", 3_000_000, 500_000, m, "Накд", List.of("r1"), 1), false);

        Shipment r = e.store.get("d1");
        assertEquals(Shipment.Status.YOPILDI, r.getControlStatus());
        assertEquals(Shipment.CloseKind.QAYTARISH, r.getCloseKind());
        assertEquals(RETURN_REASON, r.getCloseReason());
        verify(e.notifier, never()).send(anyString(), any(), anyString(), any());
    }

    /** Jim (silent) qator haqiqiy to'lov bilan yopildi — TOLOV, «✅ Qarz to'landi» avvalgidek yuboriladi. */
    @Test void silentRowPaymentClosesWithMessage() {
        Env e = ControlTestSupport.env();
        LocalDateTime m = e.now().minusDays(10);
        e.repo.save(qarz("d1", 3_000_000, 0, m).silent(true).build());

        e.apply(demand("d1", 3_000_000, 3_000_000, m, "Накд"), false);

        Shipment r = e.store.get("d1");
        assertEquals(Shipment.Status.YOPILDI, r.getControlStatus());
        assertEquals(Shipment.CloseKind.TOLOV, r.getCloseKind());
        verify(e.notifier, times(1)).send(eq(NotifySwitches.OT_QARZ_YOPILDI), any(), anyString(), any());
        verify(e.audit).log(any(), eq("OTG_QARZ_YOPILDI"), eq("shipment"), eq(r.getId()), anyString());
    }

    /** Carried 1 (toraytirilgan): jim qator balans bilan yopildi — BALANS, xabar yo'q (applyBalance silent=false bo'lsa ham). */
    @Test void silentRowBalanceCloseSendsNothing() {
        Env e = ControlTestSupport.env();
        e.repo.save(qarz("o", 2_000_000, 0, e.now().minusDays(30)).silent(true).build());

        e.svc.applyBalance("A1", 0L, false);

        Shipment r = e.store.get("o");
        assertEquals(Shipment.Status.YOPILDI, r.getControlStatus());
        assertEquals(Shipment.CloseKind.BALANS, r.getCloseKind());
        verify(e.notifier, never()).send(anyString(), any(), anyString(), any());
        verify(e.audit).log(any(), eq("OTG_QARZ_YOPILDI"), eq("shipment"), eq(r.getId()), anyString());
    }

    /* ==================== BEKOR ==================== */

    /** O'tkazilmagan qarz — BEKOR va close_kind = BEKOR (bitta saqlashda). */
    @Test void cancelSetsBekor() {
        Env e = ControlTestSupport.env();
        LocalDateTime m = e.now().minusDays(10);
        e.repo.save(qarz("d1", 3_000_000, 0, m).build());

        e.apply(unposted("d1", 3_000_000, 0, m), false);

        Shipment r = e.store.get("d1");
        assertEquals(Shipment.Status.BEKOR, r.getControlStatus());
        assertEquals(Shipment.CloseKind.BEKOR, r.getCloseKind());
        assertNotNull(r.getClosedAt());
    }

    /** 🔄 Yangilash: MoySklad'da o'chirilgan — cancel(), BEKOR. */
    @Test void refreshDeletedSetsBekor() {
        Env e = ControlTestSupport.env();
        Shipment s = e.repo.save(qarz("d1", 3_000_000, 0, e.now().minusDays(10)).build());
        when(e.ms.fetchDemand("d1")).thenReturn(null);

        e.svc.refresh(s);

        assertEquals(Shipment.Status.BEKOR, e.store.get("d1").getControlStatus());
        assertEquals(Shipment.CloseKind.BEKOR, e.store.get("d1").getCloseKind());
    }

    /** TOLANGAN qator o'tkazilmagan bo'ldi — cancel()siz to'g'ridan-to'g'ri BEKOR, turi ham BEKOR. */
    @Test void tolanganUnpostedSetsBekor() {
        Env e = ControlTestSupport.env();
        LocalDateTime m = e.now().minusDays(10);
        e.repo.save(qarz("d1", 3_000_000, 3_000_000, m).controlStatus(Shipment.Status.TOLANGAN).debtSince(null).build());

        e.apply(unposted("d1", 3_000_000, 3_000_000, m), false);

        assertEquals(Shipment.Status.BEKOR, e.store.get("d1").getControlStatus());
        assertEquals(Shipment.CloseKind.BEKOR, e.store.get("d1").getCloseKind());
    }

    /** Carried 2: qayta o'tkazilgan BEKOR (V49 back-fill close_kind = BEKOR) — kutishga, yopilish izlari tozalanadi. */
    @Test void bekorRepostedClearsCloseKind() {
        Env e = ControlTestSupport.env();
        LocalDateTime m = e.now().minusDays(10);
        e.repo.save(qarz("d1", 3_000_000, 0, m).controlStatus(Shipment.Status.BEKOR).closeKind(Shipment.CloseKind.BEKOR)
                .closedAt(Instant.now().minusSeconds(3_600)).closeReason("MoySklad'da o'tkazilmagan").build());
        e.repo.save(qarz("d2", 1_000_000, 0, m).controlStatus(Shipment.Status.BEKOR).closeKind(Shipment.CloseKind.BEKOR)
                .closedAt(Instant.now().minusSeconds(3_600)).closeReason("MoySklad'da o'tkazilmagan").build());

        e.apply(demand("d1", 3_000_000, 0, m, "Накд"), false);          // qarz bilan qayta o'tkazilgan
        e.apply(demand("d2", 1_000_000, 1_000_000, m, "Накд"), false);  // to'langan holda qayta o'tkazilgan

        Shipment r1 = e.store.get("d1");
        assertEquals(Shipment.Status.KUTILMOQDA, r1.getControlStatus());
        assertNull(r1.getCloseKind());
        assertNull(r1.getClosedAt());
        assertNull(r1.getCloseReason());
        assertNotNull(r1.getCheckAt());
        Shipment r2 = e.store.get("d2");
        assertEquals(Shipment.Status.TOLANGAN, r2.getControlStatus());
        assertNull(r2.getCloseKind());
        assertNull(r2.getClosedAt());
        assertNull(r2.getCloseReason());
    }

    /* ==================== BALANS / QOLDA ==================== */

    /** Carried 3: balans chegarasi 0 — close(..., BALANS) bitta saqlashda; turi audit oxirida. */
    @Test void capZeroCloseIsSingleSave() {
        Env e = ControlTestSupport.detachedEnv();
        e.repo.save(qarz("n", 1_000_000, 0, e.now().minusDays(2)).build());
        Shipment o = e.repo.save(qarz("o", 2_000_000, 0, e.now().minusDays(30)).build());
        clearInvocations(e.repo);

        e.svc.applyBalance("A1", -1_000_000L, false);

        Shipment r = e.store.get("o");
        assertEquals(Shipment.Status.YOPILDI, r.getControlStatus());
        assertEquals(Shipment.CloseKind.BALANS, r.getCloseKind());
        assertNotNull(r.getCapAt());
        verify(e.repo, times(1)).save(argThat((Shipment x) -> "o".equals(x.getMsId())));
        verify(e.audit).log(any(), eq("OTG_QARZ_YOPILDI"), eq("shipment"), eq(o.getId()),
                eq("№o Klient " + ShipmentControlService.BALANS_REASON + " [BALANS]"));
        verify(e.notifier, times(1)).send(eq(NotifySwitches.OT_QARZ_YOPILDI), any(), anyString(), any());
    }

    /** applyBalance(silent=true) — balans bilan yopilgan qarz xabarsiz. */
    @Test void silentBalanceCloseSendsNothing() {
        Env e = ControlTestSupport.env();
        e.repo.save(qarz("o", 2_000_000, 0, e.now().minusDays(30)).build());

        e.svc.applyBalance("A1", 0L, true);

        assertEquals(Shipment.CloseKind.BALANS, e.store.get("o").getCloseKind());
        verify(e.notifier, never()).send(anyString(), any(), anyString(), any());
    }

    /** ✅ Qo'lda yopish (SuperAdmin, sabab) — QOLDA, mavjud xabar va audit kodi. */
    @Test void manualCloseSetsQolda() {
        Env e = ControlTestSupport.env();
        LocalDateTime m = e.now().minusDays(10);
        Shipment s = e.repo.save(qarz("d1", 3_000_000, 0, m).build());
        when(e.ms.fetchDemand("d1")).thenReturn(demand("d1", 3_000_000, 0, m, "Накд"));
        when(e.ms.fetchAgentBalanceSom("A1")).thenReturn(-3_000_000L);
        uz.kassa.domain.AppUser sa = uz.kassa.domain.AppUser.builder().id(9L).role(uz.kassa.domain.Role.SUPERADMIN)
                .fullName("Admin").build();

        assertEquals("OK", e.svc.closeManual(s, sa, "naqd olindi"));

        Shipment r = e.store.get("d1");
        assertEquals(Shipment.Status.YOPILDI, r.getControlStatus());
        assertEquals(Shipment.CloseKind.QOLDA, r.getCloseKind());
        assertEquals(9L, r.getClosedBy());
        verify(e.audit).log(eq(9L), eq("OTG_QOLDA_YOPILDI"), eq("shipment"), eq(s.getId()),
                eq("№d1 Klient naqd olindi [QOLDA]"));
        verify(e.notifier, times(1)).send(eq(NotifySwitches.OT_QARZ_YOPILDI), any(),
                eq("✅ <b>Qarz to'landi</b> — №d1 · Klient · <b>" + fmt(3_000_000) + "</b> so'm\n👤 Xodim: noma'lum"
                        + " · 🕒 qarzda 10 kun\n✍️ Qo'lda yopildi: Admin — naqd olindi"), any());
    }

    /** Jim (silent) qatorni SuperAdmin qo'lda yopdi — QOLDA, xabar avvalgidek yuboriladi. */
    @Test void manualCloseOfSilentRowSendsMessage() {
        Env e = ControlTestSupport.env();
        LocalDateTime m = e.now().minusDays(10);
        Shipment s = e.repo.save(qarz("d1", 3_000_000, 0, m).silent(true).build());
        when(e.ms.fetchDemand("d1")).thenReturn(demand("d1", 3_000_000, 0, m, "Накд"));
        when(e.ms.fetchAgentBalanceSom("A1")).thenReturn(-3_000_000L);
        uz.kassa.domain.AppUser sa = uz.kassa.domain.AppUser.builder().id(9L).role(uz.kassa.domain.Role.SUPERADMIN)
                .fullName("Admin").build();

        assertEquals("OK", e.svc.closeManual(s, sa, "naqd olindi"));

        assertEquals(Shipment.CloseKind.QOLDA, e.store.get("d1").getCloseKind());
        verify(e.notifier, times(1)).send(eq(NotifySwitches.OT_QARZ_YOPILDI), any(),
                eq("✅ <b>Qarz to'landi</b> — №d1 · Klient · <b>" + fmt(3_000_000) + "</b> so'm\n👤 Xodim: noma'lum"
                        + " · 🕒 qarzda 10 kun\n✍️ Qo'lda yopildi: Admin — naqd olindi"), any());
    }

    /* ==================== salesreturn poll ==================== */

    /** Q9: o'zgargan qaytarish — bog'langan otgruzka qayta o'qiladi, return_sum yangilanadi. */
    @Test void pollReturnsRereadsLinkedDemand() {
        Env e = ControlTestSupport.env();
        tickReady(e);
        LocalDateTime m = e.now().minusDays(10);
        e.repo.save(qarz("d1", 3_000_000, 0, m).build());
        when(e.ms.fetchSalesReturnsUpdated(any())).thenReturn(List.of(new MsReturn("r1", 1_000_000, true, "d1", null)));
        when(e.ms.fetchDemand("d1")).thenReturn(demand("d1", 3_000_000, 0, m, "Накд", List.of("r1"), 0));
        when(e.ms.fetchSalesReturn("r1")).thenReturn(new MsReturn("r1", 1_000_000, true, "d1", null));

        e.svc.tick();

        verify(e.ms).fetchDemand("d1");
        Shipment r = e.store.get("d1");
        assertEquals(1_000_000, r.getReturnSum());
        assertEquals(Shipment.Status.QARZ, r.getControlStatus());
        assertEquals(2_000_000, r.remain());
    }

    /** Prod kabi (detached): to'liq qaytarish poll orqali sezildi — QAYTARISH, «✅ Qarz to'landi» yo'q. */
    @Test void pollReturnsFullReturnClosesAsQaytarish() {
        Env e = ControlTestSupport.detachedEnv();
        tickReady(e);
        LocalDateTime m = e.now().minusDays(10);
        e.repo.save(qarz("d1", 3_000_000, 0, m).build());
        when(e.ms.fetchSalesReturnsUpdated(any())).thenReturn(List.of(new MsReturn("r1", 3_000_000, true, "d1", null)));
        when(e.ms.fetchDemand("d1")).thenReturn(demand("d1", 3_000_000, 0, m, "Накд", List.of("r1"), 0));
        when(e.ms.fetchSalesReturn("r1")).thenReturn(new MsReturn("r1", 3_000_000, true, "d1", null));

        e.svc.tick();

        Shipment r = e.store.get("d1");
        assertEquals(Shipment.Status.YOPILDI, r.getControlStatus());
        assertEquals(Shipment.CloseKind.QAYTARISH, r.getCloseKind());
        assertEquals(RETURN_REASON, r.getCloseReason());
        verify(e.notifier, never()).send(eq(NotifySwitches.OT_QARZ_YOPILDI), any(), anyString(), any());
    }

    /** Kalit o'zgarmagan, lekin qaytarish keyin o'tkazilgan — poll majburiy qayta o'qiydi (detached). */
    @Test void pollReturnsForcesRereadOfSameKey() {
        Env e = ControlTestSupport.detachedEnv();
        tickReady(e);
        LocalDateTime m = e.now().minusDays(10);
        e.repo.save(qarz("d1", 3_000_000, 0, m).returnsKey(ReturnSync.key(List.of("r1"))).returnsN(1).build());   // r1 o'tkazilmagan edi
        when(e.ms.fetchSalesReturnsUpdated(any())).thenReturn(List.of(new MsReturn("r1", 1_000_000, true, "d1", null)));
        when(e.ms.fetchDemand("d1")).thenReturn(demand("d1", 3_000_000, 0, m, "Накд", List.of("r1"), 0));
        when(e.ms.fetchSalesReturn("r1")).thenReturn(new MsReturn("r1", 1_000_000, true, "d1", null));

        e.svc.tick();

        assertEquals(1_000_000, e.store.get("d1").getReturnSum());
        assertEquals(Shipment.Status.QARZ, e.store.get("d1").getControlStatus());
    }

    /** Bitta otgruzkaga ikki qaytarish — bitta o'qish; yopiq va bog'lanmagan qaytarishlar o'tkaziladi. */
    @Test void pollReturnsDedupsAndSkipsClosedRows() {
        Env e = ControlTestSupport.env();
        tickReady(e);
        LocalDateTime m = e.now().minusDays(10);
        e.repo.save(qarz("d1", 3_000_000, 0, m).build());
        e.repo.save(qarz("d2", 1_000_000, 1_000_000, m).controlStatus(Shipment.Status.YOPILDI)
                .closeKind(Shipment.CloseKind.TOLOV).build());
        when(e.ms.fetchSalesReturnsUpdated(any())).thenReturn(List.of(
                new MsReturn("r1", 500_000, true, "d1", null),
                new MsReturn("r2", 500_000, true, "d1", null),
                new MsReturn("r3", 100_000, true, "d2", null),
                new MsReturn("r4", 100_000, true, "", null),
                new MsReturn("r5", 100_000, true, "noma", null)));
        when(e.ms.fetchDemand("d1")).thenReturn(demand("d1", 3_000_000, 0, m, "Накд", List.of("r1", "r2"), 0));
        when(e.ms.fetchSalesReturn("r1")).thenReturn(new MsReturn("r1", 500_000, true, "d1", null));
        when(e.ms.fetchSalesReturn("r2")).thenReturn(new MsReturn("r2", 500_000, true, "d1", null));

        e.svc.tick();

        verify(e.ms, times(1)).fetchDemand("d1");
        verify(e.ms, never()).fetchDemand("d2");
        verify(e.ms, never()).fetchDemand("noma");
        verify(e.ms, never()).fetchDemand("");
        assertEquals(1_000_000, e.store.get("d1").getReturnSum());
    }

    /** salesreturn o'qilmadi — tick davom etadi (dueChecks ishlaydi). */
    @Test void pollReturnsFailureDoesNotStopTick() {
        Env e = ControlTestSupport.env();
        tickReady(e);
        LocalDateTime xm = e.now().minusDays(5);
        e.repo.save(Shipment.builder().msId("x").docNo("x").sum(2_000_000).moment(xm).msCreated(xm).agentMsId("A1")
                .agentName("Klient").state("Накд").checkAt(Instant.now().minusSeconds(60)).build());
        when(e.ms.fetchSalesReturnsUpdated(any())).thenThrow(new IllegalStateException("403"));
        when(e.ms.fetchDemand("x")).thenReturn(demand("x", 2_000_000, 0, xm, "Накд"));
        when(e.ms.fetchAgentBalancesSom(any())).thenReturn(Map.of("A1", -2_000_000L));

        e.svc.tick();

        verify(e.ms).fetchSalesReturnsUpdated(any());
        assertEquals(Shipment.Status.QARZ, e.store.get("x").getControlStatus());
    }

    /* ==================== F2: oddiy oqimda qaytarish o'qilmadi — log, davom ==================== */

    /**
     * F2 (oddiy tick/poll): qaytarishni o'qib bo'lmadi — (a) 5xx, (b) faqat salesreturn bo'limiga 403 — otgruzka baribir
     * qo'llanadi (to'lov yangilanadi), qaytarish maydonlari va kaliti eski qoladi (keyingi safar qayta), xato chiqmaydi.
     */
    @Test void returnReadFailureOnNormalApplyKeepsReturnsAndAppliesPayment() {
        for (RuntimeException err : List.of(new IllegalStateException("MoySklad HTTP 503: xato"),
                new uz.kassa.service.moysklad.MsAuthException(403, "https://api.moysklad.ru/api/remap/1.2/entity/salesreturn/r2"))) {
            Env e = ControlTestSupport.env();
            LocalDateTime m = e.now().minusDays(10);
            String oldKey = ReturnSync.key(List.of("r1"));
            e.repo.save(qarz("d1", 3_000_000, 0, m).returnSum(1_000_000).returnsN(1).returnsKey(oldKey).build());
            when(e.ms.fetchSalesReturn("r1")).thenReturn(new MsReturn("r1", 1_000_000, true, "d1", null));
            when(e.ms.fetchSalesReturn("r2")).thenThrow(err);

            e.apply(demand("d1", 3_000_000, 500_000, m, "Накд", List.of("r1", "r2"), 1), false);

            Shipment r = e.store.get("d1");
            assertEquals(500_000, r.getPayedSum(), err.getMessage());
            assertEquals(1_000_000, r.getReturnSum(), err.getMessage());
            assertEquals(1, r.getReturnsN(), err.getMessage());
            assertEquals(oldKey, r.getReturnsKey(), err.getMessage());
            assertEquals(Shipment.Status.QARZ, r.getControlStatus(), err.getMessage());
        }
    }

    /* ==================== F6: dueChecks — to'langan = remain_doc 0 ==================== */

    /** F6: muddatida qaytarish qoldiqni qoplagan KUTILMOQDA — TOLANGAN + TOLOV (balans chegarasi BALANS emas). */
    @Test void dueChecksReturnCoveredRowBecomesTolanganNotBalans() {
        Env e = ControlTestSupport.env();
        tickReady(e);
        LocalDateTime m = e.now().minusDays(5);
        e.repo.save(Shipment.builder().msId("k1").docNo("k1").sum(3_000_000).moment(m).msCreated(m).agentMsId("A1")
                .agentName("Klient").state("Накд").checkAt(Instant.now().minusSeconds(60)).build());
        when(e.ms.fetchDemand("k1")).thenReturn(demand("k1", 3_000_000, 0, m, "Накд", List.of("r1"), 0));
        when(e.ms.fetchSalesReturn("r1")).thenReturn(new MsReturn("r1", 3_000_000, true, "k1", null));
        when(e.ms.fetchAgentBalancesSom(any())).thenReturn(Map.of("A1", 0L));   // eski ta'rif shu balans bilan BALANS qilardi

        e.svc.tick();

        Shipment r = e.store.get("k1");
        assertEquals(Shipment.Status.TOLANGAN, r.getControlStatus());
        assertEquals(Shipment.CloseKind.TOLOV, r.getCloseKind());
        assertNull(r.getCapAt());
        assertNull(r.getCheckAt());
        assertEquals(3_000_000, r.getReturnSum());
        verify(e.notifier, never()).send(anyString(), any(), anyString(), any());
    }

    /** F6: apply — to'liq to'langan KUTILMOQDA TOLANGAN + TOLOV; to'lov o'chsa (remain_doc > 0) kutishga qaytadi. */
    @Test void applyPaidSetsTolovAndRevertsWhenUnpaid() {
        Env e = ControlTestSupport.env();
        LocalDateTime m = e.now().minusDays(1);

        e.apply(demand("p1", 1_000_000, 1_000_000, m, "Накд"), false);

        Shipment r = e.store.get("p1");
        assertEquals(Shipment.Status.TOLANGAN, r.getControlStatus());
        assertEquals(Shipment.CloseKind.TOLOV, r.getCloseKind());

        e.apply(demand("p1", 1_000_000, 0, m, "Накд"), false);

        Shipment r2 = e.store.get("p1");
        assertEquals(Shipment.Status.KUTILMOQDA, r2.getControlStatus());
        assertNull(r2.getCloseKind());
        assertNotNull(r2.getCheckAt());
    }

    /* ==================== F7: qaytarish o'tkazilishi bekor qilindi (Review Focus 3) ==================== */

    /**
     * (a) QARZ qatorda qaytarish o'tkazilmagan bo'ldi — return_sum 0, qoldiq tiklanadi, QARZ, yopilish yo'q;
     * (b) YOPILDI/QAYTARISH qatorda — yopiq qoladi, turi QAYTARISH (qayta ochilmaydi).
     */
    @Test void unappliedReturnReopensRemainButNotQaytarishClose() {
        Env e = ControlTestSupport.env();
        LocalDateTime m = e.now().minusDays(10);
        e.repo.save(qarz("d1", 3_000_000, 0, m).build());
        when(e.ms.fetchSalesReturn("r1")).thenReturn(new MsReturn("r1", 1_000_000, true, "d1", null));
        MsDemand d = demand("d1", 3_000_000, 0, m, "Накд", List.of("r1"), 0);
        e.apply(d, false);
        assertEquals(1_000_000, e.store.get("d1").getReturnSum());
        assertEquals(2_000_000, e.store.get("d1").remain());
        assertEquals(Shipment.Status.QARZ, e.store.get("d1").getControlStatus());

        when(e.ms.fetchSalesReturn("r1")).thenReturn(new MsReturn("r1", 1_000_000, false, "d1", null));
        e.svc.apply(d, false, null, false, true);

        Shipment r = e.store.get("d1");
        assertEquals(0, r.getReturnSum());
        assertEquals(3_000_000, r.remain());
        assertEquals(Shipment.Status.QARZ, r.getControlStatus());
        assertNull(r.getCloseKind());
        assertNull(r.getClosedAt());

        // (b)
        e.repo.save(qarz("d2", 3_000_000, 0, m).controlStatus(Shipment.Status.YOPILDI)
                .closeKind(Shipment.CloseKind.QAYTARISH).closedAt(Instant.now().minusSeconds(3_600))
                .closeReason(RETURN_REASON).returnSum(3_000_000).returnsN(1)
                .returnsKey(ReturnSync.key(List.of("r2"))).build());
        when(e.ms.fetchSalesReturn("r2")).thenReturn(new MsReturn("r2", 3_000_000, false, "d2", null));

        e.svc.apply(demand("d2", 3_000_000, 0, m, "Накд", List.of("r2"), 0), false, null, false, true);

        Shipment q = e.store.get("d2");
        assertEquals(Shipment.Status.YOPILDI, q.getControlStatus());
        assertEquals(Shipment.CloseKind.QAYTARISH, q.getCloseKind());
        assertEquals(RETURN_REASON, q.getCloseReason());
        verify(e.audit, never()).log(any(), eq("OTG_QARZ_YOPILDI"), anyString(), any(), anyString());
        verify(e.audit, never()).log(any(), eq("OTG_QARZ_QAYTA_OCHILDI"), anyString(), any(), anyString());
        verify(e.notifier, never()).send(anyString(), any(), anyString(), any());
    }
}
