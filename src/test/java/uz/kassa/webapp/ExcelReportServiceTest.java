package uz.kassa.webapp;

import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Test;
import uz.kassa.bot.NameService;
import uz.kassa.config.AppProps;
import uz.kassa.domain.Kassa;
import uz.kassa.repo.CategoryRepo;
import uz.kassa.repo.KassaRepo;
import uz.kassa.repo.OperationRepo;
import uz.kassa.service.LedgerService;
import uz.kassa.service.control.ControlCompareService;
import uz.kassa.service.moysklad.MoySkladClient;

import java.io.ByteArrayInputStream;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Kassa Excel (01.11.2026): MoySklad otdeliga bog'lanmagan kassa uchun boshqa otdellar hujjatlari chiqmaydi; «Izoh» varag'i bor. */
class ExcelReportServiceTest {

    static final LocalDate D = LocalDate.of(2026, 10, 31);

    @Test
    void unboundKassaDoesNotLeakOtherOtdelDocsAndHasHelpSheet() throws Exception {
        LedgerService ledger = mock(LedgerService.class, RETURNS_DEEP_STUBS);
        when(ledger.today()).thenReturn(D);
        OperationRepo opRepo = mock(OperationRepo.class);
        when(opRepo.byPeriod(any(), any())).thenReturn(List.of());
        MoySkladClient ms = mock(MoySkladClient.class);
        when(ms.fetchGroups()).thenReturn(new java.util.LinkedHashMap<>());
        when(ms.fetchDocsByMoment(anyString(), any(), any())).thenReturn(List.of(new MoySkladClient.MsExpense(
                "id-1", "00777", D, 50_000_00, "", "boshqa-otdel", "", "", "Begona kontragent", "", "", 1.0, true, "")));
        ExcelReportService svc = new ExcelReportService(new AppProps(), ledger, mock(KassaRepo.class), opRepo,
                mock(CategoryRepo.class), mock(NameService.class), ms);

        Kassa k = new Kassa();
        k.setId(7L); k.setName("Сервис 2");   // moyskladGroupId yo'q

        try (XSSFWorkbook wb = new XSSFWorkbook(new ByteArrayInputStream(svc.build(D, D, k)))) {
            Sheet msSheet = wb.getSheet("MoySklad");
            StringBuilder all = new StringBuilder();
            for (Row r : msSheet) r.forEach(c -> all.append(c.toString()).append(' '));
            assertFalse(all.toString().contains("00777"), "boshqa otdel hujjati chiqmasligi kerak: " + all);
            assertTrue(all.toString().contains("bog'lanmagan"), all.toString());
            assertNotNull(wb.getSheet("Izoh"));
        }
    }

    private static ExcelReportService svc() {
        return new ExcelReportService(new AppProps(), mock(LedgerService.class), mock(KassaRepo.class),
                mock(OperationRepo.class), mock(CategoryRepo.class), mock(NameService.class), mock(MoySkladClient.class));
    }

    @Test
    void debtsSheetHasDocDateDaysReturnAndUnlinkedColumns() throws Exception {
        uz.kassa.domain.Shipment s = uz.kassa.domain.Shipment.builder().msId("m1").docNo("D-1").agentName("Klient")
                .agentPhone("").sum(1_000_000).payedSum(300_000).returnSum(150_000).unlinkedSum(70_000)
                .moment(java.time.LocalDateTime.now().minusDays(5)).state("Qarz")
                .controlStatus(uz.kassa.domain.Shipment.Status.QARZ).build();
        byte[] x = svc().buildDebts(List.of(s), id -> "u", id -> "k", java.time.ZoneId.of("Asia/Tashkent"));
        try (XSSFWorkbook wb = new XSSFWorkbook(new ByteArrayInputStream(x))) {
            Sheet sh = wb.getSheet("Qarzdorlar");
            List<String> head = new java.util.ArrayList<>();
            sh.getRow(0).forEach(c -> head.add(c.getStringCellValue()));
            assertTrue(head.contains("Otgruzkadan (kun)"), head.toString());
            assertTrue(head.contains("Qaytarish"), head.toString());
            assertTrue(head.contains("Bog'lanmagan to'lov"), head.toString());
            assertFalse(head.contains("Qarzda (kun)"), head.toString());
            assertEquals("Qoldiq", head.get(8));
            assertEquals("Qaytarish", head.get(9));
            assertEquals("Bog'lanmagan to'lov", head.get(10));
            Row r = sh.getRow(1);
            assertEquals(s.remain(), (long) r.getCell(8).getNumericCellValue());
            assertEquals(150_000, (long) r.getCell(9).getNumericCellValue());
            assertEquals(70_000, (long) r.getCell(10).getNumericCellValue());
            int daysCol = head.indexOf("Otgruzkadan (kun)");
            assertEquals(5, (long) r.getCell(daysCol).getNumericCellValue());
            assertEquals(1, wb.getNumberOfSheets());
        }
    }

