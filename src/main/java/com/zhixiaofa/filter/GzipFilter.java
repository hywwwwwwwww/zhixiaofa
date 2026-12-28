package com.zhixiaofa.filter;

import javax.servlet.Filter;
import javax.servlet.FilterChain;
import javax.servlet.FilterConfig;
import javax.servlet.ServletException;
import javax.servlet.ServletOutputStream;
import javax.servlet.ServletRequest;
import javax.servlet.ServletResponse;
import javax.servlet.WriteListener;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import javax.servlet.http.HttpServletResponseWrapper;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.zip.GZIPOutputStream;

/**
 * 静态资源 GZIP 压缩过滤器（阶段六性能优化：减少前端资源传输体积）。
 *
 * <p>为什么需要：应用自己的 CSS/JS 没有任何压缩（app.css 约 179KB、common.js 约 47KB），
 * 首次打开页面时浏览器要下载近 300KB 文本；开启 gzip 后一般可压到 1/5 左右。</p>
 *
 * <p>实现要点：</p>
 * <ol>
 *   <li>只处理 GET、请求头 Accept-Encoding 含 gzip、且是文本类静态资源（css/js/html/svg/js on）；
 *       {@code /api/} 下的动态接口一律不碰，避免影响鉴权/日志过滤器与 JSON 输出；</li>
 *   <li>先把响应写进内存缓冲，等链路执行完再决定是否压缩，跳过已提交/非 200/小于阈值(默认 1KB)的响应；</li>
 *   <li>压缩时重设 Content-Length，并补 {@code Vary: Accept-Encoding}，避免代理缓存错配。</li>
 * </ol>
 *
 * @author 职小法小组
 * @version 1.0
 */
public class GzipFilter implements Filter {

    /** 可压缩的静态资源后缀（小写比较） */
    private static final String[] COMPRESSIBLE_EXT = {
            ".css", ".js", ".html", ".htm", ".svg", ".json", ".txt", ".xml"
    };

    /** 小于该字节数的响应不压缩（压缩头开销可能抵消收益） */
    private int minSize = 1024;

    @Override
    public void init(FilterConfig filterConfig) {
        String cfg = filterConfig.getInitParameter("minSize");
        if (cfg != null) {
            try {
                int v = Integer.parseInt(cfg.trim());
                if (v >= 0) {
                    this.minSize = v;
                }
            } catch (NumberFormatException ignore) {
                // 配置非法时使用默认阈值 1KB
            }
        }
    }

    @Override
    public void doFilter(ServletRequest request, ServletResponse response, FilterChain chain)
            throws IOException, ServletException {
        HttpServletRequest req = (HttpServletRequest) request;
        HttpServletResponse resp = (HttpServletResponse) response;
        if (!"GET".equalsIgnoreCase(req.getMethod())
                || !acceptsGzip(req) || !isCompressible(req.getRequestURI())) {
            chain.doFilter(request, response);
            return;
        }
        GzipResponseWrapper wrapper = new GzipResponseWrapper(resp, minSize);
        boolean ok = false;
        try {
            chain.doFilter(request, wrapper);
            ok = true;
        } finally {
            if (ok) {
                wrapper.finish();
            }
        }
    }

    @Override
    public void destroy() {
        // 无资源需要释放
    }

    /** 浏览器显式声明支持 gzip 才压缩（老客户端/压测工具不带该头时原样返回） */
    private static boolean acceptsGzip(HttpServletRequest req) {
        String ae = req.getHeader("Accept-Encoding");
        return ae != null && ae.toLowerCase().contains("gzip");
    }

    /** 仅压缩静态文本资源；/api/ 接口不处理 */
    private static boolean isCompressible(String uri) {
        if (uri == null || uri.contains("/api/")) {
            return false;
        }
        String lower = uri.toLowerCase();
        for (String ext : COMPRESSIBLE_EXT) {
            if (lower.endsWith(ext)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 把响应内容先缓存在内存里，finish() 时统一决定压缩还是原样输出。
     */
    private static final class GzipResponseWrapper extends HttpServletResponseWrapper {

        private final ByteArrayOutputStream buffer = new ByteArrayOutputStream(8192);
        private final int minSize;
        private ServletOutputStream stream;
        private PrintWriter writer;
        private boolean finished;

        GzipResponseWrapper(HttpServletResponse resp, int minSize) {
            super(resp);
            this.minSize = minSize;
        }

        @Override
        public ServletOutputStream getOutputStream() {
            if (stream == null) {
                stream = new ServletOutputStream() {
                    @Override
                    public boolean isReady() {
                        return true;
                    }

                    @Override
                    public void setWriteListener(WriteListener listener) {
                        // 同步写出，无需异步监听
                    }

                    @Override
                    public void write(int b) {
                        buffer.write(b);
                    }

                    @Override
                    public void write(byte[] b, int off, int len) {
                        buffer.write(b, off, len);
                    }
                };
            }
            return stream;
        }

        @Override
        public PrintWriter getWriter() throws IOException {
            if (writer == null) {
                String enc = getCharacterEncoding();
                Charset cs = (enc == null || enc.isEmpty()) ? StandardCharsets.UTF_8 : Charset.forName(enc);
                writer = new PrintWriter(new OutputStreamWriter(buffer, cs), false);
            }
            return writer;
        }

        @Override
        public void setContentLength(int len) {
            // 压缩前后长度不同，交给 finish() 按实际输出重设
        }

        @Override
        public void setContentLengthLong(long len) {
            // 同上
        }

        void finish() throws IOException {
            if (finished) {
                return;
            }
            finished = true;
            if (writer != null) {
                writer.flush();
            }
            HttpServletResponse resp = (HttpServletResponse) getResponse();
            byte[] raw = buffer.toByteArray();
            // 空响应（重定向/sendError 已直接写到底层响应）不处理
            if (raw.length == 0 || resp.isCommitted()) {
                return;
            }
            boolean canGzip = raw.length >= minSize
                    && resp.getStatus() == HttpServletResponse.SC_OK
                    && !resp.containsHeader("Content-Encoding");
            if (!canGzip) {
                resp.setContentLength(raw.length);
                resp.getOutputStream().write(raw);
                resp.getOutputStream().flush();
                return;
            }
            ByteArrayOutputStream gz = new ByteArrayOutputStream(raw.length / 3 + 64);
            GZIPOutputStream gzip = new GZIPOutputStream(gz);
            try {
                gzip.write(raw);
                gzip.finish();
            } finally {
                gzip.close();
            }
            byte[] compressed = gz.toByteArray();
            resp.setHeader("Content-Encoding", "gzip");
            resp.addHeader("Vary", "Accept-Encoding");
            resp.setContentLength(compressed.length);
            resp.getOutputStream().write(compressed);
            resp.getOutputStream().flush();
        }
    }
}
