package uz.kassa.mcp;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

import static org.junit.jupiter.api.Assertions.*;

/**
 * B9: mijoz IP — sarlavhaga faqat ichki proksidan (Caddy/nginx: X-Real-IP; cloudflared tunnel: CF-Connecting-IP) kelganda ishoniladi.
 * Tashqi manzildan kelgan sarlavha soxta bo'lishi mumkin — e'tiborsiz. Ichki manzil, sarlavha yo'q — noma'lum (faqat umumiy chegara).
 */
class McpClientIpTest {

    static MockHttpServletRequest req(String remote, String realIp, String cf) {
        MockHttpServletRequest r = new MockHttpServletRequest();
        r.setRemoteAddr(remote);
        if (realIp != null) r.addHeader("X-Real-IP", realIp);
        if (cf != null) r.addHeader("CF-Connecting-IP", cf);
        return r;
    }

    @Test
    void proxyHeaderIsTrustedFromAPrivateAddress() {
        assertEquals("203.0.113.9", McpOAuthController.clientIp(req("172.18.0.5", "203.0.113.9", null)));
        assertEquals("203.0.113.9", McpOAuthController.clientIp(req("127.0.0.1", "203.0.113.9", null)));
    }

    @Test
    void tunnelHeaderIsUsedWhenThereIsNoRealIp() {
        assertEquals("198.51.100.7", McpOAuthController.clientIp(req("172.18.0.9", null, "198.51.100.7")));
    }

    @Test
    void headersFromAPublicAddressAreIgnored() {
        assertEquals("203.0.113.5", McpOAuthController.clientIp(req("203.0.113.5", "10.0.0.1", "1.2.3.4")));
    }

    /** Proksi sarlavhasiz — hamma mijoz bitta ichki manzil bo'lib ko'rinardi: noma'lum (IP chegarasi qo'llanmaydi). */
    @Test
    void privateAddressWithoutHeaderIsUnknown() {
        assertNull(McpOAuthController.clientIp(req("172.18.0.9", null, null)));
    }
}
