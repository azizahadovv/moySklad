package uz.kassa.service.control;

import org.junit.jupiter.api.Test;
import uz.kassa.domain.AppUser;
import uz.kassa.domain.Role;
import uz.kassa.domain.Shipment;
import uz.kassa.repo.AgentCheckRepo;
import uz.kassa.repo.AppUserRepo;
import uz.kassa.repo.AuditRepo;
import uz.kassa.repo.ShipmentRepo;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Q11: «undirildi» statistikasi — faqat haqiqiy yopilishlar. */
class ControlStatsKindTest {

    private static Shipment closed(String id, Shipment.CloseKind kind, boolean byFix) {
        Shipment s = Shipment.builder().msId(id).docNo(id).sum(1_000_000).agentName("K")
                .controlStatus(Shipment.Status.YOPILDI).closeKind(kind).build();
        s.setClosedByFix(byFix);
        s.setOwnerUserId(7L);
        return s;
    }

    @Test void countsOnlyRealCollections() {
        ShipmentRepo shipRepo = mock(ShipmentRepo.class);
        AgentCheckRepo agentRepo = mock(AgentCheckRepo.class);
        AuditRepo auditRepo = mock(AuditRepo.class);
        AppUserRepo userRepo = mock(AppUserRepo.class);
        ControlNotifier notifier = mock(ControlNotifier.class);
        when(agentRepo.findAll()).thenReturn(List.of());
        when(userRepo.findAll()).thenReturn(List.of());
        when(shipRepo.findByControlStatusOrderByDueAtAscMomentAsc(any())).thenReturn(List.of());
        when(auditRepo.countByUserAndAction(any(), any())).thenReturn(List.of());
        when(shipRepo.findByControlStatusAndClosedAtAfter(any(), any())).thenReturn(List.of(
                closed("a", Shipment.CloseKind.TOLOV, false),
                closed("b", Shipment.CloseKind.BALANS, false),
                closed("c", Shipment.CloseKind.QAYTARISH, false),
                closed("d", Shipment.CloseKind.BALANS, true),
                closed("e", Shipment.CloseKind.BEKOR, false),
                closed("f", null, false)));
        AppUser admin = new AppUser();
        admin.setRole(Role.SUPERADMIN);

        List<ControlStatsService.Row> rows = new ControlStatsService(agentRepo, shipRepo, auditRepo, userRepo, notifier).rows(admin, 30);

        assertEquals(1, rows.size());
        assertEquals(3, rows.get(0).qarzClosed);          // TOLOV + BALANS + null
        assertEquals(1, rows.get(0).qarzClosedBalans);
    }
}
