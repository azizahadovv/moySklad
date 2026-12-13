package uz.kassa.service.control;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import uz.kassa.domain.Shipment;
import uz.kassa.repo.ShipmentRepo;
import uz.kassa.service.moysklad.MoySkladClient;
import uz.kassa.service.moysklad.MoySkladClient.MsDemand;
import uz.kassa.service.moysklad.MoySkladClient.MsReturn;
import uz.kassa.service.moysklad.MsAuthException;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** 🔍 MoySklad bilan solishtirish (Q10): faqat o'qiydi — bazaga ham, MoySklad'ga ham hech narsa yozmaydi. */
class ControlCompareServiceTest {

    static final LocalDateTime T = LocalDateTime.of(2026, 11, 20, 10, 0);

    ShipmentRepo repo;
    MoySkladClient ms;
    ClientGapService gaps;
    ControlConfig cfg;
    ControlCompareService svc;

    @BeforeEach
    void setUp() {
        repo = mock(ShipmentRepo.class);
        ms = mock(MoySkladClient.class);
        gaps = mock(ClientGapService.class);
        cfg = mock(ControlConfig.class);
        when(cfg.zone()).thenReturn(ZoneId.of("Asia/Tashkent"));
        svc = new ControlCompareService(repo, ms, gaps, cfg);
    }

    private static Shipment row(String msId, String agentId, long sum, long payed, long ret, Long balance) {
        return Shipment.builder().msId(msId).docNo("D-" + msId).agentMsId(agentId).agentName("Klient " + agentId)
                .sum(sum).payedSum(payed).returnSum(ret).agentBalance(balance).moment(T)
                .controlStatus(Shipment.Status.QARZ).build();
    }

    private static MsDemand demand(String id, String agentId, long sum, long payed, List<String> returnIds) {
        return demand(id, agentId, sum, payed, returnIds, true);
    }

    private static MsDemand demand(String id, String agentId, long sum, long payed, List<String> returnIds, boolean applicable) {
        return new MsDemand(id, "D-" + id, T, T, T, sum, payed, agentId, "Klient " + agentId, "", "",
                "", "", "", "", "Карз", "", null, "", applicable, returnIds, 0);
    }

    private void open(Shipment... rows) {
        when(repo.findByControlStatusOrderByDueAtAscMomentAsc(Shipment.Status.QARZ)).thenReturn(List.of(rows));
    }

    @Test
    void compareFlagsPayedMismatch() {
        open(row("m1", "A", 15_100_000, 0, 0, -20_000_000L),
             row("m2", "A", 2_000_000, 500_000, 0, -20_000_000L));
        when(ms.fetchDemand("m1")).thenReturn(demand("m1", "A", 15_100_000, 15_100_000, List.of()));
        when(ms.fetchDemand("m2")).thenReturn(demand("m2", "A", 2_000_000, 500_000, List.of("r1", "r2", "r3")));
        when(ms.fetchSalesReturn("r1")).thenReturn(new MsReturn("r1", 400_000, true, "m2", null));
        when(ms.fetchSalesReturn("r2")).thenReturn(new MsReturn("r2", 900_000, false, "m2", null));   // o'tkazilmagan
        when(ms.fetchSalesReturn("r3")).thenReturn(null);                                            // o'chirilgan
        when(ms.fetchAgentBalancesSom(any())).thenReturn(Map.of("A", -20_000_000L));

        ControlCompareService.CompareResult r = svc.compareAll();

        ControlCompareService.RowDiff a = r.rows().get(0);
        assertTrue(a.note().contains("to'lov"), a.note());
        assertEquals("D-m1", a.docNo());
        assertEquals("Klient A", a.agent());
        assertEquals(0, a.botPayed());
        assertEquals(15_100_000, a.msPayed());
        assertEquals(15_100_000, a.botRemain());
        assertEquals(0, a.msRemain());
        ControlCompareService.RowDiff b = r.rows().get(1);
        assertEquals("qaytarish", b.note());
        assertEquals(0, b.botReturn());
        assertEquals(400_000, b.msReturn());
        assertEquals(1_500_000, b.botRemain());
        assertEquals(1_100_000, b.msRemain());

        assertEquals(2, r.s().rows());
        assertEquals(2, r.s().rowsDiffering());
        assertEquals(16_600_000, r.s().botTotal());
        assertEquals(1_100_000, r.s().msTotal());
        // klient: bot qarzi 16 600 000, balans −20 000 000 → balansda qo'shimcha 3 400 000
        assertEquals(1, r.clients().size());
        ControlCompareService.ClientDiff c = r.clients().get(0);
        assertEquals("Klient A", c.agent());
        assertEquals(16_600_000, c.botDebt());
        assertEquals(-20_000_000L, c.balance());
        assertEquals(3_400_000, c.extra());
        assertEquals(1, r.s().clientsOver());
        assertEquals(3_400_000, r.s().extraTotal());
        assertEquals(0, r.s().rowsUnread());
        assertEquals(0, r.s().clientsNoBalance());
        assertNull(r.sample());
    }

