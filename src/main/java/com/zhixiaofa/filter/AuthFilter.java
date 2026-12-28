package com.zhixiaofa.filter;

import com.zhixiaofa.common.Result;
import com.zhixiaofa.common.ResultCode;
import com.zhixiaofa.exception.BizException;
import com.zhixiaofa.model.SysUser;
import com.zhixiaofa.service.ServiceFactory;
import com.zhixiaofa.util.JsonUtil;
import com.zhixiaofa.util.StringUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.servlet.Filter;
import javax.servlet.FilterChain;
import javax.servlet.FilterConfig;
import javax.servlet.ServletException;
import javax.servlet.ServletRequest;
import javax.servlet.ServletResponse;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import javax.servlet.http.HttpSession;
import java.io.IOException;
import java.io.PrintWriter;
import java.net.URI;
import java.util.Arrays;
import java.util.List;

/**
 * 登录鉴权过滤器：拦截 {@code /api/*}，未登录直接返回 401 业务码。
 *
 * <p>白名单策略（放在过滤器而不是每个 Servlet 里，避免遗漏）：</p>
 * <ul>
 *   <li>认证类：登录、注册、找回密码（发验证码 / 凭码设新密码）接口匿名可访问；</li>
 *   <li>公开只读内容：法条、普法文章、文书模板、知识自测支持匿名 GET，
 *       这样未登录用户也能先浏览内容再决定是否注册。</li>
 * </ul>
 * <p>管理员专属接口的二次校验由各 Servlet 调用 {@code requireAdmin()} 完成——
 * 过滤器只负责「是否登录」，不负责「是否有权限」，两层职责分开。</p>
 *
 * @author 职小法小组
 * @version 1.0
 */
public class AuthFilter implements Filter {

    private static final Logger log = LoggerFactory.getLogger(AuthFilter.class);

    /** 完全匿名的路径前缀 */
    private static final List<String> ANONYMOUS = Arrays.asList(
            "/api/auth/login", "/api/auth/register",
            // 注册发码与找回密码同理：调用方必然还没登录，不加进来就会被本过滤器 401 掉
            "/api/auth/send-register-code",
            // 找回密码两步都必须在「没登录」的状态下调用，不加进来就会被本过滤器 401 掉
            "/api/auth/forgot-password", "/api/auth/reset-password",
            // 退出登录是幂等清理：会话已失效（超时 / 服务重启 / 其他标签页已退出）时
            // 也必须能正常返回，否则前端点「退出」会收到 401 而卡住
            "/api/auth/logout");

    /** 允许匿名 GET 的路径前缀（公开只读内容；问答记录含个人咨询内容，必须登录后仅本人/管理员可见） */
    private static final List<String> PUBLIC_GET = Arrays.asList(
            "/api/law-articles", "/api/knowledge", "/api/doc-templates", "/api/quiz");

    @Override
    public void init(FilterConfig filterConfig) {
        log.info("AuthFilter 初始化完成");
    }

    @Override
    public void doFilter(ServletRequest request, ServletResponse response, FilterChain chain)
            throws IOException, ServletException {
        HttpServletRequest req = (HttpServletRequest) request;
        HttpServletResponse resp = (HttpServletResponse) response;

        String path = req.getRequestURI().substring(req.getContextPath().length());

        // CSRF 防线（M1）：写接口校验 Origin / Sec-Fetch-Site 同源；非浏览器客户端（无 Origin）放行
        if (!isSameOriginWrite(req)) {
            log.warn("跨站写请求被拒绝: {} {} origin={}", req.getMethod(), path, req.getHeader("Origin"));
            writeError(resp, HttpServletResponse.SC_FORBIDDEN, ResultCode.FORBIDDEN.getCode(), "请求来源不被允许");
            return;
        }

        if (isAnonymous(req, path)) {
            chain.doFilter(request, response);
            return;
        }

        HttpSession session = req.getSession(false);
        SysUser user = session == null ? null : (SysUser) session.getAttribute("loginUser");
        if (user == null) {
            log.debug("未登录访问被拦截: {} {}", req.getMethod(), path);
            writeUnauthorized(resp);
            return;
        }
        // 会话回源（M1）：每次请求从库里取最新状态/角色，封禁或降权后已登录会话立即失效，
        // 不再等 60 分钟会话自然过期。用户被删除或禁用 → 立即作废会话返回 401。
        SysUser fresh = refreshSessionUser(session, user, resp);
        if (fresh == null) {
            return;
        }
        chain.doFilter(request, response);
    }

