package com.zhixiaofa.filter;

import com.zhixiaofa.util.JsonUtil;
import com.zhixiaofa.util.StringUtil;

import javax.servlet.ReadListener;
import javax.servlet.ServletInputStream;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletRequestWrapper;
import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/**
 * JSON 请求体包装器：把 {@code application/json} 请求体里的字段"投影"成请求参数。
 *
 * <p>解决的实际问题：Servlet 的 {@code request.getParameter()} 只能读到
 * 表单（application/x-www-form-urlencoded）与查询串里的参数，
 * 前端如果用 {@code $.ajax(contentType:'application/json')} 提交，
 * 后端所有 {@code getParameter} 都会拿到 null。</p>
 *
 * <p>本包装器在进入 Servlet 之前把 JSON 顶层字段解析成参数表，
 * 于是后端既支持表单提交、也支持 JSON 提交，
 * 而且原有的 {@code getParameter} 写法一行都不用改。</p>
 *
 * <p>注意两点：</p>
 * <ul>
 *   <li>请求体只读一次并缓存在内存里，{@link #getReader()} 与 {@link #getInputStream()}
 *       都从缓存读，避免「流被读空」的经典坑；</li>
 *   <li>只投影「标量字段」，嵌套对象/数组仍由 Servlet 自行用 {@code readBody} + Jackson 解析，
 *       这样不会因为扁平化而丢结构。</li>
 * </ul>
 *
 * @author 职小法小组
 * @version 1.0
 */
public class JsonRequestWrapper extends HttpServletRequestWrapper {

    /** 请求体最大字节数（2MB）：合同正文上限 15000 字，正常业务请求远小于此；超出直接拒绝，避免 OOM */
    public static final int MAX_BODY_BYTES = 2 * 1024 * 1024;

    /** 请求体超过 {@link #MAX_BODY_BYTES} 时抛出，由 JsonBodyFilter 转成 JSON 413 响应 */
    public static class BodyTooLargeException extends IOException {
        private static final long serialVersionUID = 1L;

        public BodyTooLargeException(String message) {
            super(message);
        }
    }

    /** 缓存的原始请求体 */
    private final String cachedBody;
    /** JSON 顶层标量字段 */
    private final Map<String, String> jsonParams = new LinkedHashMap<>();
    /** 请求体声明为 JSON 但解析失败（语法非法） */
    private boolean jsonInvalid = false;

    @SuppressWarnings("unchecked")
    public JsonRequestWrapper(HttpServletRequest request) throws IOException {
        super(request);
        this.cachedBody = readBody(request);

        if (StringUtil.isNotEmpty(cachedBody) && cachedBody.trim().startsWith("{")) {
            try {
                Map<String, Object> map = JsonUtil.parseMap(cachedBody);
                if (map != null) {
                    for (Map.Entry<String, Object> e : map.entrySet()) {
                        Object v = e.getValue();
                        if (v == null || v instanceof Map || v instanceof Iterable) {
                            continue; // 嵌套结构交给 Servlet 自行解析
                        }
                        jsonParams.put(e.getKey(), String.valueOf(v));
                    }
                }
            } catch (RuntimeException ignore) {
                // 记录非法 JSON 标记，由 JsonBodyFilter 直接返回明确的 400 / 10402，而不是伪装成“参数不能为空”
                this.jsonInvalid = true;
            }
        }
    }

