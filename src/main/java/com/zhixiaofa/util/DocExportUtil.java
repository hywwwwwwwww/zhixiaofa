package com.zhixiaofa.util;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * 法律文书导出工具：把「标题 + 纯文本正文」转成真正的 Word 文档（.docx）或纯文本（.txt）。
 *
 * <p>为什么手写 OOXML：项目没有引入 Apache POI 等大依赖，而 .docx 本质是一个按约定组织
 * 的 zip（{@code [Content_Types].xml} + {@code _rels/.rels} + {@code word/document.xml}），
 * 用 JDK 自带的 {@link ZipOutputStream} 就能产出 Word / WPS 都能直接打开的合法文件。</p>
 *
 * <p>排版约定（与页面展示一致）：</p>
 * <ul>
 *   <li>标题：黑体三号（16pt）居中加粗；</li>
 *   <li>正文：宋体小四（12pt）、西文 Times New Roman、1.5 倍行距，逐行成段保留原文缩进；</li>
 *   <li>落款行（6 个以上全角/半角空格起头，或「此致」之后的申请人/签名/日期行）：右对齐并去掉行首推位；</li>
 *   <li>历史数据里没填的 {@code ${字段}} 统一转成「（此处待补充：字段）」，不让模板占位符原样出现在 Word 里。</li>
 * </ul>
 *
 * @author 职小法小组
 * @version 1.0
 */
public final class DocExportUtil {

    /** 默认标题（标题为空时的兜底） */
    private static final String DEFAULT_TITLE = "法律文书";

    /** 落款判定：6 个以上全角/半角空白起头且后面有内容（与 doc-drafting.html renderDocHtml 一致） */
    private static final Pattern SIGN_LINE = Pattern.compile("^[\\u3000\\s]{6,}\\S");

    /** 历史数据里未替换的 ${字段} 占位符 */
    private static final Pattern RESIDUE_PLACEHOLDER = Pattern.compile("\\$\\{\\s*([^}]+?)\\s*\\}");

    /** 正文首行与标题重复判定时，首行的最小长度（防太短误删） */
    private static final int MIN_TITLE_MATCH_LEN = 4;

    /** 文件名中不能出现的字符（Windows 保留字符 + 控制符） */
    private static final Pattern ILLEGAL_FILE_CHARS = Pattern.compile("[\\\\/:*?\"<>|\\r\\n\\t\\u0000-\\u001f]");

    /** XML 1.0 不允许出现的控制字符（保留 \t \n \r，其余剔除，避免 Word 报文档损坏） */
    private static final Pattern ILLEGAL_XML_CHARS = Pattern.compile("[\\u0000-\\u0008\\u000B\\u000C\\u000E-\\u001F]");

    private DocExportUtil() {
    }

    /**
     * 生成 .docx 文件字节（Office Open XML，A4 纸张）。
     *
     * @param title   文书标题，空则用「法律文书」
     * @param content 文书正文（纯文本，按换行分段落）
     * @return 可直接写入响应的字节数组
     */
    public static byte[] toDocx(String title, String content) {
        return toDocx(title, null, content);
    }

