package com.zhixiaofa.util;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 登录失败限流测试：账号维度 5 次锁定、IP 维度 20 次锁定、成功登录清零账号计数。
 */
@DisplayName("LoginGuard 登录限流测试")
class LoginGuardTest {

    @BeforeEach
    void reset() {
        LoginGuard.resetAll();
    }

    @Test
    @DisplayName("账号维度：5 次失败锁定（忽略大小写/前后空格），成功登录后计数清零")
    void accountLock() {
        for (int i = 0; i < LoginGuard.MAX_ACCOUNT_FAILURES - 1; i++) {
            LoginGuard.onFailure("zhangsan", "1.1.1.1");
        }
        assertNull(LoginGuard.checkBlocked("ZhangSan", "9.9.9.9"), "4 次失败不应锁定");

        LoginGuard.onFailure("zhangsan", "1.1.1.1");
        String blocked = LoginGuard.checkBlocked(" zhangsan ", "2.2.2.2");
        assertNotNull(blocked, "第 5 次失败后应锁定，换 IP 也不能绕过账号锁定");
        assertTrue(blocked.contains("分钟"));

        LoginGuard.resetAll();
        for (int i = 0; i < 4; i++) {
            LoginGuard.onFailure("lisi", "1.1.1.1");
        }
        LoginGuard.onSuccess("lisi");
        LoginGuard.onFailure("lisi", "1.1.1.1");
        assertNull(LoginGuard.checkBlocked("lisi", "1.1.1.1"), "成功登录应清零该账号失败计数");
    }

    @Test
    @DisplayName("IP 维度：同一 IP 跨账号累计 20 次失败后锁定，不影响其它 IP")
    void ipLock() {
        for (int i = 0; i < LoginGuard.MAX_IP_FAILURES; i++) {
            LoginGuard.onFailure("user" + i, "3.3.3.3");
        }
        assertNull(LoginGuard.checkBlocked("brandnew", "4.4.4.4"), "其它 IP 不受影响");
        assertNotNull(LoginGuard.checkBlocked("brandnew", "3.3.3.3"), "IP 累计 20 次失败后应锁定");
    }

    @Test
    @DisplayName("空用户名/空 IP 不抛异常")
    void nullSafe() {
        assertNull(LoginGuard.checkBlocked(null, "1.1.1.1"));
        LoginGuard.onFailure(null, null);
        assertNull(LoginGuard.checkBlocked("", ""));
    }
}
