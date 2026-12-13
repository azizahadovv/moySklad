package uz.kassa.scheduler;

import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.test.util.ReflectionTestUtils;
import uz.kassa.config.AppProps;
import uz.kassa.service.control.ShipmentControlService;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Q12: verify_only rejimida rejalashtirilgan ishlar hech narsa qilmaydi. Jobs ning 40+ bog'liqligi o'rniga CALLS_REAL_METHODS mock. */
class JobsVerifyOnlyTest {

    private Jobs jobs(boolean verifyOnly, ShipmentControlService shipmentSvc) {
        Jobs j = mock(Jobs.class, Mockito.CALLS_REAL_METHODS);
        AppProps props = new AppProps();
        props.setVerifyOnly(verifyOnly);
        ReflectionTestUtils.setField(j, "props", props);
        ReflectionTestUtils.setField(j, "shipmentSvc", shipmentSvc);
        return j;
    }

    @Test
    void jobsSkipWhenVerifyOnly() {
        ShipmentControlService svc = mock(ShipmentControlService.class);
        jobs(true, svc).controlShipments();
        verifyNoInteractions(svc);
    }

    @Test
    void jobsRunWhenNotVerifyOnly() {
        ShipmentControlService svc = mock(ShipmentControlService.class);
        jobs(false, svc).controlShipments();
        verify(svc).tick();
    }

    @Test
    void gateFollowsProps() {
        AppProps p = new AppProps();
        assertFalse(Jobs.gate(p));
        p.setVerifyOnly(true);
        assertTrue(Jobs.gate(p));
    }
}
