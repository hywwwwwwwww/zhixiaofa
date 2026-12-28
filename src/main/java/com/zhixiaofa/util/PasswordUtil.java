package com.zhixiaofa.util;

import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.security.spec.InvalidKeySpecException;

/**
 * 密码工具类：PBKDF2-HMAC-SHA256 迭代摘要（兼容历史 SHA-256 摘要）。
 *
 * <p>安全说明（课程加分项：安全防护措施）：</p>
 * <ul>
 *   <li>数据库中不存明文密码；新密码统一用 {@link #hashPassword} 生成
 *       {@code pbkdf2$迭代次数$十六进制摘要}（PBKDF2WithHmacSHA256，迭代 12 万次）；</li>
 *   <li>每个用户独立随机盐值，相同明文得到不同摘要，防止彩虹表批量破解；</li>
 *   <li>{@link #matches} 同时识别新格式与历史 {@code SHA-256(salt + 明文)} 摘要：
 *       老用户登录成功后由业务层透明升级为 PBKDF2；</li>
 *   <li>校验时采用常量时间比较避免时序攻击。</li>
 *   <li>{@link #encrypt} 保留为单轮 SHA-256（仅用于 6 位邮箱验证码摘要，列宽 CHAR(64) 且明文熵低，无需迭代）。</li>
 * </ul>
 *
 * @author 职小法小组
 * @version 1.0
 */
public final class PasswordUtil {

    private static final char[] HEX = "0123456789abcdef".toCharArray();
    private static final SecureRandom RANDOM = new SecureRandom();
    /** PBKDF2 新格式前缀 */
    public static final String PBKDF2_PREFIX = "pbkdf2$";
    /** PBKDF2 迭代次数（OWASP 2023 对 PBKDF2-HMAC-SHA256 的建议下限为 60 万；课程项目取 12 万，兼顾测试与登录耗时） */
    public static final int PBKDF2_ITERATIONS = 120000;
    private static final int PBKDF2_KEY_BITS = 256;

    private PasswordUtil() {
    }

    /**
     * 生成 16 字节随机盐值（32 位十六进制字符串）。
     */
    public static String generateSalt() {
        byte[] bytes = new byte[16];
        RANDOM.nextBytes(bytes);
        return toHex(bytes);
    }

    /**
     * 计算密码摘要。
     *
     * @param salt    盐值
     * @param plain   明文密码
     * @return 64 位十六进制摘要
     */
    public static String encrypt(String salt, String plain) {
        if (plain == null) {
            plain = "";
        }
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            digest.update((salt == null ? "" : salt).getBytes(java.nio.charset.StandardCharsets.UTF_8));
            digest.update(plain.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            return toHex(digest.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("当前 JVM 不支持 SHA-256", e);
        }
    }

    /**
     * 生成密码摘要（PBKDF2-HMAC-SHA256，新格式 {@code pbkdf2$迭代次数$hex}）。
     * 仅用于用户密码；邮箱验证码请继续使用 {@link #encrypt}（保持 CHAR(64) 列兼容）。
     *
     * @param salt  盐值
     * @param plain 明文密码
     * @return 新格式摘要
     */
    public static String hashPassword(String salt, String plain) {
        return hashPassword(salt, plain, PBKDF2_ITERATIONS);
    }

    /** 指定迭代次数生成 PBKDF2 摘要（便于测试与未来调参） */
    static String hashPassword(String salt, String plain, int iterations) {
        try {
            PBEKeySpec spec = new PBEKeySpec((plain == null ? "" : plain).toCharArray(),
                    (salt == null ? "" : salt).getBytes(java.nio.charset.StandardCharsets.UTF_8),
                    iterations, PBKDF2_KEY_BITS);
            SecretKeyFactory skf = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256");
            byte[] hash = skf.generateSecret(spec).getEncoded();
            return PBKDF2_PREFIX + iterations + "$" + toHex(hash);
        } catch (NoSuchAlgorithmException | InvalidKeySpecException e) {
            throw new IllegalStateException("当前 JVM 不支持 PBKDF2WithHmacSHA256", e);
        }
    }

    /** 是否为历史单轮 SHA-256 摘要（登录成功后应透明升级为 PBKDF2） */
    public static boolean isLegacyHash(String stored) {
        return stored != null && !stored.startsWith(PBKDF2_PREFIX);
    }

    /**
     * 校验密码是否匹配（自动识别 PBKDF2 新格式与历史 SHA-256 摘要）。
     *
     * @param salt      数据库中的盐值
     * @param plain     用户输入的明文
     * @param expected  数据库中的摘要
     * @return 是否一致
     */
    public static boolean matches(String salt, String plain, String expected) {
        if (expected == null) {
            return false;
        }
        if (expected.startsWith(PBKDF2_PREFIX)) {
            String[] parts = expected.split("\\$");
            if (parts.length != 3) {
                return false;
            }
            int iterations;
            try {
                iterations = Integer.parseInt(parts[1]);
            } catch (NumberFormatException e) {
                return false;
            }
            String actual = hashPassword(salt, plain, iterations);
            return constantTimeEquals(actual, expected);
        }
        // 历史格式：单轮 SHA-256(salt + 明文)
        String actual = encrypt(salt, plain);
        return constantTimeEquals(actual, expected);
    }

    /** 常量时间字符串比较，避免通过响应时间推测摘要 */
    private static boolean constantTimeEquals(String a, String b) {
        if (a == null || b == null) {
            return false;
        }
        byte[] x = a.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        byte[] y = b.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        if (x.length != y.length) {
            return false;
        }
        int diff = 0;
        for (int i = 0; i < x.length; i++) {
            diff |= x[i] ^ y[i];
        }
        return diff == 0;
    }

    private static String toHex(byte[] bytes) {
        char[] out = new char[bytes.length * 2];
        for (int i = 0; i < bytes.length; i++) {
            int v = bytes[i] & 0xFF;
            out[i * 2] = HEX[v >>> 4];
            out[i * 2 + 1] = HEX[v & 0x0F];
        }
        return new String(out);
    }
}