    /** 是否为同源写请求（GET/HEAD/OPTIONS 直接放行；无 Origin 的非浏览器调用放行） */
    private boolean isSameOriginWrite(HttpServletRequest req) {
        String method = req.getMethod();
        if ("GET".equalsIgnoreCase(method) || "HEAD".equalsIgnoreCase(method) || "OPTIONS".equalsIgnoreCase(method)) {
            return true;
        }
        if ("cross-site".equalsIgnoreCase(req.getHeader("Sec-Fetch-Site"))) {
            return false;
        }
        String origin = req.getHeader("Origin");
        if (StringUtil.isEmpty(origin)) {
            return true; // curl / 脚本等非浏览器客户端不带 Origin，CSRF 不适用
        }
        String o = origin.trim();
        if ("null".equalsIgnoreCase(o)) {
            return false;
        }
        try {
            URI u = URI.create(o);
            String scheme = u.getScheme();
            String originHost = u.getHost();
            if (originHost == null || !("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme))) {
                return false;
            }
            int originPort = u.getPort();
            if (originPort == -1) {
                originPort = "https".equalsIgnoreCase(scheme) ? 443 : 80;
            }
            String host = req.getHeader("Host");
            if (StringUtil.isEmpty(host)) {
                return false;
            }
            String hostName = host.trim();
            int port = "https".equalsIgnoreCase(scheme) ? 443 : 80;
            int colon = hostName.lastIndexOf(':');
            if (colon > 0 && hostName.indexOf(']') < colon) {
                try {
                    port = Integer.parseInt(hostName.substring(colon + 1));
                } catch (NumberFormatException ignore) {
                    return false;
                }
                hostName = hostName.substring(0, colon);
            }
            return originHost.equalsIgnoreCase(hostName) && originPort == port;
        } catch (Exception e) {
            return false;
        }
    }

    /** 回源查询当前用户：不存在/被禁用 → 作废会话并输出 401；否则刷新会话快照并返回 */
    private SysUser refreshSessionUser(HttpSession session, SysUser snapshot, HttpServletResponse resp) throws IOException {
        try {
            SysUser fresh = ServiceFactory.user().getById(snapshot.getId());
            if (fresh == null || fresh.getStatus() == null || fresh.getStatus() != 1) {
                session.invalidate();
                log.info("会话用户已被禁用或删除，强制下线: userId={}", snapshot.getId());
                writeError(resp, HttpServletResponse.SC_UNAUTHORIZED,
                        ResultCode.ACCOUNT_DISABLED.getCode(), ResultCode.ACCOUNT_DISABLED.getMessage());
                return null;
            }
            session.setAttribute("loginUser", fresh);
            return fresh;
        } catch (BizException e) {
            session.invalidate();
            log.info("会话用户不存在，强制下线: userId={}", snapshot.getId());
            writeUnauthorized(resp);
            return null;
        } catch (Exception e) {
            // 数据库异常时保持原会话可用（故障容忍），不把已登录用户误踢下线
            log.warn("校验会话用户状态失败，沿用会话快照: {}", e.getMessage());
            return snapshot;
        }
    }

    /** 输出业务错误（保留给定 HTTP 状态码） */
    private void writeError(HttpServletResponse resp, int httpStatus, int code, String message) throws IOException {
        resp.setStatus(httpStatus);
        resp.setContentType("application/json;charset=UTF-8");
        resp.setCharacterEncoding("UTF-8");
        try (PrintWriter out = resp.getWriter()) {
            out.write(JsonUtil.toJson(Result.error(code, message)));
            out.flush();
        }
    }

    /** 判断是否免登录 */
    private boolean isAnonymous(HttpServletRequest req, String path) {
        for (String p : ANONYMOUS) {
            if (path.startsWith(p)) {
                return true;
            }
        }
        if ("GET".equalsIgnoreCase(req.getMethod())) {
            for (String p : PUBLIC_GET) {
                if (path.equals(p) || path.startsWith(p + "/")) {
                    return true;
                }
            }
        }
        return false;
    }

    private void writeUnauthorized(HttpServletResponse resp) throws IOException {
        resp.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
        resp.setContentType("application/json;charset=UTF-8");
        resp.setCharacterEncoding("UTF-8");
        try (PrintWriter out = resp.getWriter()) {
            out.write(JsonUtil.toJson(Result.error(ResultCode.UNAUTHORIZED)));
            out.flush();
        }
    }

    @Override
    public void destroy() {
        // 无资源需要释放
    }
}
