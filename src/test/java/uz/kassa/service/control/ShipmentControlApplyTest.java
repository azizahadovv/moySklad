package uz.kassa.service.control;

import org.junit.jupiter.api.Test;
import uz.kassa.domain.Shipment;
import uz.kassa.service.control.ControlTestSupport.Env;

import java.time.LocalDateTime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static uz.kassa.service.control.ControlTestSupport.demand;

/** ShipmentControlService.apply — mavjud xatti-harakat (harness orqali). */
class ShipmentControlApplyTest {

    @Test void paidDemandBecomesTolangan() {
        Env e = ControlTestSupport.env();
        LocalDateTime now = e.now();
        e.apply(demand("d1", 1_000_000, 1_000_000, now, "Накд"), false);
        assertEquals(Shipment.Status.TOLANGAN, e.store.get("d1").getControlStatus());
    }

    @Test void unpaidDemandWaitsGrace() {
        Env e = ControlTestSupport.env();
        LocalDateTime now = e.now();
        e.apply(demand("d2", 1_000_000, 0, now, "Накд"), false);
        assertEquals(Shipment.Status.KUTILMOQDA, e.store.get("d2").getControlStatus());
        assertNotNull(e.store.get("d2").getCheckAt());
    }
}
