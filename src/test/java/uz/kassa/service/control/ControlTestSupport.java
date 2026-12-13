package uz.kassa.service.control;

import uz.kassa.config.AppProps;
import uz.kassa.domain.AppUser;
import uz.kassa.domain.Setting;
import uz.kassa.domain.Shipment;
import uz.kassa.repo.AppUserRepo;
import uz.kassa.repo.ReminderRepo;
import uz.kassa.repo.ShipmentRepo;
import uz.kassa.repo.SettingRepo;
import uz.kassa.service.AuditService;
import uz.kassa.service.NotifySwitches;
import uz.kassa.service.SettingsService;
import uz.kassa.service.jarima.JarimaService;
import uz.kassa.service.moysklad.MoySkladClient;
import uz.kassa.service.moysklad.MoySkladClient.MsDemand;
import uz.kassa.webapp.ExcelReportService;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * ShipmentControlService testlari uchun umumiy fixture'lar.
 * {@code Env.store} — msId bo'yicha saqlangan otgruzkalar; repo mock'i shu xaritadan o'qiydi/yozadi.
 */
final class ControlTestSupport {

    private ControlTestSupport() {}

    /** Standart otgruzka: docNo=id, klient A1, masul/ega bo'sh, muddat yo'q, o'tkazilgan. */
    static MsDemand demand(String id, long sum, long payed, LocalDateTime moment, String state) {
        return demand(id, sum, payed, moment, state, List.of(), 0);
    }

    static MsDemand demand(String id, long sum, long payed, LocalDateTime moment, String state,
                           List<String> returnIds, int paymentsN) {
        return new MsDemand(id, id, moment, moment, moment, sum, payed, "A1", "Klient", "", "",
                "", "", "", "", state, "", null, "", true, returnIds, paymentsN);
    }

    static Env env() { return new Env(false); }

    /** Prod JPA kabi: repo saqlanganda nusxa oladi va o'qishda nusxa qaytaradi (tranzaksiyasiz — detached). */
    static Env detachedEnv() { return new Env(true); }

    static final class Env {
        final Map<String, Shipment> store = new LinkedHashMap<>();
        /** true — store'da nusxalar: chaqiruvchining qo'lidagi obyekt saqlanmaguncha bazada eski qiymat turadi. */
        final boolean detached;
        private final AtomicLong seq = new AtomicLong();
        final ShipmentRepo repo = mock(ShipmentRepo.class);
        final ReminderRepo reminderRepo = mock(ReminderRepo.class);
        final AppUserRepo userRepo = mock(AppUserRepo.class);
        final MoySkladClient ms = mock(MoySkladClient.class);
        final SettingRepo settingRepo = mock(SettingRepo.class);
        /** settings jadvali: cfg.set yozadi, cfg.get o'qiydi (alohida kalit uchun when(settingRepo.findById(K)) ustun). */
        final Map<String, String> settings = new HashMap<>();
        /** cfg ichidagi AppProps — testlar verifyOnly'ni yoqishi uchun. */
        final AppProps props = new AppProps();
        final ControlConfig cfg;
        final EmployeeLinkService link = mock(EmployeeLinkService.class);
        final ControlNotifier notifier = mock(ControlNotifier.class);
        final AuditService audit = mock(AuditService.class);
        final NotifySwitches sw = mock(NotifySwitches.class);
        final ExcelReportService excel = mock(ExcelReportService.class);
        final JarimaService jarima = mock(JarimaService.class);
        final ShipmentControlService svc;

