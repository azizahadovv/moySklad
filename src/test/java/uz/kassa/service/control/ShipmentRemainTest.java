package uz.kassa.service.control;

import org.junit.jupiter.api.Test;
import uz.kassa.domain.Shipment;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ShipmentRemainTest {

    @Test void remainSubtractsReturnAndCapsByBalance() {
        Shipment s = Shipment.builder().sum(10_770_000).payedSum(10_647_000).build();
        assertEquals(123_000, s.remain());
        s.setReturnSum(123_000);            assertEquals(0, s.remainDoc());
        s.setReturnSum(0); s.setBalanceCap(50_000L); assertEquals(50_000, s.remain());
        s.setBalanceCap(900_000L);          assertEquals(123_000, s.remain());   // cap > doc → doc
    }
}
