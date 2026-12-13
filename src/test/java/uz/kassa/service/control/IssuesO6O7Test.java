package uz.kassa.service.control;

import org.junit.jupiter.api.Test;
import uz.kassa.domain.Shipment;
import uz.kassa.service.control.ControlTestSupport.Env;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static uz.kassa.service.control.ControlTestSupport.demand;

/** O6 (Возврат, hujjat yo'q) va O7 (Тулов килинди, lekin to'lanmagan). */
class IssuesO6O7Test {

    private Shipment ship(Env e, String id, long sum, long payed, String state) {
        e.apply(demand(id, sum, payed, e.now(), state), false);
        return e.store.get(id);
    }

    @Test void vozvratWithoutDocumentGetsO6() {
        Env e = ControlTestSupport.env();
        Shipment s = ship(e, "r1", 1_000_000, 0, "Возврат");
        s.setReturnsN(0);
        assertTrue(e.svc.evaluateIssues(s).contains("O6"));
        s.setReturnsN(1);
        assertFalse(e.svc.evaluateIssues(s).contains("O6"));
    }

    /** 2d: O6 faqat qaytarishlar haqiqatan o'qilganda (returnsKey bor) — o'qilmagan (null) qatorda yo'q. */
    @Test void o6RequiresReturnsRead() {
        Env e = ControlTestSupport.env();
        Shipment s = ship(e, "r3", 1_000_000, 0, "Возврат");
        s.setReturnsN(0);
        s.setReturnsKey(null);
        assertFalse(e.svc.evaluateIssues(s).contains("O6"));
        s.setReturnsKey("");
        assertTrue(e.svc.evaluateIssues(s).contains("O6"));
    }

    @Test void tulovKilindiUnpaidGetsO7() {
        Env e = ControlTestSupport.env();
        Shipment s = ship(e, "t1", 1_000_000, 0, "Тулов килинди");
        assertTrue(e.svc.evaluateIssues(s).contains("O7"));
        s.setPayedSum(1_000_000);
        assertFalse(e.svc.evaluateIssues(s).contains("O7"));
    }

    @Test void o7LabelMentionsLinkedWhenPaymentsExist() {
        Env e = ControlTestSupport.env();
        Shipment s = ship(e, "t2", 1_000_000, 0, "Тулов килинди");
        s.setIssues("O7");
        s.setPaymentsN(0);
        assertTrue(ShipmentControlService.issueLabels(s).contains("to'lov bog'lanmagan"));
        s.setPaymentsN(1);
        assertTrue(ShipmentControlService.issueLabels(s).contains("bog'langan, o'tkazilmagan"));
    }

    @Test void rulesOffHonoured() {
        Env e = ControlTestSupport.env();
        Shipment s = ship(e, "r2", 1_000_000, 0, "Возврат");
        s.setReturnsN(0);
        org.mockito.Mockito.when(e.settingRepo.findById(ControlConfig.SHIP_RULES_OFF)).thenReturn(java.util.Optional.of(
                uz.kassa.domain.Setting.builder().key(ControlConfig.SHIP_RULES_OFF).value("O2,O4,O6").build()));
        assertFalse(e.svc.evaluateIssues(s).contains("O6"));
    }
}
