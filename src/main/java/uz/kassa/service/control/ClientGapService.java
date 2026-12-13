package uz.kassa.service.control;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import uz.kassa.domain.Shipment;
import uz.kassa.repo.ShipmentRepo;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Klient farqi: MoySklad kontragent balansi bot hisoblagan qarzdan qancha katta.
 * MoySklad'ga murojaat QILMAYDI — qatorlarda saqlangan agentBalance'dan foydalanadi.
 */
@Service
@RequiredArgsConstructor
public class ClientGapService {

    private final ShipmentRepo repo;

    /** extra = max(0, −balans − botDebt); balans noma'lum bo'lsa 0. */
    public record Gap(String agentMsId, String agentName, long botDebt, Long balance, long extra) {}

    public List<Gap> gaps() {
        Map<String, List<Shipment>> byAgent = new LinkedHashMap<>();
        for (Shipment s : repo.findByControlStatusOrderByDueAtAscMomentAsc(Shipment.Status.QARZ)) {
            if (s.getAgentMsId() == null) continue;
            byAgent.computeIfAbsent(s.getAgentMsId(), k -> new ArrayList<>()).add(s);
        }
        List<Gap> out = new ArrayList<>();
        for (Map.Entry<String, List<Shipment>> e : byAgent.entrySet()) {
            long botDebt = 0;
            Long balance = null;
            String name = "";
            for (Shipment s : e.getValue()) {
                botDebt += s.remain();
                if (balance == null && s.getAgentBalance() != null) balance = s.getAgentBalance();
                if (name.isBlank() && s.getAgentName() != null) name = s.getAgentName();
            }
            long extra = balance == null ? 0 : Math.max(0, -balance - botDebt);
            if (extra > 0) out.add(new Gap(e.getKey(), name, botDebt, balance, extra));
        }
        out.sort(Comparator.comparingLong(Gap::extra).reversed());
        return out;
    }
}
