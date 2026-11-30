package uz.kassa.mcp;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletRequest;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.io.IOException;
import java.io.InputStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/** B9 (AUDIT 3.10-2): /mcp va /oauth/* — body hajmi chegarasi (auth'dan oldin o'qiladi, nginx 20 MB'ga ruxsat bergan). */
class McpBodyLimitFilterTest {

    McpBodyLimitFilter f = new McpBodyLimitFilter();

    MockHttpServletRequest req(String path, int size) {
        MockHttpServletRequest r = new MockHttpServletRequest("POST", path);
        r.setContent(new byte[size]);
        return r;
    }

    @Test
    void bigMcpBodyIsRejectedBeforeReading() throws Exception {
        FilterChain chain = mock(FilterChain.class);
        MockHttpServletResponse res = new MockHttpServletResponse();
        f.doFilter(req("/mcp", McpBodyLimitFilter.MCP_MAX + 1), res, chain);
        assertEquals(413, res.getStatus());
        verifyNoInteractions(chain);
    }

    @Test
    void bigOAuthBodyIsRejected() throws Exception {
        FilterChain chain = mock(FilterChain.class);
        MockHttpServletResponse res = new MockHttpServletResponse();
        f.doFilter(req("/oauth/register", McpBodyLimitFilter.OAUTH_MAX + 1), res, chain);
        assertEquals(413, res.getStatus());
        verifyNoInteractions(chain);
    }

    @Test
    void normalBodyPasses() throws Exception {
        FilterChain chain = mock(FilterChain.class);
        f.doFilter(req("/mcp", 2000), new MockHttpServletResponse(), chain);
        verify(chain).doFilter(any(), any());
    }

    @Test
    void otherPathsAreNotTouched() throws Exception {
        FilterChain chain = mock(FilterChain.class);
        f.doFilter(req("/api/admin/x", McpBodyLimitFilter.MCP_MAX + 10), new MockHttpServletResponse(), chain);
        verify(chain).doFilter(any(), any());
    }

    /** Uzunlik e'lon qilinmagan (chunked) — o'qish chegaradan oshganda to'xtaydi. */
    @Test
    void undeclaredLengthIsCappedWhileReading() throws Exception {
        MockHttpServletRequest r = new MockHttpServletRequest("POST", "/mcp") {
            @Override public long getContentLengthLong() { return -1; }
            @Override public int getContentLength() { return -1; }
        };
        r.setContent(new byte[McpBodyLimitFilter.MCP_MAX + 100]);
        FilterChain chain = mock(FilterChain.class);
        f.doFilter(r, new MockHttpServletResponse(), chain);
        ArgumentCaptor<ServletRequest> passed = ArgumentCaptor.forClass(ServletRequest.class);
        verify(chain).doFilter(passed.capture(), any());
        InputStream in = passed.getValue().getInputStream();
        assertThrows(IOException.class, in::readAllBytes);
    }
}
