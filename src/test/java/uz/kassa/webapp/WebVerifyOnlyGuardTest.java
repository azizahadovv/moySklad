package uz.kassa.webapp;

import org.junit.jupiter.api.Test;
import uz.kassa.bot.NameService;
import uz.kassa.bot.Sender;
import uz.kassa.config.AppProps;
import uz.kassa.domain.AppUser;
import uz.kassa.domain.Role;
import uz.kassa.repo.AppUserRepo;
import uz.kassa.repo.AuditRepo;
import uz.kassa.repo.ClickAccountRepo;
import uz.kassa.repo.DayRepo;
import uz.kassa.repo.KassaRepo;
import uz.kassa.repo.OperationRepo;
import uz.kassa.service.AuditService;
import uz.kassa.service.BusinessException;
import uz.kassa.service.LedgerService;
import uz.kassa.service.control.AgentCheckService;
import uz.kassa.service.control.ClientGapService;
import uz.kassa.service.control.ControlConfig;
import uz.kassa.service.control.ControlNotifier;
import uz.kassa.service.control.ControlRefreshService;
import uz.kassa.service.control.ControlStatsService;
import uz.kassa.service.control.ShipmentControlService;
import uz.kassa.service.moysklad.MoySkladClient;
import uz.kassa.service.moysklad.MoySkladSyncService;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

/** F4: Mini App — verify_only'da 🔄 / ✅ Ёпиш / 🔄 ҳаммаси va 📥 Қайта юклаш ishlamaydi, kirill matn toast'da. */
class WebVerifyOnlyGuardTest {

    private static AppProps verifyProps() {
        AppProps p = new AppProps();
        p.setVerifyOnly(true);
        return p;
    }

    private static final AppUser SA = AppUser.builder().id(1L).role(Role.SUPERADMIN).fullName("SA").telegramId(10L).build();

    @Test void controlActionsRejected() {
        ShipmentControlService ships = mock(ShipmentControlService.class);
        ControlRefreshService refreshSvc = mock(ControlRefreshService.class);
        AdminControlService svc = new AdminControlService(ships, mock(AgentCheckService.class), mock(ControlStatsService.class),
                refreshSvc, mock(ControlNotifier.class), mock(ControlConfig.class), mock(KassaRepo.class),
                mock(ExcelReportService.class), mock(ClientGapService.class), mock(Sender.class), verifyProps());

        assertEquals(AppProps.VERIFY_ONLY_TEXT_CYR, assertThrows(BusinessException.class, () -> svc.refresh(SA, 5)).getMessage());
        assertEquals(AppProps.VERIFY_ONLY_TEXT_CYR, assertThrows(BusinessException.class, () -> svc.close(SA, 5, "x")).getMessage());
        assertEquals(AppProps.VERIFY_ONLY_TEXT_CYR, assertThrows(BusinessException.class, () -> svc.refreshAll(SA)).getMessage());
        verifyNoInteractions(ships, refreshSvc);
    }

    @Test void fullReloadRejected() {
        MoySkladSyncService sync = mock(MoySkladSyncService.class);
        Sender sender = mock(Sender.class);
        AuditService audit = mock(AuditService.class);
        AdminMoySkladService svc = new AdminMoySkladService(mock(MoySkladClient.class), sync, mock(KassaRepo.class),
                mock(ClickAccountRepo.class), mock(AppUserRepo.class), mock(DayRepo.class), mock(OperationRepo.class),
                mock(AuditRepo.class), mock(LedgerService.class), mock(NameService.class), audit, sender,
                mock(ExcelReportService.class), verifyProps());

        assertEquals(AppProps.VERIFY_ONLY_TEXT_CYR, assertThrows(BusinessException.class, () -> svc.reload(SA)).getMessage());
        verifyNoInteractions(sync, sender, audit);
    }
}
