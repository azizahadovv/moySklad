package uz.kassa.service.control;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import uz.kassa.domain.Shipment;
import uz.kassa.repo.ShipmentRepo;
import uz.kassa.service.moysklad.MoySkladClient;
import uz.kassa.service.moysklad.MoySkladClient.MsDemand;
import uz.kassa.service.moysklad.MoySkladClient.MsReturn;
import uz.kassa.service.moysklad.MsAuthException;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 🔍 MoySklad bilan solishtirish (Q10, SuperAdmin → 🕵️ Назорат). FAQAT O'QIYDI: bazaga ham (repo.save yo'q),
 * sozlamalarga ham, MoySklad'ga ham hech narsa yozmaydi; ShipmentControlService/ReturnSync chaqirilmaydi —
 * faqat MoySkladClient'ning o'qish metodlari. So'rovlar ketma-ket, 36/3 s darvozasi MoySkladHttp'da.
 *
 * <ul>
 *   <li>{@link #compareAll()} — har QARZ qator uchun otgruzka ({@code fetchDemand}) va uning qaytarishlari
 *       ({@code fetchSalesReturn}) qayta o'qiladi, kontragent balanslari bitta to'plam so'rovida.</li>
 *   <li>{@link #sample(List)} — berilgan kontragentlar (bo'sh — «balansda qo'shimcha» eng katta 10 tasi)
 *       uchun 01.07.2024 dan barcha otgruzkalar, qaytarishlar va balans: farq tarkibi.</li>
 * </ul>
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class ControlCompareService {

    /** Namuna oynasi boshi (spec Q4/Q10: 01.07.2024). */
    static final LocalDateTime SAMPLE_FROM = LocalDateTime.of(2024, 7, 1, 0, 0);
    /** Standart namuna hajmi. */
    static final int SAMPLE_TOP = 10;
    /** Shuncha qator ketma-ket o'qilmasa — MoySklad ishlamayapti, solishtirish to'xtaydi. */
    static final int MAX_FAILS_IN_ROW = 10;
    /** O'qishda xato bo'lgan qator belgisi — farq ham, jami ham emas (Summary.rowsUnread). */
    static final String UNREAD = "o'qilmadi";

    private final ShipmentRepo repo;
    private final MoySkladClient ms;
    private final ClientGapService gaps;
    private final ControlConfig cfg;

    /** Bir vaqtda bitta solishtirish (to'liq yoki namuna). */
    private final AtomicBoolean running = new AtomicBoolean(false);

    /**
     * Bitta QARZ qator: bot ↔ MoySklad. Qoldiqlar HUJJAT bo'yicha (balans chegarasisiz):
     * {@code botRemain = Shipment.remainDoc()}, {@code msRemain = max(0, msSum − msPayed − msReturn)};
     * MoySklad'da o'chirilgan yoki o'tkazilmagan otgruzka uchun msRemain = 0.
     * note — qisqa belgilar ", " bilan: «to'lov», «qaytarish», «summa» (shu maydon farq qiladi), «o'chirilgan»
     * (fetchDemand null), «o'tkazilmagan» (applicable=false), «o'qilmadi» (o'qishda xato); teng bo'lsa "".
     */
    public record RowDiff(String docNo, String agent, long botSum, long msSum, long botPayed, long msPayed,
                          long botReturn, long msReturn, long botRemain, long msRemain, String note) {}

    /**
     * Klient: botDebt = Σ {@code Shipment.remain()} (ro'yxatdagi qarz, balans chegarasi bilan), balance — MoySklad
     * kontragent balansi (manfiy = qarzdor; null — o'qilmadi), extra = max(0, −balance − botDebt) «balansda qo'shimcha»
     * (balans null bo'lsa 0).
     */
    public record ClientDiff(String agent, long botDebt, Long balance, long extra) {}

    /**
     * rows — barcha QARZ qatorlar soni; rowsDiffering — o'qilgan qatorlardan note bo'sh bo'lmaganlari;
     * rowsUnread — «o'qilmadi» qatorlar (rowsDiffering va jamilarga KIRMAYDI);
     * botTotal / msTotal — o'qilgan qatorlar bo'yicha Σ botRemain / Σ msRemain (hujjat bo'yicha);
     * clientsOver — extra > 0 klientlar soni; extraTotal — Σ extra (faqat balansi o'qilgan klientlar);
     * clientsNoBalance — balansi o'qilmagan klientlar (extra hisoblanmagan).
     */
    public record Summary(int rows, int rowsDiffering, int rowsUnread, long botTotal, long msTotal,
                          int clientsOver, long extraTotal, int clientsNoBalance) {}

    /** Hujjatlar soni va summasi. */
    public record Part(int n, long sum) {}

    /**
     * Namuna — bitta klient. unpaidDemands — 01.07.2024 dan o'tkazilgan otgruzkalar, {@code payedSom + qaytarish < sumSom}
     * (summa = Σ qoldiq); unlinkedReturns — asossiz (otgruzkaga bog'lanmagan), o'tkazilgan qaytarishlar.
     * {@code unexplained = max(0, max(0, −balance) − unpaidDemands.sum + unlinkedReturns.sum)} — «hujjatsiz qoldiq»
     * (korrektirovka, 01.07.2024 dan oldingi otgruzka va h.k.). Ayniyat: qarz = unpaid − unlinkedReturns + unexplained —
     * MoySklad'da qaytarish kontragent balansini OSHIRADI (qarzni kamaytiradi), shuning uchun asossiz qaytarish
     * «balansda qo'shimcha»ni izohlay olmaydi, aksincha uning ortida shuncha ko'p hujjatsiz qarz bor.
     * Bog'lanmagan to'lovlar alohida ajratilmaydi (ular ham qarzni kamaytiradi; unpaid qarzdan oshsa unexplained 0).
     * balance null (o'qilmadi) — unexplained 0, qator jamilarga kirmaydi.
     */
    public record SampleRow(String agentId, String agent, Long balance, Part unpaidDemands, Part unlinkedReturns,
                            long unexplained) {}

    /**
     * Namuna natijasi: qatorlar (balanssizlari ham) + jami FAQAT balansi o'qilgan klientlar bo'yicha
     * (debtTotal = Σ max(0, −balance)); clientsNoBalance — balansi o'qilmagan, jamiga kirmagan klientlar.
     */
    public record SampleResult(List<SampleRow> rows, long debtTotal, long unpaidTotal, long unlinkedTotal,
                               long unexplainedTotal, int clientsNoBalance) {}

    /**
     * Excel uchun yig'ma. To'liq solishtirish: rows/clients/s to'la, sample null. Faqat namuna: rows/clients bo'sh,
     * s null, sample to'la.
     */
    public record CompareResult(List<RowDiff> rows, List<ClientDiff> clients, Summary s, SampleResult sample) {}


    /* ---------- bir vaqtda bitta ---------- */

    /** true — boshlash mumkin (bayroq olindi); false — boshqa solishtirish ketmoqda. */
    public boolean tryStart() { return running.compareAndSet(false, true); }

    public void finish() { running.set(false); }


    /* ---------- to'liq solishtirish ---------- */

    public CompareResult compareAll() {
        List<Shipment> open = repo.findByControlStatusOrderByDueAtAscMomentAsc(Shipment.Status.QARZ);
        List<RowDiff> rows = new ArrayList<>();
        Map<String, Long> botDebt = new LinkedHashMap<>();
        Map<String, String> names = new HashMap<>();
        int failsInRow = 0;
        for (Shipment s : open) {
            RowDiff d;
            try {
                d = compareRow(s);
                failsInRow = 0;
            } catch (MsAuthException e) {
                throw e;
            } catch (RuntimeException e) {
                log.warn("Solishtirish: otgruzka {} o'qilmadi: {}", s.getDocNo(), e.getMessage());
                if (++failsInRow >= MAX_FAILS_IN_ROW)
                    throw new IllegalStateException("MoySklad o'qilmayapti (ketma-ket " + failsInRow + " qator): "
                            + e.getMessage(), e);
                d = new RowDiff(s.getDocNo(), agentName(s), s.getSum(), 0, s.getPayedSum(), 0,
                        s.getReturnSum(), 0, s.remainDoc(), 0, UNREAD);
            }
            rows.add(d);
            String a = s.getAgentMsId();
            if (a != null && !a.isBlank()) {
                botDebt.merge(a, s.remain(), Long::sum);
                names.merge(a, agentName(s), (x, y) -> x.isBlank() ? y : x);
            }
        }

        Map<String, Long> bal = botDebt.isEmpty() ? Map.of() : ms.fetchAgentBalancesSom(botDebt.keySet());
        List<ClientDiff> clients = new ArrayList<>();
        for (Map.Entry<String, Long> e : botDebt.entrySet()) {
            Long b = bal.get(e.getKey());
            long extra = b == null ? 0 : Math.max(0, -b - e.getValue());
            String name = names.getOrDefault(e.getKey(), "");
            clients.add(new ClientDiff(name.isBlank() ? e.getKey() : name, e.getValue(), b, extra));
        }
        clients.sort(Comparator.comparingLong(ClientDiff::extra).reversed());

        int differing = 0, unread = 0, over = 0, noBalance = 0;
        long botTotal = 0, msTotal = 0, extraTotal = 0;
        for (RowDiff d : rows) {
            if (UNREAD.equals(d.note())) { unread++; continue; }   // farq ham, jami ham emas
            if (!d.note().isEmpty()) differing++;
            botTotal += d.botRemain();
            msTotal += d.msRemain();
        }
        for (ClientDiff c : clients) {
            if (c.balance() == null) noBalance++;
            else if (c.extra() > 0) { over++; extraTotal += c.extra(); }
        }
        return new CompareResult(rows, clients,
                new Summary(rows.size(), differing, unread, botTotal, msTotal, over, extraTotal, noBalance), null);
    }

    private RowDiff compareRow(Shipment s) {
        MsDemand d = ms.fetchDemand(s.getMsId());
        if (d == null)
            return new RowDiff(s.getDocNo(), agentName(s), s.getSum(), 0, s.getPayedSum(), 0,
                    s.getReturnSum(), 0, s.remainDoc(), 0, "o'chirilgan");
        long msReturn = 0;
        for (String id : d.returnIds()) {
            MsReturn r = ms.fetchSalesReturn(id);
            if (r != null && r.applicable()) msReturn += r.sumSom();
        }
        long msRemain = d.applicable() ? Math.max(0, d.sumSom() - d.payedSom() - msReturn) : 0;
        List<String> note = new ArrayList<>();
        if (!d.applicable()) note.add("o'tkazilmagan");
        if (d.payedSom() != s.getPayedSum()) note.add("to'lov");
        if (msReturn != s.getReturnSum()) note.add("qaytarish");
        if (d.sumSom() != s.getSum()) note.add("summa");
        return new RowDiff(s.getDocNo(), agentName(s), s.getSum(), d.sumSom(), s.getPayedSum(), d.payedSom(),
                s.getReturnSum(), msReturn, s.remainDoc(), msRemain, String.join(", ", note));
    }

    private static String agentName(Shipment s) {
        return s.getAgentName() == null ? "" : s.getAgentName();
    }


    /* ---------- namuna ---------- */

    /** agentIds bo'sh/null — ClientGapService.gaps() dan «balansda qo'shimcha» eng katta {@value #SAMPLE_TOP} tasi. */
    public SampleResult sample(List<String> agentIds) {
        Map<String, String> agents = new LinkedHashMap<>();   // id → nom
        if (agentIds == null || agentIds.isEmpty()) {
            for (ClientGapService.Gap g : gaps.gaps()) {
                if (agents.size() >= SAMPLE_TOP) break;
                agents.put(g.agentMsId(), g.agentName() == null ? "" : g.agentName());
            }
        } else {
            for (String id : agentIds) if (id != null && !id.isBlank()) agents.putIfAbsent(id, "");
        }
        if (agents.isEmpty()) return new SampleResult(List.of(), 0, 0, 0, 0, 0);

        // Qaytarishlar BIR MARTA o'qiladi: bog'langanlari — id bo'yicha kesh, asossizlari — kontragent bo'yicha.
        Map<String, MsReturn> returnsById = new HashMap<>();
        Map<String, Part> unlinked = new HashMap<>();
        for (MsReturn r : ms.fetchSalesReturnsUpdated(SAMPLE_FROM)) {
            returnsById.put(r.id(), r);
            boolean noBasis = r.demandId() == null || r.demandId().isBlank();
            if (r.applicable() && noBasis && agents.containsKey(r.agentId()))
                unlinked.merge(r.agentId(), new Part(1, r.sumSom()), (x, y) -> new Part(x.n() + y.n(), x.sum() + y.sum()));
        }
        Map<String, Long> bal = ms.fetchAgentBalancesSom(agents.keySet());
        LocalDateTime now = LocalDateTime.now(cfg.zone());

        List<SampleRow> rows = new ArrayList<>();
        long debtTotal = 0, unpaidTotal = 0, unlinkedTotal = 0, unexplainedTotal = 0;
        int noBalance = 0;
        for (Map.Entry<String, String> e : agents.entrySet()) {
            String id = e.getKey(), name = e.getValue();
            int un = 0;
            long us = 0;
            for (MsDemand d : ms.fetchDemandsByMomentForAgent(SAMPLE_FROM, now, id)) {
                if (name.isBlank() && d.agentName() != null) name = d.agentName();
                if (!d.applicable()) continue;
                long left = d.sumSom() - d.payedSom() - returnSum(d.returnIds(), returnsById);
                if (left > 0) { un++; us += left; }
            }
            Part unpaid = new Part(un, us);
            Part noBasis = unlinked.getOrDefault(id, new Part(0, 0));
            Long b = bal.get(id);
            if (b == null) {   // balans o'qilmadi — ro'yxatda qoladi, jamiga kirmaydi (jami bir-biriga mos bo'lsin)
                rows.add(new SampleRow(id, name.isBlank() ? id : name, null, unpaid, noBasis, 0));
                noBalance++;
                continue;
            }
            long debt = Math.max(0, -b);
            long unexplained = Math.max(0, debt - unpaid.sum() + noBasis.sum());
            rows.add(new SampleRow(id, name.isBlank() ? id : name, b, unpaid, noBasis, unexplained));
            debtTotal += debt;
            unpaidTotal += unpaid.sum();
            unlinkedTotal += noBasis.sum();
            unexplainedTotal += unexplained;
        }
        return new SampleResult(rows, debtTotal, unpaidTotal, unlinkedTotal, unexplainedTotal, noBalance);
    }

    /** Σ o'tkazilgan qaytarishlar: avval keshdan, topilmasa bitta GET (null — o'chirilgan, hisobga olinmaydi). */
    private long returnSum(List<String> ids, Map<String, MsReturn> cache) {
        long sum = 0;
        for (String id : ids) {
            MsReturn r = cache.containsKey(id) ? cache.get(id) : ms.fetchSalesReturn(id);
            if (r != null && r.applicable()) sum += r.sumSom();
        }
        return sum;
    }
}
