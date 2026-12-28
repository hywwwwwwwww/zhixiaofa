package com.zhixiaofa.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.zhixiaofa.model.LawArticle;
import com.zhixiaofa.util.JsonUtil;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 官网目录树解析单元测试。
 *
 * <p>回归点：官网目录树的章 / 节标题带名称（如「第一章 总则」），
 * 早期用 {@code ^第.+章$} 匹配不到，导致所有同步条文的 title 为 NULL、
 * 分类退化为仅按法规名判断。这里锁定带名称章节的解析结果。</p>
 */
@DisplayName("LawSyncService 目录树解析测试")
class LawSyncServiceTest {

    private List<LawArticle> parse(String json) throws Exception {
        JsonNode tree = JsonUtil.mapper().readTree(json);
        List<LawArticle> out = new ArrayList<>();
        LawSyncService.getInstance().collectArticles(
                tree, null, null, "中华人民共和国劳动合同法", LocalDate.of(2013, 7, 1), "bbbs", out);
        return out;
    }

    @Test
    @DisplayName("带名称的章标题能识别，条文拿到章节标题并按章节推断分类")
    void chapterTitleWithName() throws Exception {
        List<LawArticle> list = parse("{"
                + "\"title\":\"中华人民共和国劳动合同法\",\"children\":["
                + "  {\"title\":\"第一章 总则\",\"children\":["
                + "    {\"title\":\"第一条\",\"children\":[]},"
                + "    {\"title\":\"第二条\",\"children\":[]}"
                + "  ]},"
                + "  {\"title\":\"第四章 劳动合同的解除和终止\",\"children\":["
                + "    {\"title\":\"第三十七条\",\"children\":[]}"
                + "  ]},"
                + "  {\"title\":\"第二章 劳动合同的订立\",\"children\":["
                + "    {\"title\":\"第十条\",\"children\":[]}"
                + "  ]}"
                + "]}");

        assertEquals(4, list.size());
        assertEquals("第一条", list.get(0).getArticleNo());
        assertEquals("第一章 总则", list.get(0).getTitle());
        assertEquals("第二章 劳动合同的订立", list.get(3).getTitle());
        // 正文不来自目录树，保持 null 由文档导入负责
        assertNull(list.get(0).getContent());
        assertEquals(LawSyncService.SOURCE, list.get(0).getSource());
    }

    @Test
    @DisplayName("节标题带名称时拼成「第X章 · 第Y节」")
    void sectionTitleWithName() throws Exception {
        List<LawArticle> list = parse("{"
                + "\"title\":\"中华人民共和国劳动争议调解仲裁法\",\"children\":["
                + "  {\"title\":\"第三章 仲裁\",\"children\":["
                + "    {\"title\":\"第一节 一般规定\",\"children\":["
                + "      {\"title\":\"第二十七条\",\"children\":[]}"
                + "    ]}"
                + "  ]}"
                + "]}");

        assertEquals(1, list.size());
        assertEquals("第三章 仲裁 · 第一节 一般规定", list.get(0).getTitle());
    }

    @Test
    @DisplayName("子节点里的「第三章」等非条文标题不当作法条收集")
    void nonArticleTitlesIgnored() throws Exception {
        List<LawArticle> list = parse("{"
                + "\"title\":\"中华人民共和国工会法\",\"children\":["
                + "  {\"title\":\"题注\",\"children\":[]},"
                + "  {\"title\":\"目录\",\"children\":[]},"
                + "  {\"title\":\"第一章 总则\",\"children\":["
                + "    {\"title\":\"第一条\",\"children\":[]}"
                + "  ]}"
                + "]}");

        assertEquals(1, list.size());
        assertEquals("第一条", list.get(0).getArticleNo());
    }

