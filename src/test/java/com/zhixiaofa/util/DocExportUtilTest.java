package com.zhixiaofa.util;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 法律文书导出工具测试：校验 .docx 是合法 OOXML 包、排版规则与纯文本导出。
 */
@DisplayName("DocExportUtil 文书导出测试")
class DocExportUtilTest {

    private static Map<String, String> unzip(byte[] bytes) throws IOException {
        Map<String, String> map = new LinkedHashMap<>();
        try (ZipInputStream zis = new ZipInputStream(new ByteArrayInputStream(bytes), StandardCharsets.UTF_8)) {
            ZipEntry e;
            while ((e = zis.getNextEntry()) != null) {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buf = new byte[1024];
                int n;
                while ((n = zis.read(buf)) > 0) {
                    out.write(buf, 0, n);
                }
                map.put(e.getName(), out.toString(StandardCharsets.UTF_8));
            }
        }
        return map;
    }

    @Test
    @DisplayName("toDocx 产出合法 OOXML zip：包含内容类型、关系、正文与样式部件")
    void toDocxBuildsValidPackage() throws Exception {
        byte[] bytes = DocExportUtil.toDocx("解除劳动合同通知书", "第一条 正文内容");
        Map<String, String> parts = unzip(bytes);

        assertTrue(parts.containsKey("[Content_Types].xml"));
        assertTrue(parts.containsKey("_rels/.rels"));
        assertTrue(parts.containsKey("word/_rels/document.xml.rels"));
        assertTrue(parts.containsKey("word/document.xml"));
        assertTrue(parts.containsKey("word/styles.xml"));

        assertTrue(parts.get("[Content_Types].xml").contains("wordprocessingml.document.main+xml"));
        String doc = parts.get("word/document.xml");
        assertTrue(doc.contains("<w:document"));
        assertTrue(doc.contains("<w:sectPr>"));
        assertTrue(doc.contains("解除劳动合同通知书"));
        assertTrue(doc.contains("第一条 正文内容"));
        assertTrue(doc.contains("宋体"));
        assertTrue(doc.contains("Times New Roman"));
    }

    @Test
    @DisplayName("标题：黑体三号居中加粗；落款：右对齐并去掉行首推位；正文默认左对齐")
    void docxLayoutRules() throws Exception {
        String content = "解除劳动合同通知书\n\n尊敬的贵公司：\n　　本人现依据规定解除合同。\n\n　　　　　　　　　　　　　　　　　　申请人：张三\n"
                + "　　　　　　　　　　　　　　　　　　日期：2026-12-23";
        Map<String, String> parts = unzip(DocExportUtil.toDocx("解除劳动合同通知书", content));
        String doc = parts.get("word/document.xml");

        // 标题段落：居中 + 黑体 + 加粗 + 三号(32 半磅)
        assertTrue(doc.contains("<w:jc w:val=\"center\"/>"));
        assertTrue(doc.contains("w:eastAsia=\"黑体\""));
        assertTrue(doc.contains("<w:b/>"));
        assertTrue(doc.contains("<w:sz w:val=\"32\"/>"));
        // 正文：小四 24 半磅
        assertTrue(doc.contains("<w:sz w:val=\"24\"/>"));
        // 落款两行右对齐且去掉行首全角空格
        assertTrue(doc.contains("<w:jc w:val=\"right\"/>"));
        assertTrue(doc.contains(">申请人：张三</w:t>"));
        assertTrue(doc.contains(">日期：2026-12-23</w:t>"));
        assertFalse(doc.contains(">　　　　申请人：张三</w:t>"));
        // 正文行保留原缩进（首行全角空格仅 2 个，不属落款）
        assertTrue(doc.contains(">　　本人现依据规定解除合同。</w:t>"));
    }

    @Test
    @DisplayName("正文首行与标题相同则去重，避免文档里出现两遍标题")
    void deDuplicatesTitle() throws Exception {
        Map<String, String> parts = unzip(
                DocExportUtil.toDocx("辞职通知书", "辞职通知书\n\n公司领导：\n本人因个人原因辞职。"));
        String doc = parts.get("word/document.xml");
        int first = doc.indexOf(">辞职通知书</w:t>");
        assertTrue(first > 0);
        assertEquals(-1, doc.indexOf(">辞职通知书</w:t>", first + 1), "标题只应出现一次");
    }