    /**
     * 生成 .docx 文件字节，带模板名用于确定规范标题并去掉重复的正文首行。
     *
     * <p>文档内标题只写文书名（如「劳动仲裁申请书」），不把「-姓名 / -日期」这类用于区分记录的后缀带进 Word。</p>
     *
     * @param title        文书标题（记录名），空则用「法律文书」
     * @param templateName 模板名称（可空）
     * @param content      文书正文（纯文本，按换行分段落）
     */
    public static byte[] toDocx(String title, String templateName, String content) {
        List<String> lines = splitLines(cleanPlaceholders(content));
        String docTitle = pickDocTitle(title, templateName, lines);

        StringBuilder body = new StringBuilder(2048);
        body.append(paragraph(docTitle, true, "center", true));
        boolean afterCiZhi = false;
        for (String line : lines) {
            if (line == null || line.trim().isEmpty()) {
                body.append("<w:p><w:pPr><w:spacing w:line=\"360\" w:lineRule=\"auto\"/></w:pPr></w:p>");
                continue;
            }
            String stripped = line.replaceAll("[\\u3000\\s]", "");
            if ("此致".equals(stripped)) {
                afterCiZhi = true;
            }
            boolean sign = SIGN_LINE.matcher(line).find() && stripped.length() <= 40;
            if (!sign && afterCiZhi) {
                String trimmed = line.trim();
                sign = isSignAfterCiZhi(trimmed);
            }
            if (sign) {
                body.append(paragraph(line.replaceAll("^[\\u3000\\s]+", ""), false, "right", false));
            } else {
                body.append(paragraph(line, false, "left", false));
            }
        }

        String documentXml = "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>"
                + "<w:document xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\">"
                + "<w:body>" + body
                + "<w:sectPr>"
                + "<w:pgSz w:w=\"11906\" w:h=\"16838\"/>"
                + "<w:pgMar w:top=\"1440\" w:right=\"1800\" w:bottom=\"1440\" w:left=\"1800\""
                + " w:header=\"851\" w:footer=\"992\" w:gutter=\"0\"/>"
                + "</w:sectPr>"
                + "</w:body></w:document>";

        ByteArrayOutputStream buf = new ByteArrayOutputStream(4096);
        try (ZipOutputStream zip = new ZipOutputStream(buf, StandardCharsets.UTF_8)) {
            putEntry(zip, "[Content_Types].xml", CONTENT_TYPES);
            putEntry(zip, "_rels/.rels", ROOT_RELS);
            putEntry(zip, "word/_rels/document.xml.rels", DOCUMENT_RELS);
            putEntry(zip, "word/styles.xml", STYLES_XML);
            putEntry(zip, "word/document.xml", documentXml);
        } catch (IOException e) {
            // 内存流写出不应失败；包成运行时异常让上层按 500 兜底
            throw new IllegalStateException("生成 Word 文档失败", e);
        }
        return buf.toByteArray();
    }

    /**
     * 生成纯文本导出内容：标题 + 空行 + 正文；首行与标题重复时去掉重复行。
     */
    public static byte[] toTxt(String title, String content) {
        return toTxt(title, null, content);
    }

    /**
     * 生成纯文本导出内容（带模板名判重）。
     *
     * @param title        文书标题
     * @param templateName 模板名称（可空）
     * @param content      文书正文
     */
    public static byte[] toTxt(String title, String templateName, String content) {
        List<String> lines = splitLines(cleanPlaceholders(content));
        String docTitle = pickDocTitle(title, templateName, lines);
        StringBuilder sb = new StringBuilder();
        sb.append(docTitle).append("\r\n\r\n");
        for (int i = 0; i < lines.size(); i++) {
            sb.append(lines.get(i) == null ? "" : lines.get(i));
            if (i < lines.size() - 1) {
                sb.append("\r\n");
            }
        }
        return sb.toString().getBytes(StandardCharsets.UTF_8);
    }

    /**
     * 生成安全的下载文件名：去掉文件系统非法字符与换行、合并空白并限长。
     *
     * @param title 文书标题
     * @param ext   扩展名（docx / txt）
     */
    public static String safeFileName(String title, String ext) {
        String name = title == null ? "" : title.trim();
        name = ILLEGAL_FILE_CHARS.matcher(name).replaceAll("");
        name = name.replaceAll("\\s+", " ").trim();
        if (name.length() > 60) {
            name = name.substring(0, 60).trim();
        }
        if (name.isEmpty()) {
            name = DEFAULT_TITLE;
        }
        String safeExt = ext == null || ext.trim().isEmpty() ? "docx" : ext.trim().toLowerCase();
        return name + "." + safeExt;
    }

    /* ------------------------------------------------------------------ 内部辅助 */

    private static String normalizeTitle(String title) {
        String t = title == null ? "" : title.trim();
        return t.isEmpty() ? DEFAULT_TITLE : t;
    }