    /**
     * 读取原始请求体并统一按 UTF-8 解码。
     *
     * <p><b>为什么不用 {@code request.getReader()}</b>：它使用容器当前字符编码，
     * 而 {@code application/json} 不带 {@code charset} 参数时（curl、Postman 等客户端常见），
     * Tomcat 7 默认按 ISO-8859-1 解码，请求体里的中文会变成乱码
     * （如「邮箱验证用户」→「é®ç®±éªè¯ç¨æ·」）。JSON 规范（RFC 8259）规定文本编码为 UTF-8，
     * 这里直接读字节流按 UTF-8 解码：不依赖调用方是否写 charset，也不依赖过滤器执行顺序。</p>
     */
    private static String readBody(HttpServletRequest request) throws IOException {
        // 先看 Content-Length（若有）快速拒绝明显超限的请求，避免白读入内存
        long declared = request.getContentLength();
        if (declared > MAX_BODY_BYTES) {
            throw new BodyTooLargeException("请求内容过大");
        }
        ServletInputStream in = null;
        try {
            in = request.getInputStream();
        } catch (IOException | IllegalStateException ignore) {
            // 流不可用（部分容器/测试替身）时退回 getReader
        }
        if (in != null) {
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            int total = 0;
            while ((n = in.read(buf)) > 0) {
                total += n;
                if (total > MAX_BODY_BYTES) {
                    throw new BodyTooLargeException("请求内容过大");
                }
                bos.write(buf, 0, n);
            }
            String s = new String(bos.toByteArray(), StandardCharsets.UTF_8);
            if (!s.isEmpty() && s.charAt(0) == '\uFEFF') {
                s = s.substring(1);   // 去掉 UTF-8 BOM
            }
            return s;
        }
        StringBuilder sb = new StringBuilder();
        BufferedReader reader = request.getReader();
        if (reader != null) {
            try (BufferedReader r = reader) {
                String line;
                while ((line = r.readLine()) != null) {
                    sb.append(line);
                    if (sb.length() > MAX_BODY_BYTES) {
                        throw new BodyTooLargeException("请求内容过大");
                    }
                }
            }
        }
        return sb.toString();
    }

    /** @return 缓存的原始请求体（供 Servlet 解析嵌套结构） */
    public String getCachedBody() {
        return cachedBody;
    }

    /** @return 请求体是否为语法非法的 JSON */
    public boolean isJsonInvalid() {
        return jsonInvalid;
    }

    @Override
    public String getParameter(String name) {
        String v = super.getParameter(name);
        return v != null ? v : jsonParams.get(name);
    }

    @Override
    public String[] getParameterValues(String name) {
        String[] v = super.getParameterValues(name);
        if (v != null) {
            return v;
        }
        String single = jsonParams.get(name);
        return single == null ? null : new String[]{single};
    }

    @Override
    public Enumeration<String> getParameterNames() {
        Set<String> names = new LinkedHashSet<>();
        Enumeration<String> origin = super.getParameterNames();
        while (origin != null && origin.hasMoreElements()) {
            names.add(origin.nextElement());
        }
        names.addAll(jsonParams.keySet());
        return Collections.enumeration(names);
    }

    @Override
    public Map<String, String[]> getParameterMap() {
        Map<String, String[]> map = new LinkedHashMap<>(super.getParameterMap());
        for (Map.Entry<String, String> e : jsonParams.entrySet()) {
            if (!map.containsKey(e.getKey())) {
                map.put(e.getKey(), new String[]{e.getValue()});
            }
        }
        return map;
    }

    /** 让 Servlet 还能重新读一遍请求体 */
    @Override
    public BufferedReader getReader() {
        return new BufferedReader(new InputStreamReader(
                new ByteArrayInputStream(cachedBody.getBytes(StandardCharsets.UTF_8)),
                StandardCharsets.UTF_8));
    }

    @Override
    public ServletInputStream getInputStream() {
        final ByteArrayInputStream in = new ByteArrayInputStream(cachedBody.getBytes(StandardCharsets.UTF_8));
        return new ServletInputStream() {
            @Override
            public boolean isFinished() {
                return in.available() == 0;
            }

            @Override
            public boolean isReady() {
                return true;
            }

            @Override
            public void setReadListener(ReadListener readListener) {
                // 本项目不使用异步 IO
            }

            @Override
            public int read() {
                return in.read();
            }
        };
    }
}
