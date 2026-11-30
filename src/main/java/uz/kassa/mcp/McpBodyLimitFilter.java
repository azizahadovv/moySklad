package uz.kassa.mcp;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;

/**
 * B9 (AUDIT 3.10-2): /mcp va /oauth/* — body hajmi chegarasi. Body auth'dan oldin o'qiladi, nginx esa 20 MB gacha o'tkazadi:
 * e'lon qilingan uzunlik katta bo'lsa — 413 (o'qilmaydi); uzunlik e'lon qilinmagan (chunked) — o'qish chegarada to'xtaydi.
 */
@Component
public class McpBodyLimitFilter extends OncePerRequestFilter {

    /** MCP JSON-RPC so'rovi (vosita argumentlari) — kichik. */
    static final int MCP_MAX = 256 * 1024;
    /** OAuth ro'yxat/token — juda kichik. */
    static final int OAUTH_MAX = 16 * 1024;

    static int limitFor(String path) {
        if (path == null) return -1;
        if (path.equals("/mcp") || path.startsWith("/mcp/")) return MCP_MAX;
        if (path.startsWith("/oauth/")) return OAUTH_MAX;
        return -1;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest req) { return limitFor(req.getRequestURI()) < 0; }

    @Override
    protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain) throws ServletException, IOException {
        int max = limitFor(req.getRequestURI());
        long len = req.getContentLengthLong();
        if (len > max) {
            res.setStatus(413);
            res.setContentType("application/json");
            res.getWriter().write("{\"error\":\"payload_too_large\",\"error_description\":\"So'rov hajmi " + max / 1024 + " KB dan oshmasin\"}");
            return;
        }
        chain.doFilter(len < 0 ? new Limited(req, max) : req, res);
    }

    /** Uzunligi e'lon qilinmagan so'rov: chegaradan oshganda o'qish xato bilan to'xtaydi. */
    static final class Limited extends HttpServletRequestWrapper {
        private final int max;
        private ServletInputStream in;

        Limited(HttpServletRequest r, int max) { super(r); this.max = max; }

        @Override
        public ServletInputStream getInputStream() throws IOException {
            if (in != null) return in;
            ServletInputStream src = super.getInputStream();
            in = new ServletInputStream() {
                long n = 0;
                @Override public int read() throws IOException {
                    int b = src.read();
                    if (b >= 0 && ++n > max) throw new IOException("So'rov hajmi chegaradan oshdi");
                    return b;
                }
                @Override public int read(byte[] buf, int off, int len) throws IOException {
                    int k = src.read(buf, off, len);
                    if (k > 0 && (n += k) > max) throw new IOException("So'rov hajmi chegaradan oshdi");
                    return k;
                }
                @Override public boolean isFinished() { return src.isFinished(); }
                @Override public boolean isReady() { return src.isReady(); }
                @Override public void setReadListener(ReadListener l) { src.setReadListener(l); }
            };
            return in;
        }

        @Override
        public BufferedReader getReader() throws IOException {
            String enc = getCharacterEncoding();
            return new BufferedReader(new InputStreamReader(getInputStream(), enc == null ? StandardCharsets.UTF_8 : java.nio.charset.Charset.forName(enc)));
        }
    }
}
