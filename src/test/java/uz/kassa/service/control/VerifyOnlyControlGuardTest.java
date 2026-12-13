package uz.kassa.service.control;

import org.junit.jupiter.api.Test;
import uz.kassa.domain.AppUser;
import uz.kassa.domain.Role;
import uz.kassa.domain.Shipment;
import uz.kassa.service.control.ControlTestSupport.Env;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static uz.kassa.service.control.ControlTestSupport.demand;

/**
 * F4 / Q12: verify_only (test bot) — nazorat oqimi tugma va Mini App orqali ham ishlamaydi: tick, balanceTick,
 * 🔄 (refresh), ✅ Yopish (closeManual), 🔄 Yangilash (ControlRefreshService.start). Faqat 🔍 solishtirish qoladi.
 */
class VerifyOnlyControlGuardTest {

    /** tick/balanceTick oxirigacha yetadigan holat (token, eski yuklash va V25 bajarilgan, QARZ qator bor). */
    private static Env ready(boolean verifyOnly) {
        Env e = ControlTestSupport.detachedEnv();
        e.props.setVerifyOnly(verifyOnly);
        when(e.ms.currentToken()).thenReturn("t");
        e.settings.put(ControlConfig.LOADED_SINCE, e.cfg.since().toString());
        e.settings.put(ControlConfig.ISSUES_BACKFILLED, "1");
        LocalDateTime m = e.now().minusDays(5);
        e.repo.save(Shipment.builder().msId("q1").docNo("q1").sum(2_000_000).moment(m).msCreated(m).agentMsId("A1")
                .agentName("Klient").state("Накд").controlStatus(Shipment.Status.QARZ)
                .debtSince(Instant.now().minusSeconds(86_400)).build());
        when(e.ms.fetchDemand("q1")).thenReturn(demand("q1", 2_000_000, 2_000_000, m, "Накд"));   // MoySklad'da to'langan
        when(e.ms.fetchAgentBalancesSom(any())).thenReturn(Map.of("A1", 0L));
        when(e.ms.fetchAgentBalanceSom(anyString())).thenReturn(0L);
        return e;
    }

    @Test void tickAndBalanceTickDoNothing() {
        Env e = ready(true);

        e.svc.tick();
        e.svc.balanceTick();

        verify(e.ms, never()).fetchDemandsUpdated(any());
        verify(e.ms, never()).fetchAgentBalancesSom(any());
        verify(e.ms, never()).fetchDemand(anyString());
        assertEquals(Shipment.Status.QARZ, e.store.get("q1").getControlStatus());
    }

    /** Nazorat: shu holat verify_only'siz oqimni oxirigacha yuritadi — yuqoridagi test bo'sh emas. */
    @Test void sameSetupRunsWithoutVerifyOnly() {
        Env e = ready(false);

        e.svc.tick();
        e.svc.balanceTick();

        verify(e.ms).fetchDemandsUpdated(any());
        verify(e.ms).fetchDemand("q1");
        assertEquals(Shipment.Status.YOPILDI, e.store.get("q1").getControlStatus());
    }

    /** Q8 birinchi qo'llash ham verify_only'da boshlanmaydi. */
    @Test void fixDoesNotStartUnderVerifyOnly() {
        Env e = ready(true);
        e.settings.remove(ControlConfig.FIX_APPLIED);

        e.svc.tick();

        assertTrue(e.cfg.get(ControlConfig.FIX_TOTAL_BEFORE).isEmpty());
        assertTrue(e.cfg.get(ControlConfig.FIX_APPLIED).isEmpty());
        verify(e.ms, never()).fetchDemand(anyString());
    }

    @Test void refreshAndCloseManualLeaveRowUntouched() {
        Env e = ready(true);
        Shipment q = e.store.get("q1");
        AppUser sa = AppUser.builder().id(1L).role(Role.SUPERADMIN).fullName("SA").build();

        assertTrue(e.svc.verifyOnly());
        e.svc.refresh(q);
        assertEquals("VERIFY_ONLY", e.svc.closeManual(q, sa, "kassada naqd"));

        Shipment r = e.store.get("q1");
        assertEquals(Shipment.Status.QARZ, r.getControlStatus());
        assertNull(r.getCloseKind());
        assertEquals(0, r.getPayedSum());
        verify(e.ms, never()).fetchDemand(anyString());
        verify(e.ms, never()).fetchAgentBalanceSom(anyString());
    }

    @Test void manualRefreshAllSkipped() {
        Env e = ready(true);
        AgentCheckService agents = mock(AgentCheckService.class);
        AtomicBoolean ran = new AtomicBoolean(false);

        long r = new ControlRefreshService(agents, e.svc).start(() -> ran.set(true));

        assertEquals(-1, r);
        verifyNoInteractions(agents);
        assertFalse(ran.get());
        verify(e.ms, never()).fetchDemandsUpdated(any());
    }
}