    @Test
    void gapListAddsSecondSheet() throws Exception {
        var gap = new uz.kassa.service.control.ClientGapService.Gap("A", "Klient A", 100_000, -300_000L, 200_000);
        byte[] x = svc().buildDebts(List.of(), id -> "u", id -> "k", java.time.ZoneId.of("Asia/Tashkent"), List.of(gap));
        try (XSSFWorkbook wb = new XSSFWorkbook(new ByteArrayInputStream(x))) {
            Sheet sh = wb.getSheet("Klient farqi");
            assertNotNull(sh);
            assertEquals("Balansda qo'shimcha", sh.getRow(0).getCell(3).getStringCellValue());
            assertEquals(1, sh.getLastRowNum());
            assertEquals("Klient A", sh.getRow(1).getCell(0).getStringCellValue());
            assertEquals(100_000, (long) sh.getRow(1).getCell(1).getNumericCellValue());
            assertEquals(-300_000, (long) sh.getRow(1).getCell(2).getNumericCellValue());
            assertEquals(200_000, (long) sh.getRow(1).getCell(3).getNumericCellValue());
        }
    }

    private static List<String> sheetNames(XSSFWorkbook wb) {
        List<String> out = new java.util.ArrayList<>();
        for (int i = 0; i < wb.getNumberOfSheets(); i++) out.add(wb.getSheetName(i));
        return out;
    }

    /** «Xulosa» varag'i: 0-ustun nom, 1-ustun qiymat. */
    private static Map<String, org.apache.poi.ss.usermodel.Cell> summary(XSSFWorkbook wb) {
        Map<String, org.apache.poi.ss.usermodel.Cell> m = new java.util.LinkedHashMap<>();
        for (Row r : wb.getSheet("Xulosa")) m.put(r.getCell(0).getStringCellValue(), r.getCell(1));
        return m;
    }

