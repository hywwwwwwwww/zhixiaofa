package com.zhixiaofa.util;

import java.util.concurrent.ConcurrentHashMap;

/**
 * 登录失败限流（进程内内存计数，单机部署足够；重启即清零）。
 *
 * <p>两个维度：</p>
 * <ul>
 *   <li><b>账号维度</b>：同一用户名（忽略大小写）15 分钟内连续失败 {@value #MAX_ACCOUNT_FAILURES} 次，
 *       锁定 15 分钟；成功登录后清除该账号的失败计数。</li>
 *   <li><b>IP 维度</b>：同一 IP 15 分钟内累计失败 {@value #MAX_IP_FAILURES} 次，锁定 15 分钟；
 *       成功登录不会清 IP 计数，避免攻击者用一个已知正常账号的成功登录重置 IP 限流。</li>
 * </ul>
 *
 * <p>没有引入新依赖（项目无 Redis / 安全框架），直接对应报告 M1 的「登录加 IP + 账号维度失败限流」。</p>
 *
 * @author 职小法小组
 * @version 1.0
 */
public final class LoginGuard {

    /** 账号维度：窗口内允许的连续失败次数 */
    public static final int MAX_ACCOUNT_FAILURES = 5;
    /** IP 维度：窗口内允许的累计失败次数（同一出口 IP 可能有多个正常用户，阈值放宽） */
    public static final int MAX_IP_FAILURES = 20;
    /** 统计窗口 */
    public static final long WINDOW_MS = 15L * 60 * 1000;
    /** 锁定时长 */
    public static final long LOCK_MS = 15L * 60 * 1000;

    private static final ConcurrentHashMap<String, Attempt> STORE = new ConcurrentHashMap<>();

    private static final class Attempt {
        int count;
        long windowStart;
        long lockedUntil;
    }

    private LoginGuard() {
    }

    /**
     * 登录前检查是否被锁定。
     *
     * @param username 登录名（可为空）
     * @param ip       客户端 IP
     * @return 被锁定时返回提示文案；否则返回 null
     */
    public static String checkBlocked(String username, String ip) {
        long now = System.currentTimeMillis();
        long left = remainingLock(accountKey(username), now);
        if (left <= 0) {
            left = remainingLock(ipKey(ip), now);
        }
        if (left <= 0) {
            return null;
        }
        long minutes = Math.max(1L, (left + 59999L) / 60000L);
        return "登录失败次数过多，请 " + minutes + " 分钟后再试";
    }

    /** 记录一次登录失败（账号与 IP 同时计数） */
    public static void onFailure(String username, String ip) {
        long now = System.currentTimeMillis();
        mark(accountKey(username), MAX_ACCOUNT_FAILURES, now);
        mark(ipKey(ip), MAX_IP_FAILURES, now);
    }

    /** 登录成功：清除该账号的失败计数（保留 IP 计数） */
    public static void onSuccess(String username) {
        String key = accountKey(username);
        if (key != null) {
            STORE.remove(key);
        }
    }

    /** 仅供单元测试在用例之间清空状态 */
    public static void resetAll() {
        STORE.clear();
    }

    private static void mark(String key, int max, long now) {
        if (key == null) {
            return;
        }
        Attempt a = STORE.computeIfAbsent(key, k -> new Attempt());
        synchronized (a) {
            if (a.lockedUntil > now) {
                return;
            }
            if (a.windowStart == 0 || now - a.windowStart > WINDOW_MS) {
                a.windowStart = now;
                a.count = 0;
            }
            a.count++;
            if (a.count >= max) {
                a.lockedUntil = now + LOCK_MS;
            }
        }
    }

    private static long remainingLock(String key, long now) {
        if (key == null) {
            return 0L;
        }
        Attempt a = STORE.get(key);
        if (a == null) {
            return 0L;
        }
        synchronized (a) {
            return a.lockedUntil > now ? a.lockedUntil - now : 0L;
        }
    }

    private static String accountKey(String username) {
        if (username == null || username.trim().isEmpty()) {
            return null;
        }
        return "u:" + username.trim().toLowerCase();
    }

    private static String ipKey(String ip) {
        if (ip == null || ip.trim().isEmpty()) {
            return null;
        }
        return "i:" + ip.trim();
    }
}
