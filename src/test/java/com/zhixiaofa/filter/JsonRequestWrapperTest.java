package com.zhixiaofa.filter;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import javax.servlet.http.HttpServletRequest;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 请求体大小限制测试：声明的 Content-Length 超限时直接拒绝，不读入内存。
 */
@DisplayName("JsonRequestWrapper 请求体上限测试")
class JsonRequestWrapperTest {

    @Test
    @DisplayName("Content-Length 超过 2MB 时抛 BodyTooLargeException")
    void rejectsDeclaredOverLimitBody() {
        HttpServletRequest req = mock(HttpServletRequest.class);
        when(req.getContentLength()).thenReturn(JsonRequestWrapper.MAX_BODY_BYTES + 1);
        assertThrows(JsonRequestWrapper.BodyTooLargeException.class, () -> new JsonRequestWrapper(req));
    }
}