    private static List<String> splitLines(String content) {
        List<String> list = new ArrayList<>();
        if (content == null || content.isEmpty()) {
            return list;
        }
        String[] arr = content.replace("\r\n", "\n").replace('\r', '\n').split("\n", -1);
        for (String s : arr) {
            list.add(s);
        }
        // 末尾换行会多出一个空串段落，去掉它避免文档末尾多一行空段
        while (!list.isEmpty() && (list.get(list.size() - 1) == null || list.get(list.size() - 1).isEmpty())) {
            list.remove(list.size() - 1);
        }
        return list;
    }

    /** 清理历史数据里残留的 ${字段} 占位符，统一转成生成时同样的「（此处待补充：字段）」提示 */
    private static String cleanPlaceholders(String content) {
        if (content == null || content.isEmpty()) {
            return content;
        }
        Matcher m = RESIDUE_PLACEHOLDER.matcher(content);
        StringBuffer sb = new StringBuffer(content.length() + 32);
        while (m.find()) {
            m.appendReplacement(sb,
                    Matcher.quoteReplacement("（此处待补充：" + m.group(1).trim() + "）"));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    /**
     * 确定文档内标题并消费正文首行。
     *
     * <p>规范：文书标题只写文书名（「劳动仲裁申请书」），当事人写在正文「申请人：」一栏。
     * 记录标题上的「-姓名」「-日期」只用于列表区分和下载文件名，不进入 Word 标题。</p>
     *
     * @return 文档内使用的标题；若正文首行就是文书名，会把它从 lines 移除，避免文档里重复一行
     */
    private static String pickDocTitle(String title, String templateName, List<String> lines) {
        String safeTitle = normalizeTitle(title);
        String tpl = templateName == null ? "" : templateName.trim();

        if (!lines.isEmpty() && lines.get(0) != null) {
            String first = lines.get(0).trim();
            if (isUsableHeading(first, safeTitle, tpl)) {
                lines.remove(0);
                return first;
            }
            // 未填标题时首行是占位提示：去掉并退到模板名
            if (first.equals("（此处待补充：标题）")) {
                lines.remove(0);
                return tpl.isEmpty() ? safeTitle : tpl;
            }
        }
        // 记录标题带「-姓名 / -日期 / （…）」后缀时，文档内仍用规范的模板名
        if (!tpl.isEmpty() && !safeTitle.equals(tpl)
                && (safeTitle.startsWith(tpl + "-") || safeTitle.startsWith(tpl + " -")
                || safeTitle.startsWith(tpl + "（") || safeTitle.startsWith(tpl + "("))) {
            return tpl;
        }
        return safeTitle;
    }

    /**
     * 正文首行能否作为文书标题：不超过 40 字、不含冒号（排除「申请人：李四」这类字段行），
     * 且等于标题/模板名，或作为前缀出现在带后缀的标题里（如「劳动仲裁申请书」之于「劳动仲裁申请书-李四」）。
     */
    private static boolean isUsableHeading(String first, String safeTitle, String templateName) {
        if (first.isEmpty() || first.length() > 40
                || first.contains("：") || first.contains(":")
                || first.startsWith("（此处待补充：")) {
            return false;
        }
        if (first.equals(safeTitle) || (!templateName.isEmpty() && first.equals(templateName))) {
            return true;
        }
        return first.length() >= MIN_TITLE_MATCH_LEN && safeTitle.startsWith(first);
    }

    /**
     * 「此致」之后的落款行：申请人/签名/日期开头的短行（模板里没有空格推位时也能右对齐）。
     */
    private static boolean isSignAfterCiZhi(String trimmed) {
        if (trimmed.replaceAll("[\\u3000\\s]", "").length() > 30) {
            return false;
        }
        return trimmed.startsWith("申请人") || trimmed.startsWith("签名") || trimmed.startsWith("日期")
                || trimmed.matches("^\\d{4}\\s*年.*月.*日$");
    }

    /**
     * 生成一个段落。
     *
     * @param text   段落文字
     * @param title  是否标题（黑体三号加粗）
     * @param jc     对齐方式：left / center / right
     * @param after  是否在段后留 12pt 间距（标题用）
     */
    private static String paragraph(String text, boolean title, String jc, boolean after) {
        StringBuilder p = new StringBuilder();
        p.append("<w:p><w:pPr>");
        p.append("<w:spacing w:line=\"360\" w:lineRule=\"auto\"");
        if (after) {
            p.append(" w:after=\"240\"");
        }
        p.append("/>");
        if (!"left".equals(jc)) {
            p.append("<w:jc w:val=\"").append(jc).append("\"/>");
        }
        p.append("</w:pPr><w:r><w:rPr>");
        p.append("<w:rFonts w:ascii=\"Times New Roman\" w:hAnsi=\"Times New Roman\" w:eastAsia=\"")
                .append(title ? "黑体" : "宋体").append("\"/>");
        if (title) {
            p.append("<w:b/>");
        }
        int sz = title ? 32 : 24;   // 三号 16pt / 小四 12pt，单位为半磅
        p.append("<w:sz w:val=\"").append(sz).append("\"/><w:szCs w:val=\"").append(sz).append("\"/>");
        p.append("</w:rPr><w:t xml:space=\"preserve\">").append(escapeXml(text)).append("</w:t></w:r></w:p>");
        return p.toString();
    }

    private static String escapeXml(String s) {
        if (s == null || s.isEmpty()) {
            return "";
        }
        String clean = ILLEGAL_XML_CHARS.matcher(s).replaceAll("");
        StringBuilder sb = new StringBuilder(clean.length() + 16);
        for (int i = 0; i < clean.length(); i++) {
            char c = clean.charAt(i);
            switch (c) {
                case '&':
                    sb.append("&amp;");
                    break;
                case '<':
                    sb.append("&lt;");
                    break;
                case '>':
                    sb.append("&gt;");
                    break;
                case '"':
                    sb.append("&quot;");
                    break;
                default:
                    sb.append(c);
            }
        }
        return sb.toString();
    }

    private static void putEntry(ZipOutputStream zip, String name, String xml) throws IOException {
        zip.putNextEntry(new ZipEntry(name));
        zip.write(xml.getBytes(StandardCharsets.UTF_8));
        zip.closeEntry();
    }

    /* ------------------------------------------------------------------ docx 固定部件 */

    private static final String CONTENT_TYPES = "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>"
            + "<Types xmlns=\"http://schemas.openxmlformats.org/package/2006/content-types\">"
            + "<Default Extension=\"rels\" ContentType=\"application/vnd.openxmlformats-package.relationships+xml\"/>"
            + "<Default Extension=\"xml\" ContentType=\"application/xml\"/>"
            + "<Override PartName=\"/word/document.xml\""
            + " ContentType=\"application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml\"/>"
            + "<Override PartName=\"/word/styles.xml\""
            + " ContentType=\"application/vnd.openxmlformats-officedocument.wordprocessingml.styles+xml\"/>"
            + "</Types>";

    private static final String ROOT_RELS = "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>"
            + "<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">"
            + "<Relationship Id=\"rId1\""
            + " Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument\""
            + " Target=\"word/document.xml\"/>"
            + "</Relationships>";

    private static final String DOCUMENT_RELS = "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>"
            + "<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">"
            + "<Relationship Id=\"rId1\""
            + " Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/styles\""
            + " Target=\"styles.xml\"/>"
            + "</Relationships>";

    private static final String STYLES_XML = "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>"
            + "<w:styles xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\">"
            + "<w:docDefaults><w:rPrDefault><w:rPr>"
            + "<w:rFonts w:ascii=\"Times New Roman\" w:hAnsi=\"Times New Roman\" w:eastAsia=\"宋体\"/>"
            + "<w:sz w:val=\"24\"/><w:szCs w:val=\"24\"/>"
            + "</w:rPr></w:rPrDefault><w:pPrDefault/></w:docDefaults>"
            + "<w:style w:type=\"paragraph\" w:default=\"1\" w:styleId=\"Normal\">"
            + "<w:name w:val=\"Normal\"/></w:style>"
            + "</w:styles>";
}
