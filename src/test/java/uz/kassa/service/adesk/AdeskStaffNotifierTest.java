package uz.kassa.service.adesk;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import uz.kassa.bot.Sender;
import uz.kassa.domain.AppUser;
import uz.kassa.domain.Role;
import uz.kassa.repo.AppUserRepo;
import uz.kassa.service.NotifySwitches;
import uz.kassa.service.adesk.MsAuditReader.MsAuditEvent;
import uz.kassa.service.moysklad.MoySkladClient;
import uz.kassa.service.moysklad.MsAuthException;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * B8 (E13) + 2026-11-30 user: xodim xatosi hujjatni kiritgan/o'zgartirgan xodimga — MoySklad «Кто изменил» (audit, bot emas) →
 * bot foydalanuvchisi (ms_uid), bo'lmasa «Владелец-сотрудник» (ms_employee_id), topilmasa SuperAdmin. SuperAdmin'ga umumiy xulosa.
 */
class AdeskStaffNotifierTest {

    static final LocalDate DAY = LocalDate.of(2026, 11, 28);

    AdeskConfig cfg;
    MsAuditReader audit;
    MoySkladClient ms;
    AppUserRepo users;
    Sender sender;
    NotifySwitches sw;
    AdeskStaffNotifier svc;
    Map<String, String> store;
    AppUser admin, kassir, noTg;

    @BeforeEach
    void setUp() {
        cfg = mock(AdeskConfig.class);
        audit = mock(MsAuditReader.class);
        ms = mock(MoySkladClient.class);
        users = mock(AppUserRepo.class);
        sender = mock(Sender.class);
        sw = mock(NotifySwitches.class);
        store = new HashMap<>();
        when(cfg.zone()).thenReturn(ZoneId.of("Asia/Tashkent"));
        when(cfg.today()).thenReturn(LocalDate.of(2026, 11, 30));
        when(cfg.get(anyString())).thenAnswer(inv -> Optional.ofNullable(store.get((String) inv.getArgument(0))).filter(v -> !v.isBlank()));
        doAnswer(inv -> { store.put(inv.getArgument(0), inv.getArgument(1)); return null; }).when(cfg).set(anyString(), anyString());
        when(sw.on(anyString())).thenReturn(true);
        when(sw.allow(anyString(), any())).thenReturn(true);
        admin = AppUser.builder().id(1L).telegramId(555L).fullName("Aziz").role(Role.SUPERADMIN).build();
        kassir = AppUser.builder().id(2L).telegramId(777L).fullName("Bobomurod").role(Role.KASSIR).msUid("bobomurod@newstarbukhara").build();
        noTg = AppUser.builder().id(3L).fullName("Ozod").role(Role.KASSIR).msEmployeeId("emp-ozod").build();
        when(users.findByRoleAndActiveTrue(Role.SUPERADMIN)).thenReturn(List.of(admin));
        when(users.findFirstByMsUidAndActiveTrue("bobomurod@newstarbukhara")).thenReturn(Optional.of(kassir));
        when(users.findFirstByMsEmployeeIdAndActiveTrue("emp-ozod")).thenReturn(Optional.of(noTg));
        when(audit.history(anyString(), anyString())).thenReturn(List.of());
        svc = new AdeskStaffNotifier(cfg, audit, ms, users, sender, sw);
    }

    static StaffIssue nonFirm(String id, String number) {
        return new StaffIssue(StaffIssue.TR_NONFIRM, "cashout", id, number, DAY, "«Перемещение», олувчи ўз фирмамиз эмас",
                "MoySklad'да статьяни тўғриланг", false);
    }

    static MsAuditEvent ev(String user, String source) {
        return new MsAuditEvent(LocalDateTime.of(2026, 11, 28, 10, 0), user, source, "update", "");
    }

    String sentTo(long chat) {
        ArgumentCaptor<String> t = ArgumentCaptor.forClass(String.class);
        verify(sender, atLeastOnce()).send(eq(chat), t.capture());
        return String.join("\n---\n", t.getAllValues());
    }

    @Test
    void lastHumanEditorGetsTheMessageAndSuperAdminTheSummary() {
        when(audit.history("cashout", "d1")).thenReturn(List.of(ev("jaxongir@newstarbukhara", "remap-1.2"), ev("bobomurod@newstarbukhara", "app")));
        svc.notify(List.of(nonFirm("d1", "02296")));
        String k = sentTo(777L);
        assertTrue(k.contains("№02296") && k.contains("MoySklad'да статьяни тўғриланг"), k);
        String a = sentTo(555L);
        assertTrue(a.contains("№02296") && a.contains("Bobomurod"), a);
    }

    /** Audit'da faqat bot (API) — «Владелец-сотрудник»; xodimda Telegram yo'q — SuperAdmin'ga, ismi bilan. */
    @Test
    void ownerIsUsedWhenOnlyTheBotEditedAndMissingTelegramGoesToSuperAdmin() {
        when(audit.history("cashout", "d1")).thenReturn(List.of(ev("jaxongir@newstarbukhara", "remap-1.2")));
        ObjectNode doc = JsonNodeFactory.instance.objectNode();
        doc.putObject("owner").putObject("meta").put("href", "https://api.moysklad.ru/api/remap/1.2/entity/employee/emp-ozod");
        when(ms.fetchJson("entity/cashout/d1")).thenReturn(doc);
        when(ms.idOf(any())).thenCallRealMethod();
        svc.notify(List.of(nonFirm("d1", "02296")));
        String a = sentTo(555L);
        assertTrue(a.contains("Ozod") && a.contains("Telegram"), a);
        verify(sender, never()).send(eq(777L), anyString());
    }

