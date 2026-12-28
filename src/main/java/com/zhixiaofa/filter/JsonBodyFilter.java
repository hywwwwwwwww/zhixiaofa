package com.zhixiaofa.filter;

import javax.servlet.Filter;
import javax.servlet.FilterChain;
import javax.servlet.FilterConfig;
import javax.servlet.ServletException;
import com.zhixiaofa.common.Result;
import com.zhixiaofa.common.ResultCode;
import com.zhixiaofa.util.JsonUtil;

import javax.servlet.ServletRequest;
import javax.servlet.ServletResponse;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import java.io.IOException;

/**
 * JSON 请求体过滤器：把 {@code application/json} 的请求包装成
 * {@link JsonRequestWrapper}，使后端可以用统一的 {@code getParameter} 取参。
 *
 * <p>它必须在所有「会读请求体」的组件之前执行，因此注册顺序排在最前面。</p>
 *
 * @author 职小法小组
 * @version 1.0
 */
public class JsonBodyFilter implements Filter {

    @Override
    public void init(FilterConfig filterConfig) {
        // 无需初始化参数
    }

    @Override
    public void doFilter(ServletRequest request, ServletResponse response, FilterChain chain)
            throws IOException, ServletException {
        if (request instanceof HttpServletRequest) {
            HttpServletRequest req = (HttpServletRequest) request;
            String contentType = req.getContentType();
            if (contentType != null && contentType.toLowerCase().contains("application/json")) {
                try {
                    JsonRequestWrapper wrapped = new JsonRequestWrapper(req);
                    if (wrapped.isJsonInvalid()) {
                        HttpServletResponse errResp = (HttpServletResponse) response;
                        errResp.setStatus(400);
                        errResp.setContentType("application/json;charset=UTF-8");
                        errResp.setCharacterEncoding("UTF-8");
                        errResp.getWriter().write(JsonUtil.toJson(Result.error(ResultCode.JSON_ERROR,
                                "请求体不是合法的 JSON，请检查格式")));
                        errResp.getWriter().flush();
                        return;
                    }
                    chain.doFilter(wrapped, response);
                } catch (JsonRequestWrapper.BodyTooLargeException e) {
                    // 请求体超限：直接返回统一 JSON 结构，避免异常堆栈暴露到前端
                    HttpServletResponse resp = (HttpServletResponse) response;
                    resp.setStatus(413);
                    resp.setContentType("application/json;charset=UTF-8");
                    resp.setCharacterEncoding("UTF-8");
                    resp.getWriter().write(JsonUtil.toJson(Result.error(ResultCode.PARAM_ERROR,
                            "请求内容过大，请控制在 2MB 以内")));
                    resp.getWriter().flush();
                }
                return;
            }
        }
        chain.doFilter(request, response);
    }

    @Override
    public void destroy() {
        // 无资源需要释放
    }
}
