package com.zhixiaofa.service;

import com.zhixiaofa.common.PageResult;
import com.zhixiaofa.model.DocRecord;
import com.zhixiaofa.model.DocTemplate;

import java.util.List;
import java.util.Map;

/**
 * 法律文书起草业务接口：模板管理 + 按模板渲染生成文书。
 *
 * @author 职小法小组
 * @version 1.0
 */
public interface DocService {

    /** 前台可用模板 */
    List<DocTemplate> listTemplates();

    /** 模板详情（含占位符解析结果） */
    DocTemplate getTemplate(Long id);

    /**
     * 按模板生成文书：把 ${占位符} 替换为用户填写内容。
     *
     * <p>是否允许模型补全用户留空的字段，沿用后台配置 {@code ai.fillDocPlaceholders}；
     * 需要由前端显式指定时调用
     * {@link #generate(Long, Long, Map, boolean)}。</p>
     *
     * @param userId     生成人
     * @param templateId 模板ID
     * @param params     占位符 → 填写值
     * @return 生成并已保存的文书
     */
    DocRecord generate(Long userId, Long templateId, Map<String, String> params);

    /**
     * 按模板生成文书，并显式指定是否允许模型补全用户留空的字段。
     *
     * <p>即使 {@code aiFill=true}，仍需后台 AI 已启用且 {@code ai.fillDocPlaceholders=true}
     * 才会真正调用模型；任一条件不满足或调用失败，留空字段保留「（此处待补充：X）」。</p>
     *
     * @param userId     生成人
     * @param templateId 模板ID
     * @param params     占位符 → 填写值
     * @param aiFill     true=留空字段交给模型起草；false=保留「（此处待补充：X）」
     * @return 生成并已保存的文书
     */
    DocRecord generate(Long userId, Long templateId, Map<String, String> params, boolean aiFill);

    /**
     * 「一句话起草」：从用户口述中抽取当前模板需要的字段，并指出仍缺少的信息。
     *
     * <p>只做抽取与整理，不写库；AI 未启用或调用失败时返回可用结构（{@code aiEnabled=false}
     * 或 {@code ok=false}），由前端提示用户手动填写。只接受模板 placeholders 里存在的字段名，
     * 且不会编造姓名、身份证号、电话、金额、日期等具体信息。</p>
     *
     * @param templateId 模板ID
     * @param known      当前表单已填写的字段（多轮补充时透传，便于合并与判断还缺什么）
     * @param text       用户刚说的一句话（本轮口述）
     * @return {aiEnabled, ok, fields: {字段名:值}, missing: [字段名], ask: 一句追问}
     */
    Map<String, Object> prefillByAi(Long templateId, Map<String, String> known, String text);

    /**
     * 「对话式 AI 起草」解析：识别一句话最匹配的文书模板，抽取字段并代拟长文本。
     *
     * <p>对应前端 {@code POST /api/doc-records/ai-parse}。模型未启用、空文本、调用失败或返回
     * 不是合法 JSON 时返回 {@code null}，由前端自动降级为本地规则解析。</p>
     *
     * @param text       用户这一句话
     * @param templateId 当前模板 id（可为 null）
     * @param known      已收集的字段（占位符名 → 值）
     * @return {templateId, templateName, templateCode, fields, draft} 或 null
     */
    Map<String, Object> aiParse(String text, Long templateId, Map<String, String> known);

    PageResult<DocRecord> myPage(Long userId, int pageNum, int pageSize);

    PageResult<DocRecord> page(String keyword, Long userId, int pageNum, int pageSize);

    DocRecord detail(Long id, Long operatorId, boolean admin);

    DocRecord updateContent(Long id, Long operatorId, String title, String content);

    void delete(Long id, Long operatorId, boolean admin);

    PageResult<DocTemplate> templatePage(String keyword, String category, int pageNum, int pageSize);

    DocTemplate saveTemplate(DocTemplate template);

    DocTemplate updateTemplate(Long id, DocTemplate template);

    void deleteTemplate(Long id);

    List<Map<String, Object>> templateCategoryStats();

    List<Map<String, Object>> templateUsageStats(int limit);
}