    @Test
    @DisplayName("XML 特殊字符被正确转义，非法控制字符被剔除")
    void escapesXml() throws Exception {
        String content = "试用期工资不低于 1000 < 2000 & \"合同\" > 0 的约定，\u0007可能无效";
        Map<String, String> parts = unzip(DocExportUtil.toDocx("测试 <文书> & 标题", content));
        String doc = parts.get("word/document.xml");
        assertTrue(doc.contains("测试 &lt;文书&gt; &amp; 标题"));
        assertTrue(doc.contains("1000 &lt; 2000 &amp; &quot;合同&quot; &gt; 0"));
        assertFalse(doc.contains("\u0007"), "XML 控制字符应被剔除");
    }

    @Test
    @DisplayName("空标题与空正文也可导出（落回默认标题）")
    void handlesEmptyInput() throws Exception {
        Map<String, String> parts = unzip(DocExportUtil.toDocx(null, null));
        String doc = parts.get("word/document.xml");
        assertTrue(doc.contains(">法律文书</w:t>"));
        assertTrue(doc.contains("</w:body></w:document>"));
    }

    @Test
    @DisplayName("toTxt：标题 + 空行 + 正文，CRLF 换行，首行重复标题去重")
    void toTxtFormat() {
        String txt = new String(DocExportUtil.toTxt("辞职通知书", "辞职通知书\n公司领导：\n本人辞职。\n"),
                StandardCharsets.UTF_8);
        assertEquals("辞职通知书\r\n\r\n公司领导：\r\n本人辞职。", txt);
    }

    @Test
    @DisplayName("历史数据残留的 ${字段} 转成「（此处待补充：字段）」，Word 里不再出现原始占位符")
    void leftoverPlaceholdersCleaned() throws Exception {
        String content = "劳动仲裁申请书\n\n申请人：李四    性别：${性别}    身份证号：${身份证号}\n"
                + "请求事项：\n${请求事项}\n此致\n${受理机构}\n申请人（签名）：李四\n日期：${申请日期}";
        Map<String, String> parts = unzip(
                DocExportUtil.toDocx("劳动仲裁申请书-李四", "劳动仲裁申请书", content));
        String doc = parts.get("word/document.xml");
        assertFalse(doc.contains("${"), "不应残留 ${} 占位符");
        assertTrue(doc.contains("（此处待补充：性别）"));
        assertTrue(doc.contains("（此处待补充：身份证号）"));
        assertTrue(doc.contains("（此处待补充：请求事项）"));
        assertTrue(doc.contains("（此处待补充：受理机构）"));
        assertTrue(doc.contains("（此处待补充：申请日期）"));
    }

    @Test
    @DisplayName("Word 文档标题用规范文书名（劳动仲裁申请书），记录名里的「-姓名」只留在文件名")
    void docTitleUsesDocNameNotRecordName() throws Exception {
        String content = "劳动仲裁申请书\n\n申请人：李四";
        // 显式传模板名：标题「劳动仲裁申请书-李四」→ 文档标题「劳动仲裁申请书」，正文首行去重
        String doc = unzip(DocExportUtil.toDocx("劳动仲裁申请书-李四", "劳动仲裁申请书", content))
                .get("word/document.xml");
        assertEquals(1, countOccurrences(doc, "劳动仲裁申请书"), "只应有一行标题");
        assertTrue(doc.contains(">劳动仲裁申请书</w:t>"));
        assertFalse(doc.contains("劳动仲裁申请书-李四"), "记录名后缀 -李四 不应进入文档标题");
        assertTrue(doc.contains(">申请人：李四</w:t>"));
        // 不传模板名时也按正文首行识别出文书名
        String doc2 = unzip(DocExportUtil.toDocx("劳动仲裁申请书-李四", content))
                .get("word/document.xml");
        assertEquals(1, countOccurrences(doc2, "劳动仲裁申请书"));
        assertFalse(doc2.contains("劳动仲裁申请书-李四"));
        // 正文首行不是标题时，记录名的「-姓名」后缀同样用模板名兜底
        String doc3 = unzip(DocExportUtil.toDocx("劳动仲裁申请书-李四", "劳动仲裁申请书",
                "申请人：李四\n请求事项：支付拖欠工资")).get("word/document.xml");
        assertTrue(doc3.contains(">劳动仲裁申请书</w:t>"));
        assertFalse(doc3.contains("劳动仲裁申请书-李四"));
        // toTxt 同样使用规范标题
        String txt = new String(DocExportUtil.toTxt("劳动仲裁申请书-李四", "劳动仲裁申请书", content),
                StandardCharsets.UTF_8);
        assertEquals("劳动仲裁申请书\r\n\r\n\r\n申请人：李四", txt);
        // 下载文件名仍保留记录名，便于区分不同人的文书
        assertEquals("劳动仲裁申请书-李四.docx", DocExportUtil.safeFileName("劳动仲裁申请书-李四", "docx"));
    }

