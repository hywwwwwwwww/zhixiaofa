package com.zhixiaofa.service;

import com.zhixiaofa.dao.LawArticleDao;
import com.zhixiaofa.model.LawArticle;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * 空正文自动补全服务测试：验证「只补空正文、已有正文不动、缓存缺失安全跳过、排版规则」。
 */
@DisplayName("LawContentFillService 测试")
class LawContentFillServiceTest {

    private static final String CACHE_JSON =
            "{\"中华人民共和国劳动争议调解仲裁法\":{\"articles\":{"
                    + "\"第一条\":\"为了公正及时解决劳动争议，保护当事人合法权益，促进劳动关系和谐稳定，制定本法。\""
                    + "}}}";

    @TempDir
    Path tmp;

    private File cache(String json) throws Exception {
        Path p = tmp.resolve("law_fetch_result.json");
        Files.write(p, json.getBytes(StandardCharsets.UTF_8));
        return p.toFile();
    }

    private static LawArticle article(long id, String law, String no, String content) {
        LawArticle a = new LawArticle();
        a.setId(id);
        a.setLawName(law);
        a.setArticleNo(no);
        a.setContent(content);
        a.setTitle("原标题");
        a.setCategory("其他");
        return a;
    }

    /** 生产逻辑会做备份 DDL，单测里跳过备份避免依赖数据库 */
    private LawContentFillService service(LawArticleDao dao, File cacheFile) {
        return new LawContentFillService(dao, cacheFile) {
            @Override
            void backupTable() {
                // 单测不连库
            }
        };
    }

    @Test
    @DisplayName("只补空正文：缓存内条目回填，已有正文与缓存外条目不动")
    void fillsOnlyBlankContent() throws Exception {
        LawArticle blankInCache = article(3277, "中华人民共和国劳动争议调解仲裁法", "第一条", null);
        LawArticle hasContent = article(703, "中华人民共和国劳动争议调解仲裁法", "第二条", "已有正文不得覆盖");
        LawArticle blankNotInCache = article(9999, "某新法规", "第一条", "  ");
        LawArticleDao dao = mock(LawArticleDao.class);
        when(dao.findAll()).thenReturn(Arrays.asList(blankInCache, hasContent, blankNotInCache));

        Map<String, Object> r = service(dao, cache(CACHE_JSON)).fillMissing();

        assertEquals(Boolean.TRUE, r.get("checked"));
        assertEquals(2, r.get("missing"));
        assertEquals(1, r.get("filled"));
        assertEquals(1, r.get("stillBlank"));
        List<?> unfillable = (List<?>) r.get("unfillable");
        assertEquals(1, unfillable.size());
        assertEquals("某新法规 第一条", unfillable.get(0));

        ArgumentCaptor<LawArticle> cap = ArgumentCaptor.forClass(LawArticle.class);
        verify(dao, times(1)).update(cap.capture());
        assertEquals(Long.valueOf(3277L), cap.getValue().getId());
        assertEquals("为了公正及时解决劳动争议，保护当事人合法权益，促进劳动关系和谐稳定，制定本法。",
                cap.getValue().getContent());
        assertNotNull(cap.getValue().getUpdatedAt());
        // 其它字段保持原值
        assertEquals("原标题", cap.getValue().getTitle());
        assertEquals("其他", cap.getValue().getCategory());
    }

    @Test
    @DisplayName("缓存文件不存在时安全跳过，不抛异常也不更新")
    void missingCacheSkips() throws Exception {
        LawArticleDao dao = mock(LawArticleDao.class);
        when(dao.findAll()).thenReturn(Arrays.asList(article(1, "甲法", "第一条", null)));

        Map<String, Object> r = service(dao, new File(tmp.toFile(), "not-exist.json")).fillMissing();

        assertEquals(Boolean.FALSE, r.get("checked"));
        assertEquals(0, r.get("filled"));
        assertTrue(String.valueOf(r.get("message")).contains("未找到官网全文缓存"));
        verify(dao, never()).update(any());
    }

    @Test
    @DisplayName("无空正文时直接返回，不更新任何条目")
    void nothingToFill() throws Exception {
        LawArticleDao dao = mock(LawArticleDao.class);
        when(dao.findAll()).thenReturn(Arrays.asList(article(1, "甲法", "第一条", "正文齐全")));

        Map<String, Object> r = service(dao, cache(CACHE_JSON)).fillMissing();

        assertEquals(Boolean.TRUE, r.get("checked"));
        assertEquals(0, r.get("missing"));
        assertEquals(0, r.get("filled"));
        assertTrue(String.valueOf(r.get("message")).contains("无空正文"));
        verify(dao, never()).update(any());
    }

    @Test
    @DisplayName("排版：分项前换行、指定条文款首换行，去空白后与原文一致")
    void formatOfficial() {
        String raw = "用人单位有下列情形之一的，劳动者可以解除劳动合同："
                + "（一）未按照劳动合同约定提供劳动保护或者劳动条件的；"
                + "（二）未及时足额支付劳动报酬的。"
                + "用人单位以暴力、威胁或者非法限制人身自由的手段强迫劳动者劳动的，劳动者可以立即解除劳动合同。";

        String f = LawContentFillService.formatOfficial("中华人民共和国劳动合同法", "第三十八条", raw);

        assertTrue(f.contains("：\r\n（一）"), "分项（一）前应换行");
        assertTrue(f.contains("；\r\n（二）"), "分项（二）前应换行");
        assertTrue(f.contains("。\r\n用人单位以暴力"), "指定款首应换行");
        assertEquals(raw.replaceAll("\\s+", ""), f.replace("\r\n", ""), "换行不影响文字内容");
    }

    @Test
    @DisplayName("规范化比较：库内字面 \\n 与实际换行视为等价")
    void normCmpTreatsLineBreakVariants() {
        assertEquals(LawContentFillService.normCmp("第一条\r\n内容"), LawContentFillService.normCmp("第一条\\n内容"));
        assertEquals("甲乙", LawContentFillService.normCmp(" 甲\n乙\u3000"));
    }
}
