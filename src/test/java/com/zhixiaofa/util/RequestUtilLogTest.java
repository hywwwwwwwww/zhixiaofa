package com.zhixiaofa.util;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import javax.servlet.http.HttpServletRequest;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 操作日志参数脱敏测试：密码/验证码打码，合同正文等隐私文本只记长度。
 */
@DisplayName("RequestUtil 日志脱敏测试")
class RequestUtilLogTest {

    @Test
    @DisplayName("客户端 IP：默认不采信 X-Forwarded-For，仅显式开启可信代理后才采信")
    void clientIpIgnoresXffByDefault() {
        HttpServletRequest req = mock(HttpServletRequest.class);
        when(req.getHeader("X-Forwarded-For")).thenReturn("8.8.8.8");
        when(req.getRemoteAddr()).thenReturn("127.0.0.1");
        System.clearProperty("zhixiaofa.trustProxy");
        assertEquals("127.0.0.1", RequestUtil.getClientIp(req), "默认应使用 TCP 对端地址，防止伪造 XFF 绕过限流");
        System.setProperty("zhixiaofa.trustProxy", "true");
        try {
            assertEquals("8.8.8.8", RequestUtil.getClientIp(req));
        } finally {
            System.clearProperty("zhixiaofa.trustProxy");
        }
    }

    @Test
    @DisplayName("密码/验证码变成 ***；合同正文/问题/案情/文书参数只记长度；普通参数保留")
    void masksSensitiveAndPrivateText() {
        HttpServletRequest req = mock(HttpServletRequest.class);
        Map<String, String[]> params = new LinkedHashMap<>();
        params.put("password", new String[]{"Abc12345"});
        params.put("verifyCode", new String[]{"846157"});
        params.put("content", new String[]{"甲方：某公司 乙方：张三 试用期六个月……"});
        params.put("question", new String[]{"试用期最长能约定多久？"});
        params.put("description", new String[]{"2025年1月入职，月薪8000元，公司拖欠工资"});
        params.put("params", new String[]{"{\"身份证号\":\"110101199001011234\"}"});
        params.put("pageNum", new String[]{"1"});
        params.put("keyword", new String[]{"试用期"});
        when(req.getParameterMap()).thenReturn(params);

        Map<String, String> out = RequestUtil.collectForLog(req);

        assertEquals("***", out.get("password"));
        assertEquals("***", out.get("verifyCode"));
        assertTrue(out.get("content").startsWith("***（"), "正文不应落原文，实际: " + out.get("content"));
        assertTrue(out.get("content").contains("字，已脱敏"));
        assertFalse(out.get("content").contains("试用期六个月"), "正文内容不能出现在日志参数里");
        assertTrue(out.get("question").startsWith("***（"));
        assertTrue(out.get("description").startsWith("***（"));
        assertTrue(out.get("params").startsWith("***（"));
        assertFalse(out.get("params").contains("110101199001011234"), "文书参数（证件号等）不能落日志");
        // 普通查询参数照旧
        assertEquals("1", out.get("pageNum"));
        assertEquals("试用期", out.get("keyword"));
    }
}