    @Test
    void compareDoesNotWriteRepo() {
        Shipment capped = row("m1", "A", 2_000_000, 0, 0, -500_000L);
        capped.setBalanceCap(500_000L);
        open(capped);
        when(ms.fetchDemand("m1")).thenReturn(demand("m1", "A", 2_000_000, 0, List.of()));
        when(ms.fetchAgentBalancesSom(any())).thenReturn(Map.of("A", -500_000L));

        ControlCompareService.CompareResult r = svc.compareAll();

        // hujjat darajasida teng: balans chegarasi qator farqi emas
        assertEquals("", r.rows().get(0).note());
        assertEquals(2_000_000, r.rows().get(0).botRemain());
        assertEquals(2_000_000, r.rows().get(0).msRemain());
        assertEquals(0, r.s().rowsDiffering());
        // klient bo'yicha — ro'yxatdagi qarz (chegara bilan)
        assertEquals(500_000, r.clients().get(0).botDebt());
        assertEquals(0, r.clients().get(0).extra());
        assertEquals(0, r.s().clientsOver());

        verify(repo, never()).save(any());
        verify(repo, never()).saveAll(any());
        verify(repo, never()).delete(any());
        verify(ms, never()).fetchSalesReturnsUpdated(any());
        assertEquals(500_000, capped.getBalanceCap());   // qator o'zgarmagan
        assertEquals(0, capped.getPayedSum());
    }

    @Test
    void deletedDemandNoted() {
        open(row("m1", "A", 1_000_000, 0, 0, null));
        when(ms.fetchDemand("m1")).thenReturn(null);
        when(ms.fetchAgentBalancesSom(any())).thenReturn(Map.of());   // balans o'qilmadi

        ControlCompareService.CompareResult r = svc.compareAll();

        ControlCompareService.RowDiff d = r.rows().get(0);
        assertEquals("o'chirilgan", d.note());
        assertEquals(0, d.msSum());
        assertEquals(0, d.msPayed());
        assertEquals(0, d.msRemain());
        assertEquals(1_000_000, d.botRemain());
        assertEquals(1, r.s().rowsDiffering());
        assertEquals(0, r.s().rowsUnread());
        assertNull(r.clients().get(0).balance());
        assertEquals(0, r.clients().get(0).extra());
        assertEquals(1, r.s().clientsNoBalance());
    }

    @Test
    void unappliedDemandNotedWithZeroMsRemain() {
        open(row("m1", "A", 1_000_000, 0, 0, null));
        when(ms.fetchDemand("m1")).thenReturn(demand("m1", "A", 1_000_000, 0, List.of(), false));
        when(ms.fetchAgentBalancesSom(any())).thenReturn(Map.of());

        ControlCompareService.RowDiff d = svc.compareAll().rows().get(0);

        assertEquals("o'tkazilmagan", d.note());
        assertEquals(1_000_000, d.msSum());
        assertEquals(0, d.msRemain());
    }