        Env(boolean detached) {
            this.detached = detached;
            when(settingRepo.findById(any())).thenAnswer(inv -> {
                String key = inv.getArgument(0);
                String v = settings.get(key);
                return v == null ? Optional.empty() : Optional.of(Setting.builder().key(key).value(v).build());
            });
            when(settingRepo.save(any(Setting.class))).thenAnswer(inv -> {
                Setting st = inv.getArgument(0);
                settings.put(st.getKey(), st.getValue());
                return st;
            });
            // Q8 birinchi qo'llash bajarilgan deb — tick/balanceTick testlari tuzatishdan o'tmaydi (FixApplierTest olib tashlaydi)
            settings.put(ControlConfig.FIX_APPLIED, "2026-12-01 00:00:00");
            cfg = new ControlConfig(new SettingsService(settingRepo), props);

            when(repo.save(any(Shipment.class))).thenAnswer(inv -> {
                Shipment s = inv.getArgument(0);
                if (s.getId() == null) s.setId(seq.incrementAndGet());   // JPA IDENTITY kabi
                store.put(s.getMsId(), detached ? copy(s) : s);
                return s;
            });
            when(repo.findByMsId(anyString())).thenAnswer(inv -> Optional.ofNullable(out(store.get(inv.<String>getArgument(0)))));
            when(repo.findById(any())).thenAnswer(inv -> {
                Long id = inv.getArgument(0);
                for (Shipment s : store.values()) if (id != null && id.equals(s.getId())) return Optional.of(out(s));
                return Optional.empty();
            });
            when(repo.findByAgentMsIdAndControlStatusIn(any(), any())).thenAnswer(inv -> {
                String agent = inv.getArgument(0);
                Collection<Shipment.Status> st = inv.getArgument(1);
                List<Shipment> r = new ArrayList<>();
                for (Shipment s : store.values())
                    if (agent != null && agent.equals(s.getAgentMsId()) && st.contains(s.getControlStatus())) r.add(out(s));
                return r;
            });
            when(repo.findCapClosedAgentIds(any())).thenAnswer(inv -> {
                Shipment.CloseKind kind = inv.getArgument(0);
                java.util.LinkedHashSet<String> r = new java.util.LinkedHashSet<>();
                for (Shipment s : store.values())
                    if (s.getCloseKind() == kind && s.getCapAt() != null && s.getAgentMsId() != null) r.add(s.getAgentMsId());
                return new ArrayList<>(r);
            });
            when(repo.findByControlStatusOrderByDueAtAscMomentAsc(any())).thenAnswer(inv -> {
                Shipment.Status st = inv.getArgument(0);
                return byStatus(st);
            });
            when(repo.findByControlStatusAndCheckAtBefore(any(), any())).thenAnswer(inv -> {
                Shipment.Status st = inv.getArgument(0);
                java.time.Instant before = inv.getArgument(1);
                List<Shipment> r = new ArrayList<>();
                for (Shipment s : byStatus(st)) if (s.getCheckAt() != null && s.getCheckAt().isBefore(before)) r.add(s);
                return r;
            });
            when(repo.countByControlStatus(any())).thenAnswer(inv -> (long) byStatus(inv.getArgument(0)).size());
            when(repo.findByClosedByFixTrue()).thenAnswer(inv -> {
                List<Shipment> r = new ArrayList<>();
                for (Shipment s : store.values()) if (s.isClosedByFix()) r.add(out(s));
                return r;
            });

            when(link.resolve(any(), any(), any(), any())).thenReturn(Optional.empty());
            when(link.byName(any())).thenReturn(Optional.empty());
            when(userRepo.findById(any())).thenReturn(Optional.empty());
            when(notifier.forShipment(any(), org.mockito.ArgumentMatchers.anyBoolean())).thenReturn(new HashSet<AppUser>());
            when(sw.on(any())).thenReturn(true);
            when(sw.on(any(), any())).thenReturn(true);

            svc = new ShipmentControlService(repo, reminderRepo, userRepo, ms, cfg, link, notifier, audit, sw, excel, jarima,
                    new ReturnSync(ms), new FixApplier(repo, ms, cfg, notifier, audit));
        }

        /** Test vaqti (nazorat zonasida) — kutish oynasi ichida qolishi uchun «hozir». */
        LocalDateTime now() { return LocalDateTime.now(cfg.zone()); }

        void apply(MsDemand d, boolean silent) { svc.apply(d, silent, null, false); }

        private List<Shipment> byStatus(Shipment.Status st) {
            List<Shipment> r = new ArrayList<>();
            for (Shipment s : store.values()) if (s.getControlStatus() == st) r.add(out(s));
            return r;
        }

        private Shipment out(Shipment s) { return s == null || !detached ? s : copy(s); }

        /** Barcha maydonlarni ko'chirish (Lombok entity, toBuilder yo'q). */
        static Shipment copy(Shipment s) {
            Shipment c = new Shipment();
            try {
                for (java.lang.reflect.Field f : Shipment.class.getDeclaredFields()) {
                    if (java.lang.reflect.Modifier.isStatic(f.getModifiers())) continue;
                    f.setAccessible(true);
                    f.set(c, f.get(s));
                }
            } catch (IllegalAccessException e) { throw new IllegalStateException(e); }
            return c;
        }
    }
}