    @Test
    @DisplayName("正文首行是未填的标题占位提示时，标题退到模板名且不留下占位行")
    void unfilledTitlePlaceholderFallsBackToTemplate() throws Exception {
        String doc = unzip(DocExportUtil.toDocx("劳动仲裁申请书-2026-12-23", "劳动仲裁申请书",
                "（此处待补充：标题）\n\n申请人：李四")).get("word/document.xml");
        assertTrue(doc.contains(">劳动仲裁申请书</w:t>"));
        assertFalse(doc.contains("劳动仲裁申请书-2026-12-23"));
        assertFalse(doc.contains("此处待补充：标题"));
    }

    @Test
    @DisplayName("「此致」后的申请人（签名）/日期行即使没有空格推位也右对齐")
    void signatureAfterCiZhiRightAligned() throws Exception {
        String content = "劳动仲裁申请书\n\n请求事项：支付工资\n\n此致\n北京市朝阳区劳动人事争议仲裁委员会\n"
                + "申请人（签名）：李四\n日期：2026-12-23";
        String doc = unzip(DocExportUtil.toDocx("劳动仲裁申请书-李四", "劳动仲裁申请书", content))
                .get("word/document.xml");
        // 此致之前的「申请人」信息行不受影响；此致之后的签名、日期右对齐
        assertTrue(doc.contains("<w:jc w:val=\"right\"/></w:pPr><w:r><w:rPr>"));
        assertTrue(signParagraph(doc, "申请人（签名）：李四"));
        assertTrue(signParagraph(doc, "日期：2026-12-23"));
        // 仲裁委那行保持左对齐
        String comit = paragraphXml(doc, "北京市朝阳区劳动人事争议仲裁委员会");
        assertFalse(comit.contains("<w:jc w:val=\"right\"/>"));
    }

    private static int countOccurrences(String text, String key) {
        int n = 0;
        int idx = 0;
        while ((idx = text.indexOf(key, idx)) >= 0) {
            n++;
            idx += key.length();
        }
        return n;
    }

    private static String paragraphXml(String doc, String text) {
        int i = doc.indexOf(">" + text + "</w:t>");
        if (i < 0) {
            return "";
        }
        int start = doc.lastIndexOf("<w:p>", i);
        int end = doc.indexOf("</w:p>", i);
        return doc.substring(start, end + 6);
    }

    private static boolean signParagraph(String doc, String text) {
        return paragraphXml(doc, text).contains("<w:jc w:val=\"right\"/>");
    }

    @Test
    @DisplayName("safeFileName：去非法字符、合并空白、限长、空标题兜底")
    void safeFileNameRules() {
        assertEquals("解除劳动合同通知书.docx", DocExportUtil.safeFileName(" 解除劳动合同通知书 ", "docx"));
        assertEquals("合同第1稿.txt", DocExportUtil.safeFileName("合同/第:1*稿?\r\n", "txt"));
        assertEquals("法律文书.docx", DocExportUtil.safeFileName("   ", "docx"));
        assertEquals("法律文书.docx", DocExportUtil.safeFileName(null, "docx"));
        String longName = DocExportUtil.safeFileName("测试".repeat(50), "docx");
        assertTrue(longName.length() <= 60 + ".docx".length());
        assertTrue(longName.endsWith(".docx"));
        assertEquals("a.docx", DocExportUtil.safeFileName("a", null));
    }
}
