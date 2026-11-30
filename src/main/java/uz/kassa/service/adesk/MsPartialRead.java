package uz.kassa.service.adesk;

import uz.kassa.service.moysklad.MsAuthException;

import java.util.List;
import java.util.Set;

/**
 * Pul hujjatlari qisman o'qildi: {@link #entities()} turlari MoySklad'da 403 (ruxsat yo'q), qolganlari {@link #docs()} da.
 * 2026-11-29 user qarori: 403 — faqat o'sha bo'lim to'xtaydi (kursori joyida, bog'lanishlari o'chirilmaydi), qolganlari ishlaydi.
 * 401 — bunday emas: butun o'qish {@link MsAuthException} bilan to'xtaydi.
 */
public class MsPartialRead extends MsAuthException {

    private final List<AdeskMsReader.MsMoneyDoc> docs;
    private final Set<String> entities;

    public MsPartialRead(List<AdeskMsReader.MsMoneyDoc> docs, Set<String> entities) {
        super(403, "entity/" + String.join(",", entities));
        this.docs = List.copyOf(docs);
        this.entities = Set.copyOf(entities);
    }

    public List<AdeskMsReader.MsMoneyDoc> docs() { return docs; }

    public Set<String> entities() { return entities; }
}