    /** Adesk'da kiritilgan hujjat: egasi — bot tokeni xodimi, shuning uchun egaga qaralmaydi. */
    @Test
    void adeskOriginSkipsOwnerFallback() {
        StaffIssue i = new StaffIssue(StaffIssue.AD_IN_MS, "cashout", "d2", "00911", DAY, "MoySklad'да ўзгартирилди: summa 12 000 → 10 000",
                "Бу ҳужжат Adesk'да киритилган — ўзгаришни Adesk'да қилинг", true);
        svc.notify(List.of(i));
        verify(ms, never()).fetchJson(anyString());
        assertTrue(sentTo(555L).contains("№00911"));
    }

    @Test
    void forbiddenAuditFallsBackWithoutBreaking() {
        when(audit.history("cashout", "d1")).thenThrow(new MsAuthException(403, "https://ms/entity/cashout/d1/audit"));
        svc.notify(List.of(nonFirm("d1", "02296")));
        assertTrue(sentTo(555L).contains("№02296"));
    }

    /** Adesk tomonidagi xato (MoySklad hujjati yo'q) — faqat SuperAdmin. */
    @Test
    void adeskSideIssueGoesToSuperAdminOnly() {
        svc.notify(List.of(new StaffIssue(StaffIssue.AD_NEW_ACC, null, null, "Карта Ozod", null, "Adesk'да қўлда очилган ҳисоб",
                "MoySklad ҳисобига боғланг ёки архивланг", false)));
        verifyNoInteractions(audit);
        assertTrue(sentTo(555L).contains("Карта Ozod"));
    }

    /** Bir kunda bir marta: hisobot qayta yuborilsa xodimlar ikkinchi marta olmaydi; ertasi kuni — yana. */
    @Test
    void sentOncePerDay() {
        when(audit.history("cashout", "d1")).thenReturn(List.of(ev("bobomurod@newstarbukhara", "app")));
        svc.notify(List.of(nonFirm("d1", "02296")));
        svc.notify(List.of(nonFirm("d1", "02296")));
        verify(sender, times(1)).send(eq(777L), anyString());
        when(cfg.today()).thenReturn(LocalDate.of(2026, 12, 1));
        svc.notify(List.of(nonFirm("d1", "02296")));
        verify(sender, times(2)).send(eq(777L), anyString());
    }

    @Test
    void auditLookupsAreCapped() {
        List<StaffIssue> many = new ArrayList<>();
        for (int i = 0; i < AdeskStaffNotifier.MAX_LOOKUPS + 10; i++) many.add(nonFirm("d" + i, "0" + i));
        svc.notify(many);
        verify(audit, times(AdeskStaffNotifier.MAX_LOOKUPS)).history(anyString(), anyString());
    }

    @Test
    void switchOffSendsNothing() {
        when(sw.on(NotifySwitches.ADESK_XODIM)).thenReturn(false);
        svc.notify(List.of(nonFirm("d1", "02296")));
        verifyNoInteractions(sender);
    }

    @Test
    void queueRoundTripKeepsFields() {
        StaffIssue i = new StaffIssue(StaffIssue.MS_CAT, "cashout", "d|1", "02869", DAY, "статья: A → B\nC", "Adesk'да ўзгартиринг", false);
        List<StaffIssue> back = StaffIssue.parse(StaffIssue.format(List.of(i)));
        assertEquals(1, back.size());
        assertEquals(StaffIssue.MS_CAT, back.get(0).type());
        assertEquals("02869", back.get(0).number());
        assertEquals(DAY, back.get(0).date());
        assertFalse(back.get(0).adOrigin());
    }

    /** «Yuborildimi» — navbatni tozalash shunga qarab (bugun yuborilgan yoki o'chiq — navbat saqlanadi). */
    @Test
    void reportsWhetherTheListWasHandled() {
        assertTrue(svc.notify(List.of(nonFirm("d1", "02296"))));
        assertFalse(svc.notify(List.of(nonFirm("d1", "02296"))), "bugun allaqachon yuborilgan");
        when(cfg.today()).thenReturn(LocalDate.of(2026, 12, 1));
        when(sw.on(NotifySwitches.ADESK_XODIM)).thenReturn(false);
        assertFalse(svc.notify(List.of(nonFirm("d1", "02296"))), "o'chiq");
        assertTrue(svc.notify(List.of()), "bo'sh ro'yxat — ish yo'q");
    }

    /** Navbatdagi voqealar holat xatolaridan oldin — so'rov chegarasi ularga birinchi yetadi. */
    @Test
    void eventsAreLookedUpFirst() {
        List<StaffIssue> l = new ArrayList<>();
        for (int i = 0; i < AdeskStaffNotifier.MAX_LOOKUPS; i++) l.add(nonFirm("s" + i, "1" + i));
        l.add(new StaffIssue(StaffIssue.AD_IN_MS, "cashout", "ev1", "00911", DAY, "o'zgartirildi", "Adesk'да қилинг", true));
        svc.notify(l);
        verify(audit).history("cashout", "ev1");
    }
}
