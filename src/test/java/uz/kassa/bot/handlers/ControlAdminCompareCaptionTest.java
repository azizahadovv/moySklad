package uz.kassa.bot.handlers;

import org.junit.jupiter.api.Test;
import uz.kassa.service.control.ControlCompareService;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** 🔍 Solishtirish captionlari: qisman o'qilgan natija «farq yo'q» bo'lib ko'rinmasin. */
class ControlAdminCompareCaptionTest {

    @Test
    void compareCaptionShowsUnreadLineOnlyWhenNeeded() {
        String full = ControlAdminHandler.compareCaption(new ControlCompareService.Summary(10, 2, 0, 0, 0, 1, 500_000, 0));
        assertFalse(full.contains("O'qilmadi"), full);
        assertTrue(full.contains("balansda qo'shimcha: <b>500 000</b> so'm"), full);

        String partial = ControlAdminHandler.compareCaption(new ControlCompareService.Summary(10, 2, 3, 0, 0, 0, 0, 4));
        assertTrue(partial.contains("\nO'qilmadi: <b>3</b> qator · balanssiz: <b>4</b> klient"), partial);
        assertFalse(partial.contains("⚠️"), "bitta status prefiksi qoidasi: " + partial);
    }

    @Test
    void sampleCaptionShowsNoBalanceLineOnlyWhenNeeded() {
        var ok = new ControlCompareService.SampleResult(List.of(), 3_000_000, 1_000_000, 500_000, 2_500_000, 0);
        assertFalse(ControlAdminHandler.sampleCaption(ok).contains("Balanssiz"));
        var part = new ControlCompareService.SampleResult(List.of(), 3_000_000, 1_000_000, 500_000, 2_500_000, 2);
        String t = ControlAdminHandler.sampleCaption(part);
        assertTrue(t.contains("Izohsiz farq: <b>2 500 000</b> so'm"), t);
        assertTrue(t.contains("\nBalanssiz: <b>2</b> klient (jamiga kirmadi)"), t);
    }
}
