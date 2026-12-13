package uz.kassa.service.control;

import org.junit.jupiter.api.Test;
import uz.kassa.domain.Reminder;
import uz.kassa.domain.Shipment;
import uz.kassa.service.control.ControlTestSupport.Env;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.when;
import static uz.kassa.service.control.ControlTestSupport.demand;

/** Q11: qarz daftari (Reminder) ko'zgusi — qaytarish va balans chegarasi hisobga olinadi. */
class ReminderMirrorTest {

    private static Reminder reminder(Env e, long amount, long repaid, Reminder.Status st) {
        Reminder r = Reminder.builder().creatorUserId(1L).agentName("Klient").direction(Reminder.Direction.U_QARZDOR)
                .amount(amount).dueDate(LocalDate.now()).source("OTGRUZKA").repaid(repaid).status(st).build();
        r.setId(5L);
        when(e.reminderRepo.save(any(Reminder.class))).thenAnswer(inv -> inv.getArgument(0));
        when(e.reminderRepo.findById(anyLong())).thenReturn(Optional.of(r));
        when(e.reminderRepo.findFirstByShipmentId(any())).thenReturn(Optional.of(r));
        return r;
    }

    private static Shipment qarz(Env e, long sum, LocalDateTime m) {
        return e.repo.save(Shipment.builder().msId("d1").docNo("d1").sum(sum).payedSum(0).moment(m).msCreated(m)
                .agentMsId("A1").agentName("Klient").state("Накд").controlStatus(Shipment.Status.QARZ)
                .debtSince(java.time.Instant.now().minusSeconds(86_400)).build());
    }

    @Test void mirrorSubtractsReturnAndCountsCapAsRepaid() {
        Env e = ControlTestSupport.env();
        LocalDateTime m = e.now().minusDays(3);
        Shipment s = qarz(e, 3_000_000, m);
        s.setReturnSum(1_000_000);   // r1 allaqachon o'qilgan (kalit mos — qayta so'ralmaydi)
        s.setReturnsN(1);
        s.setReturnsKey(ReturnSync.key(List.of("r1")));
        s.setBalanceCap(500_000L);
        Reminder r = reminder(e, 3_000_000, 0, Reminder.Status.FAOL);
        s.setReminderId(5L);
        e.repo.save(s);
        when(e.reminderRepo.findById(anyLong())).thenReturn(Optional.of(r));

        e.apply(demand("d1", 3_000_000, 0, m, "Накд", List.of("r1"), 0), true);

        assertEquals(2_000_000, r.getAmount());
        assertEquals(1_500_000, r.getRepaid());
        assertEquals(500_000, e.store.get("d1").remain());
    }

    @Test void reopenReactivatesReminder() {
        Env e = ControlTestSupport.env();
        when(e.ms.currentToken()).thenReturn("t");
        LocalDateTime m = e.now().minusDays(3);
        Shipment s = qarz(e, 500_000, m);
        s.setControlStatus(Shipment.Status.YOPILDI);
        s.setCloseKind(Shipment.CloseKind.BALANS);
        s.setBalanceCap(0L);
        s.setUnlinkedSum(500_000);
        s.setCapAt(java.time.Instant.now().minusSeconds(3_600));
        s.setClosedAt(java.time.Instant.now().minusSeconds(7_200));
        s.setReminderId(5L);
        e.repo.save(s);
        Reminder r = reminder(e, 500_000, 500_000, Reminder.Status.BAJARILDI);
        when(e.ms.fetchAgentBalancesSom(any())).thenReturn(java.util.Map.of("A1", -300_000L));

        e.svc.balanceTick();

        assertEquals(Shipment.Status.QARZ, e.store.get("d1").getControlStatus());
        assertEquals(Reminder.Status.FAOL, r.getStatus());
        assertEquals(500_000 - 300_000, r.getRepaid());
    }

    @Test void qaytarishCloseSetsAmountMinusReturn() {
        Env e = ControlTestSupport.env();
        LocalDateTime m = e.now().minusDays(10);
        Shipment s = qarz(e, 3_000_000, m);
        s.setReminderId(5L);
        e.repo.save(s);
        Reminder r = reminder(e, 3_000_000, 0, Reminder.Status.FAOL);
        when(e.ms.fetchSalesReturn("r1")).thenReturn(new uz.kassa.service.moysklad.MoySkladClient.MsReturn("r1", 3_000_000, true, "d1", null));

        e.apply(demand("d1", 3_000_000, 0, m, "Накд", List.of("r1"), 0), false);

        assertEquals(Shipment.CloseKind.QAYTARISH, e.store.get("d1").getCloseKind());
        assertEquals(0, r.getAmount());
        assertEquals(Reminder.Status.BAJARILDI, r.getStatus());
    }
}