    @Test
    void compareWorkbookHasSheetsAndSummaryRows() throws Exception {
        var row = new ControlCompareService.RowDiff("D-1", "Klient A", 1_000_000, 1_000_000, 0, 600_000,
                0, 0, 1_000_000, 400_000, "to'lov");
        var cl = new ControlCompareService.ClientDiff("Klient A", 1_000_000, -1_500_000L, 500_000);
        var unread = new ControlCompareService.ClientDiff("Klient B", 200_000, null, 0);
        var s = new ControlCompareService.Summary(1, 1, 2, 1_000_000, 400_000, 1, 500_000, 1);
        var smp = new ControlCompareService.SampleResult(List.of(new ControlCompareService.SampleRow("A", "Klient A",
                -3_000_000L, new ControlCompareService.Part(1, 1_000_000), new ControlCompareService.Part(1, 500_000), 2_500_000)),
                3_000_000, 1_000_000, 500_000, 2_500_000, 3);

        byte[] x = svc().buildCompare(new ControlCompareService.CompareResult(List.of(row), List.of(cl, unread), s, smp));
        try (XSSFWorkbook wb = new XSSFWorkbook(new ByteArrayInputStream(x))) {
            assertEquals(List.of("Qatorlar", "Klientlar", "Namuna", "Xulosa"), sheetNames(wb));
            Sheet q = wb.getSheet("Qatorlar");
            assertEquals("Izoh", q.getRow(0).getCell(10).getStringCellValue());
            assertEquals("D-1", q.getRow(1).getCell(0).getStringCellValue());
            assertEquals(600_000, (long) q.getRow(1).getCell(5).getNumericCellValue());
            assertEquals(400_000, (long) q.getRow(1).getCell(9).getNumericCellValue());
            assertEquals("to'lov", q.getRow(1).getCell(10).getStringCellValue());
            Sheet k = wb.getSheet("Klientlar");
            assertEquals("Balansda qo'shimcha", k.getRow(0).getCell(3).getStringCellValue());
            assertEquals(-1_500_000, (long) k.getRow(1).getCell(2).getNumericCellValue());
            assertNull(k.getRow(2).getCell(2), "o'qilmagan balans — bo'sh katak");
            Sheet n = wb.getSheet("Namuna");
            assertEquals("Izohsiz farq", n.getRow(0).getCell(6).getStringCellValue());
            assertEquals(1, (long) n.getRow(1).getCell(2).getNumericCellValue());
            assertEquals(2_500_000, (long) n.getRow(1).getCell(6).getNumericCellValue());

            Map<String, org.apache.poi.ss.usermodel.Cell> sum = summary(wb);
            assertEquals(1, (long) sum.get("Qatorlar (QARZ)").getNumericCellValue());
            assertEquals(1, (long) sum.get("Farqli qatorlar").getNumericCellValue());
            assertEquals(2, (long) sum.get("O'qilmagan qatorlar").getNumericCellValue());
            assertEquals(1, (long) sum.get("Balanssiz klientlar").getNumericCellValue());
            assertEquals(3, (long) sum.get("Namuna: balanssiz klient").getNumericCellValue());
            assertEquals(1_000_000, (long) sum.get("Bot qoldig'i").getNumericCellValue());
            assertEquals(400_000, (long) sum.get("MoySklad qoldig'i").getNumericCellValue());
            assertEquals(1, (long) sum.get("Balansda qo'shimcha (klient)").getNumericCellValue());
            assertEquals(500_000, (long) sum.get("Balansda qo'shimcha (so'm)").getNumericCellValue());
            assertEquals(1, (long) sum.get("Namuna: klient").getNumericCellValue());
            assertEquals(3_000_000, (long) sum.get("Namuna: balansdagi qarz").getNumericCellValue());
            assertEquals(1_000_000, (long) sum.get("Namuna: to'lanmagan otgruzka").getNumericCellValue());
            assertEquals(500_000, (long) sum.get("Namuna: asossiz qaytarish").getNumericCellValue());
            assertEquals(2_500_000, (long) sum.get("Namuna: izohsiz farq").getNumericCellValue());
            assertTrue(sum.containsKey("Izoh"), sum.keySet().toString());
            assertTrue(sum.get("Izoh (namuna)").getStringCellValue().contains("+ asossiz qaytarish"),
                    sum.get("Izoh (namuna)").getStringCellValue());
        }

        // to'liq solishtirish (namunasiz) — 3 varaq; faqat namuna — 2 varaq
        try (XSSFWorkbook wb = new XSSFWorkbook(new ByteArrayInputStream(svc().buildCompare(
                new ControlCompareService.CompareResult(List.of(row), List.of(cl), s, null))))) {
            assertEquals(List.of("Qatorlar", "Klientlar", "Xulosa"), sheetNames(wb));
            assertFalse(summary(wb).containsKey("Namuna: klient"));
        }
        try (XSSFWorkbook wb = new XSSFWorkbook(new ByteArrayInputStream(svc().buildCompare(
                new ControlCompareService.CompareResult(List.of(), List.of(), null, smp))))) {
            assertEquals(List.of("Namuna", "Xulosa"), sheetNames(wb));
            assertFalse(summary(wb).containsKey("Qatorlar (QARZ)"));
        }
    }
}
