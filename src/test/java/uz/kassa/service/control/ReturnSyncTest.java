package uz.kassa.service.control;

import org.junit.jupiter.api.Test;
import uz.kassa.domain.Shipment;
import uz.kassa.service.moysklad.MoySkladClient;
import uz.kassa.service.moysklad.MoySkladClient.MsReturn;
import uz.kassa.service.moysklad.MsAuthException;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.List;
import java.util.Random;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

class ReturnSyncTest {

    private static Shipment ship() { return Shipment.builder().msId("d1").sum(3_000_000).build(); }

    /** Kutilgan kalit — koddan mustaqil: saralangan, vergul bilan qo'shilgan id'lar SHA-256 (kichik hex). */
    private static String sha(String joined) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(joined.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) { throw new IllegalStateException(e); }
    }

    @Test void sumsApplicableReturnsOnly() {
        MoySkladClient ms = mock(MoySkladClient.class);
        when(ms.fetchSalesReturn("r1")).thenReturn(new MsReturn("r1", 1_000_000, true, "d1", null));
        when(ms.fetchSalesReturn("r2")).thenReturn(new MsReturn("r2", 500_000, false, "d1", null));
        Shipment s = ship();
        assertTrue(new ReturnSync(ms).sync(s, List.of("r2", "r1")));
        assertEquals(1_000_000, s.getReturnSum());
        assertEquals(2, s.getReturnsN());
        assertEquals(sha("r1,r2"), s.getReturnsKey());
        assertFalse(new ReturnSync(ms).sync(s, List.of("r1", "r2")));
        verify(ms, times(1)).fetchSalesReturn("r1");
    }

    @Test void forceRereadsAndUnappliedDropsFromSum() {
        MoySkladClient ms = mock(MoySkladClient.class);
        when(ms.fetchSalesReturn("r1")).thenReturn(new MsReturn("r1", 1_000_000, true, "d1", null));
        Shipment s = ship();
        ReturnSync rs = new ReturnSync(ms);
        rs.sync(s, List.of("r1"));
        assertEquals(1_000_000, s.getReturnSum());
        when(ms.fetchSalesReturn("r1")).thenReturn(new MsReturn("r1", 1_000_000, false, "d1", null));
        assertFalse(rs.sync(s, List.of("r1")));
        assertEquals(1_000_000, s.getReturnSum());
        assertTrue(rs.sync(s, List.of("r1"), true));
        assertEquals(0, s.getReturnSum());
        assertEquals(1, s.getReturnsN());
    }

    /** 2c: bog'langan qaytarish yo'q — so'rovsiz «o'qilgan» (kalit "", null emas); takroriy chaqiruv o'zgartirmaydi. */
    @Test void emptyIdsMarksReadWithoutRequest() {
        MoySkladClient ms = mock(MoySkladClient.class);
        Shipment s = ship();
        assertNull(s.getReturnsKey());
        assertTrue(new ReturnSync(ms).sync(s, List.of()));
        assertEquals("", s.getReturnsKey());
        assertEquals(0, s.getReturnSum());
        assertEquals(0, s.getReturnsN());
        assertFalse(new ReturnSync(ms).sync(s, List.of()));
        assertFalse(new ReturnSync(ms).sync(s, null, true));   // force ham so'rovsiz
        verifyNoInteractions(ms);
    }

    @Test void unlinkedReturnsResetFields() {
        MoySkladClient ms = mock(MoySkladClient.class);
        Shipment s = ship();
        s.setReturnSum(700_000); s.setReturnsN(1); s.setReturnsKey(sha("r1"));
        assertTrue(new ReturnSync(ms).sync(s, List.of()));
        assertEquals(0, s.getReturnSum());
        assertEquals(0, s.getReturnsN());
        assertEquals("", s.getReturnsKey());
        verifyNoInteractions(ms);
    }

    @Test void deletedReturnNotCountedButKeyKept() {
        MoySkladClient ms = mock(MoySkladClient.class);
        when(ms.fetchSalesReturn("r1")).thenReturn(new MsReturn("r1", 400_000, true, "d1", null));
        when(ms.fetchSalesReturn("r2")).thenReturn(null);
        Shipment s = ship();
        assertTrue(new ReturnSync(ms).sync(s, List.of("r1", "r2")));
        assertEquals(400_000, s.getReturnSum());
        assertEquals(1, s.getReturnsN());
        assertEquals(sha("r1,r2"), s.getReturnsKey());
    }

    /** 2b: o'qishda xato (429/5xx/tarmoq) — «o'qilmadi» signali (ReturnReadException), maydonlar va kalit o'zgarmaydi. */
    @Test void readErrorSignalsNotReadAndLeavesFieldsUnchanged() {
        MoySkladClient ms = mock(MoySkladClient.class);
        when(ms.fetchSalesReturn("r1")).thenReturn(new MsReturn("r1", 400_000, true, "d1", null));
        when(ms.fetchSalesReturn("r2")).thenThrow(new IllegalStateException("MoySklad HTTP 429: limit"));
        Shipment s = ship();
        s.setReturnSum(5); s.setReturnsN(9); s.setReturnsKey("old");
        ReturnSync.ReturnReadException ex = assertThrows(ReturnSync.ReturnReadException.class,
                () -> new ReturnSync(ms).sync(s, List.of("r1", "r2")));
        assertTrue(ex.getMessage().contains("HTTP 429"));
        assertEquals(5, s.getReturnSum());
        assertEquals(9, s.getReturnsN());
        assertEquals("old", s.getReturnsKey());
    }

    /** 2a: token/ruxsat (401/403) yutilmaydi — MsAuthException o'zi chiqadi, maydonlar o'zgarmaydi. */
    @Test void authFailurePropagates() {
        MoySkladClient ms = mock(MoySkladClient.class);
        when(ms.fetchSalesReturn("r1")).thenThrow(new MsAuthException(403, "https://api.moysklad.ru/api/remap/1.2/entity/salesreturn/r1"));
        Shipment s = ship();
        assertThrows(MsAuthException.class, () -> new ReturnSync(ms).sync(s, List.of("r1")));
        assertNull(s.getReturnsKey());
        assertEquals(0, s.getReturnSum());
    }

    /** F3: 20 ta UUID qaytarish — kalit VARCHAR(600) ga sig'adi (64 belgi) va tartibga bog'liq emas. */
    @Test void keyFitsColumnForManyReturns() {
        MoySkladClient ms = mock(MoySkladClient.class);
        when(ms.fetchSalesReturn(anyString())).thenAnswer(inv -> new MsReturn(inv.getArgument(0), 10_000, true, "d1", null));
        List<String> ids = new ArrayList<>();
        Random rnd = new Random(42);
        for (int i = 0; i < 20; i++) ids.add(new UUID(rnd.nextLong(), rnd.nextLong()).toString());
        Shipment a = ship();
        assertTrue(new ReturnSync(ms).sync(a, ids));
        assertTrue(a.getReturnsKey().length() <= 600);
        assertTrue(a.getReturnsKey().matches("[0-9a-f]{64}"));
        assertEquals(20, a.getReturnsN());
        assertEquals(200_000, a.getReturnSum());
        List<String> shuffled = new ArrayList<>(ids);
        Collections.shuffle(shuffled, rnd);
        Shipment b = ship();
        new ReturnSync(ms).sync(b, shuffled);
        assertEquals(a.getReturnsKey(), b.getReturnsKey());
        List<String> sorted = new ArrayList<>(ids);
        Collections.sort(sorted);
        assertEquals(sha(String.join(",", sorted)), a.getReturnsKey());
        assertFalse(new ReturnSync(ms).sync(a, shuffled));   // bir xil to'plam — qayta so'rov yo'q
    }
}
