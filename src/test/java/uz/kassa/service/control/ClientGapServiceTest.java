package uz.kassa.service.control;

import org.junit.jupiter.api.Test;
import uz.kassa.domain.Shipment;
import uz.kassa.repo.ShipmentRepo;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Klient farqi: MoySklad balansi bot qarzidan qancha katta (faqat saqlangan agentBalance'dan, MS chaqiruvisiz). */
class ClientGapServiceTest {

    private static Shipment row(String docNo, String agentId, String agentName, long sum, Long balance) {
        return Shipment.builder().msId("ms-" + docNo).docNo(docNo).agentMsId(agentId).agentName(agentName)
                .sum(sum).payedSum(0).agentBalance(balance).controlStatus(Shipment.Status.QARZ).build();
    }

    @Test
    void listsOnlyClientsWhoseBalanceExceedsBotDebt() {
        ShipmentRepo repo = mock(ShipmentRepo.class);
        when(repo.findByControlStatusOrderByDueAtAscMomentAsc(Shipment.Status.QARZ)).thenReturn(List.of(
                row("1", "A", "Klient A", 60_000, -300_000L),
                row("2", "A", "Klient A", 40_000, -300_000L),
                row("3", "B", "Klient B", 500_000, -100_000L),
                row("4", "C", "Klient C", 200_000, null),
                row("5", null, "Agentsiz", 100_000, -900_000L)));

        List<ClientGapService.Gap> gaps = new ClientGapService(repo).gaps();

        assertEquals(1, gaps.size(), gaps.toString());
        ClientGapService.Gap g = gaps.get(0);
        assertEquals("A", g.agentMsId());
        assertEquals("Klient A", g.agentName());
        assertEquals(100_000, g.botDebt());
        assertEquals(-300_000L, g.balance());
        assertEquals(200_000, g.extra());
    }

    @Test
    void sortedByExtraDescending() {
        ShipmentRepo repo = mock(ShipmentRepo.class);
        when(repo.findByControlStatusOrderByDueAtAscMomentAsc(Shipment.Status.QARZ)).thenReturn(List.of(
                row("1", "A", "A", 100_000, -150_000L),
                row("2", "B", "B", 100_000, -900_000L)));
        List<ClientGapService.Gap> gaps = new ClientGapService(repo).gaps();
        assertEquals(List.of("B", "A"), gaps.stream().map(ClientGapService.Gap::agentMsId).toList());
    }
}