    @Test
    void readFailureIsNotedButAuthFailureAborts() {
        open(row("m1", "A", 1_000_000, 0, 0, null), row("m2", "A", 300_000, 0, 0, null));
        when(ms.fetchDemand("m1")).thenThrow(new IllegalStateException("MoySklad 502"));
        when(ms.fetchDemand("m2")).thenReturn(demand("m2", "A", 300_000, 0, List.of()));
        when(ms.fetchAgentBalancesSom(any())).thenReturn(Map.of());

        ControlCompareService.CompareResult r = svc.compareAll();
        assertEquals("o'qilmadi", r.rows().get(0).note());
        assertEquals("", r.rows().get(1).note());
        assertEquals(2, r.s().rows());
        assertEquals(1, r.s().rowsUnread());
        assertEquals(0, r.s().rowsDiffering());   // o'qilmagan qator farq emas
        assertEquals(300_000, r.s().msTotal());   // faqat o'qilgan qator
        assertEquals(300_000, r.s().botTotal());  // jamilar bir xil qatorlar bo'yicha

        doThrow(new MsAuthException(401, "https://ms.test/entity/demand/m1")).when(ms).fetchDemand("m1");
        assertThrows(MsAuthException.class, () -> svc.compareAll());
    }

    @Test
    void clientWithoutBalanceIsCountedNotTreatedAsNoGap() {
        open(row("m1", "A", 1_000_000, 0, 0, null), row("m2", "B", 2_000_000, 0, 0, null));
        when(ms.fetchDemand("m1")).thenReturn(demand("m1", "A", 1_000_000, 0, List.of()));
        when(ms.fetchDemand("m2")).thenReturn(demand("m2", "B", 2_000_000, 0, List.of()));
        when(ms.fetchAgentBalancesSom(any())).thenReturn(Map.of("A", -1_600_000L));   // B o'qilmadi (429 / ruxsat yo'q)

        ControlCompareService.Summary s = svc.compareAll().s();

        assertEquals(1, s.clientsNoBalance());
        assertEquals(1, s.clientsOver());          // faqat A
        assertEquals(600_000, s.extraTotal());     // B qo'shilmagan
    }

    @Test
    void manyConsecutiveReadFailuresAbort() {
        List<Shipment> rows = new ArrayList<>();
        for (int i = 0; i < 12; i++) rows.add(row("m" + i, "A", 1_000, 0, 0, null));
        open(rows.toArray(new Shipment[0]));
        when(ms.fetchDemand(anyString())).thenThrow(new IllegalStateException("tarmoq yo'q"));

        assertThrows(IllegalStateException.class, () -> svc.compareAll());
        verify(ms, times(ControlCompareService.MAX_FAILS_IN_ROW)).fetchDemand(anyString());
    }

    @Test
    void sampleSplitsGap() {
        when(gaps.gaps()).thenReturn(List.of(new ClientGapService.Gap("A", "Klient A", 500_000, -3_000_000L, 2_500_000)));
        when(ms.fetchSalesReturnsUpdated(ControlCompareService.SAMPLE_FROM)).thenReturn(List.of(
                new MsReturn("u1", 500_000, true, "", null, "A"),          // asossiz — A
                new MsReturn("u2", 700_000, false, "", null, "A"),         // o'tkazilmagan — hisobga olinmaydi
                new MsReturn("u3", 900_000, true, "", null, "B"),          // boshqa klient
                new MsReturn("r2", 1_500_000, true, "d2", null, "A")));    // d2 ga bog'langan
        when(ms.fetchDemandsByMomentForAgent(eq(ControlCompareService.SAMPLE_FROM), any(), eq("A"))).thenReturn(List.of(
                demand("d1", "A", 1_000_000, 0, List.of()),                 // to'lanmagan 1 000 000
                demand("d2", "A", 2_000_000, 500_000, List.of("r2")),       // qaytarish bilan to'liq yopilgan
                demand("d3", "A", 800_000, 800_000, List.of()),             // to'langan
                demand("d4", "A", 5_000_000, 0, List.of(), false)));        // o'tkazilmagan — hisobga olinmaydi
        when(ms.fetchAgentBalancesSom(any())).thenReturn(Map.of("A", -3_000_000L));

        ControlCompareService.SampleResult r = svc.sample(List.of());

        assertEquals(1, r.rows().size());
        ControlCompareService.SampleRow a = r.rows().get(0);
        assertEquals("A", a.agentId());
        assertEquals("Klient A", a.agent());
        assertEquals(-3_000_000L, a.balance());
        assertEquals(new ControlCompareService.Part(1, 1_000_000), a.unpaidDemands());
        assertEquals(new ControlCompareService.Part(1, 500_000), a.unlinkedReturns());
        // qarz = unpaid − asossiz qaytarish + izohsiz → 3 000 000 − 1 000 000 + 500 000
        assertEquals(2_500_000, a.unexplained());
        assertEquals(3_000_000, r.debtTotal());
        assertEquals(1_000_000, r.unpaidTotal());
        assertEquals(500_000, r.unlinkedTotal());
        assertEquals(2_500_000, r.unexplainedTotal());
        assertEquals(0, r.clientsNoBalance());
        verify(ms, never()).fetchSalesReturn(anyString());   // bog'langan qaytarish ro'yxatdan olinadi
        verify(ms, times(1)).fetchSalesReturnsUpdated(any());
        verify(repo, never()).save(any());
    }