    @Test
    @DisplayName("劳动相关标题过滤：命中关键词才收，全文误召回的不收")
    void relevantTitleFilter() {
        assertTrue(LawSyncService.isRelevantTitle("中华人民共和国劳动合同法"));
        assertTrue(LawSyncService.isRelevantTitle("女职工劳动保护特别规定"));
        assertTrue(LawSyncService.isRelevantTitle("保障农民工工资支付条例"));
        assertTrue(LawSyncService.isRelevantTitle("最高人民法院关于审理劳动争议案件适用法律问题的解释一"));
        assertFalse(LawSyncService.isRelevantTitle("中华人民共和国专属经济区和大陆架法"));
        assertFalse(LawSyncService.isRelevantTitle("国有土地上房屋征收与补偿条例"));
        assertFalse(LawSyncService.isRelevantTitle("全国经济普查条例"));
        assertFalse(LawSyncService.isRelevantTitle("农民承担费用和劳务管理条例"));
        assertFalse(LawSyncService.isRelevantTitle(""), "空标题不收");
        // 排除词：仅标题字面含「劳动 / 职工 / 社会保险 / 退休」但与劳动法无关的（刑事/计划生育/对外经贸等）
        assertFalse(LawSyncService.isRelevantTitle(
                "最高人民法院、最高人民检察院、公安部、劳动人事部研究室关于对无期徒刑犯减刑后原审法院发现原判决确有错误予以改判问题的答复"));
        assertFalse(LawSyncService.isRelevantTitle(
                "最高人民检察院关于贪污养老、医疗等社会保险基金能否适用办理贪污贿赂刑事案件适用法律若干问题的解释的批复"));
        assertFalse(LawSyncService.isRelevantTitle(
                "最高人民法院关于违反计划生育政策的超生子女可否列为职工的供养直系亲属等问题的复函"));
        assertFalse(LawSyncService.isRelevantTitle("对外劳务合作管理条例"));
        assertFalse(LawSyncService.isRelevantTitle(
                "最高人民法院关于军队离退休干部腾退军产房纠纷法院是否受理的复函"));
        // 劳动相关（新增发现）
        assertTrue(LawSyncService.isRelevantTitle("中华人民共和国职业病防治法"));
        assertTrue(LawSyncService.isRelevantTitle("全国年节及纪念日放假办法"));
        assertTrue(LawSyncService.isRelevantTitle("国务院关于职工工作时间的规定"));
    }

    @Test
    @DisplayName("分类白名单：只收中央层面法规，地方法规与决定不收")
    void allowedCategoryFilter() {
        assertTrue(LawSyncService.isAllowedCategory("法律"));
        assertTrue(LawSyncService.isAllowedCategory("行政法规"));
        assertTrue(LawSyncService.isAllowedCategory("司法解释"));
        assertFalse(LawSyncService.isAllowedCategory("地方法规"));
        assertFalse(LawSyncService.isAllowedCategory("修改、废止的决定"));
        assertFalse(LawSyncService.isAllowedCategory("有关法律问题和重大问题的决定（部分）"));
        assertFalse(LawSyncService.isAllowedCategory(null));
    }

    @Test
    @DisplayName("职场新人白名单：只保留 22 部面向新人的核心法规")
    void newbieWhitelist() {
        assertEquals(22, LawSyncService.NEWBIE_LAWS.size());
        assertTrue(LawSyncService.isNewbieLaw("中华人民共和国劳动合同法"));
        assertTrue(LawSyncService.isNewbieLaw("职工带薪年休假条例"));
        assertTrue(LawSyncService.isNewbieLaw("最高人民法院关于审理劳动争议案件适用法律问题的解释一"));
        assertFalse(LawSyncService.isNewbieLaw("国务院关于高级专家离休退休若干问题的暂行规定"));
        assertFalse(LawSyncService.isNewbieLaw("退役军人就业创业促进条例"));
        assertFalse(LawSyncService.isNewbieLaw("中华人民共和国劳动保险条例"));
        assertFalse(LawSyncService.isNewbieLaw(null));
    }

    @Test
    @DisplayName("缺失条文识别：官网目录树里有、本库没有的条号需要补回")
    void missingArticlesDetected() throws Exception {
        List<LawArticle> official = parse("{"
                + "\"title\":\"中华人民共和国劳动争议调解仲裁法\",\"children\":["
                + "  {\"title\":\"第一章 总则\",\"children\":["
                + "    {\"title\":\"第一条\",\"children\":[]},"
                + "    {\"title\":\"第二条\",\"children\":[]},"
                + "    {\"title\":\"第三条\",\"children\":[]}"
                + "  ]}"
                + "]}");
        java.util.Set<String> existing = new java.util.HashSet<>(java.util.Arrays.asList("第二条", "第三条"));
        List<LawArticle> missing = LawSyncService.getInstance().missingArticles(official, existing);
        assertEquals(1, missing.size());
        assertEquals("第一条", missing.get(0).getArticleNo());
        assertNull(missing.get(0).getContent(), "骨架正文由后续补正文步骤回填");
        // 本库已有全部条号 → 不需要补
        assertTrue(LawSyncService.getInstance().missingArticles(official,
                new java.util.HashSet<>(java.util.Arrays.asList("第一条", "第二条", "第三条"))).isEmpty());
    }
}