    @Test
    void sampleDefaultsToTopTenAndFetchesMissingReturn() {
        List<ClientGapService.Gap> top = new ArrayList<>();
        for (int i = 0; i < 12; i++) top.add(new ClientGapService.Gap("A" + i, "Klient " + i, 0, -1_000L, 1_000L - i));
        when(gaps.gaps()).thenReturn(top);
        when(ms.fetchSalesReturnsUpdated(any())).thenReturn(List.of());
        when(ms.fetchDemandsByMomentForAgent(any(), any(), anyString())).thenReturn(List.of());
        when(ms.fetchDemandsByMomentForAgent(any(), any(), eq("A0"))).thenReturn(List.of(
                demand("d1", "A0", 1_000, 0, List.of("old"))));
        when(ms.fetchSalesReturn("old")).thenReturn(new MsReturn("old", 400, true, "d1", null));
        when(ms.fetchAgentBalancesSom(any())).thenReturn(Map.of());   // balans o'qilmadi

        ControlCompareService.SampleResult r = svc.sample(List.of());

        assertEquals(10, r.rows().size());
        verify(ms, times(10)).fetchDemandsByMomentForAgent(any(), any(), anyString());
        verify(ms, never()).fetchDemandsByMomentForAgent(any(), any(), eq("A10"));
        ControlCompareService.SampleRow a0 = r.rows().get(0);
        assertEquals(new ControlCompareService.Part(1, 600), a0.unpaidDemands());
        assertNull(a0.balance());
        assertEquals(0, a0.unexplained());   // balans noma'lum — izohsiz farq hisoblanmaydi
        assertEquals(10, r.clientsNoBalance());
        assertEquals(0, r.unpaidTotal());    // balanssizlar jamiga kirmaydi
    }

    @Test
    void sampleExcludesClientWithoutBalanceFromTotals() {
        when(ms.fetchSalesReturnsUpdated(any())).thenReturn(List.of(
                new MsReturn("uA", 100_000, true, "", null, "A"),
                new MsReturn("uB", 700_000, true, "", null, "B")));
        when(ms.fetchDemandsByMomentForAgent(any(), any(), eq("A"))).thenReturn(List.of(demand("dA", "A", 400_000, 0, List.of())));
        when(ms.fetchDemandsByMomentForAgent(any(), any(), eq("B"))).thenReturn(List.of(demand("dB", "B", 900_000, 0, List.of())));
        when(ms.fetchAgentBalancesSom(any())).thenReturn(Map.of("A", -1_000_000L));   // B balansi o'qilmadi

        ControlCompareService.SampleResult r = svc.sample(List.of("A", "B"));

        assertEquals(2, r.rows().size());                // B ro'yxatda qoladi
        ControlCompareService.SampleRow b = r.rows().get(1);
        assertEquals("B", b.agentId());
        assertNull(b.balance());
        assertEquals(new ControlCompareService.Part(1, 900_000), b.unpaidDemands());
        assertEquals(0, b.unexplained());
        assertEquals(1, r.clientsNoBalance());
        // jamilar faqat A bo'yicha: 1 000 000 − 400 000 + 100 000 = 700 000
        assertEquals(1_000_000, r.debtTotal());
        assertEquals(400_000, r.unpaidTotal());
        assertEquals(100_000, r.unlinkedTotal());
        assertEquals(700_000, r.unexplainedTotal());
    }

    @Test
    void guardAllowsOneRunAtATime() {
        assertTrue(svc.tryStart());
        assertFalse(svc.tryStart());
        svc.finish();
        assertTrue(svc.tryStart());
        svc.finish();
    }
}
