package com.zhixiaofa.service.impl;

import com.zhixiaofa.common.PageResult;
import com.zhixiaofa.common.ResultCode;
import com.zhixiaofa.dao.DocRecordDao;
import com.zhixiaofa.dao.DocTemplateDao;
import com.zhixiaofa.dao.impl.DocRecordDaoImpl;
import com.zhixiaofa.dao.impl.DocTemplateDaoImpl;
import com.zhixiaofa.exception.BizException;
import com.zhixiaofa.model.DocRecord;
import com.zhixiaofa.model.DocTemplate;
import com.zhixiaofa.util.AiConfig;
import com.zhixiaofa.service.DocService;
import com.zhixiaofa.util.DateUtil;
import com.zhixiaofa.util.JsonUtil;
import com.zhixiaofa.util.StringUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 文书起草业务实现。
 *
 * <p>模板渲染：模板正文中的占位符写作 <code>${字段名}</code>，
 * 生成时用正则 {@code \$\{([^}]+)\}} 逐个替换；用户没填的字段保留占位符原样，
 * 这样下载出来的文书能一眼看出哪些地方还需要补。</p>
 *
 * @author 职小法小组
 * @version 1.0
 */
public class DocServiceImpl implements DocService {

    private static final Logger log = LoggerFactory.getLogger(DocServiceImpl.class);

    /** 占位符正则：${xxx} */
    private static final Pattern PLACEHOLDER = Pattern.compile("\\$\\{([^}]+)\\}");

    private final DocTemplateDao templateDao;
    private final DocRecordDao docDao;

    /* ---------------- 构造器注入（便于单元测试注入 Mock DAO） ---------------- */

    /** 生产环境使用：装配各 Dao 的 JDBC 实现 */
    public DocServiceImpl() {
        this(new DocTemplateDaoImpl(), new DocRecordDaoImpl());
    }

    /**
     * 测试 / 依赖注入使用：由外部传入 Dao 实现，便于用 Mockito 打桩。
     *
     * @param templateDao templateDao
     * @param docDao docDao
     */
    public DocServiceImpl(DocTemplateDao templateDao, DocRecordDao docDao) {
        this.templateDao = templateDao;
        this.docDao = docDao;
    }

    @Override
    public List<DocTemplate> listTemplates() {
        return templateDao.findEnabled();
    }

    @Override
    public DocTemplate getTemplate(Long id) {
        DocTemplate t = templateDao.findById(id);
        if (t == null) {
            throw new BizException(ResultCode.DATA_NOT_FOUND, "文书模板不存在");
        }
        t.setPlaceholders(parsePlaceholders(t.getContentTemplate()));
        return t;
    }

    @Override
    public DocRecord generate(Long userId, Long templateId, Map<String, String> params) {
        // 旧调用方（单测等）未显式指定时，沿用后台配置 ai.fillDocPlaceholders
        return generate(userId, templateId, params, AiConfig.fillDocPlaceholders());
    }

    @Override
    public DocRecord generate(Long userId, Long templateId, Map<String, String> params, boolean aiFill) {
        DocTemplate template = getTemplate(templateId);
        if (template.getEnabled() == null || template.getEnabled() != 1) {
            throw new BizException(ResultCode.OPERATION_NOT_ALLOWED, "该模板已停用");
        }
        Map<String, String> safeParams = params == null ? new LinkedHashMap<>() : params;
        String content = render(template.getContentTemplate(), safeParams);
        // 若模型可用、后台开关打开且用户勾选了「AI 补全」：把「（此处待补充：X）」这类**用户留空的**字段交给模型起草。
        // ⚠️ 只填空，**绝不改动模板自身的固定条款、法条引用与格式**（那是文书的法律骨架）。
        content = aiFillMissing(content, template.getName(), safeParams, aiFill);

        String title = safeParams.get("标题");
        if (StringUtil.isEmpty(title)) {
            title = template.getName() + "-" + DateUtil.format(DateUtil.now()).substring(0, 10);
        }
        title = title.trim();
        // 列宽与 TEXT 容量对齐：doc_record.title VARCHAR(200)、content TEXT
        if (title.length() > 200) {
            throw new BizException(ResultCode.PARAM_ERROR, "文书标题最多 200 个字符，请精简“标题”字段");
        }
        if (content != null && content.length() > 15000) {
            throw new BizException(ResultCode.PARAM_ERROR, "生成内容过长（最多 15000 字），请精简填写内容后重试");
        }
        LocalDateTime now = DateUtil.now();
        DocRecord record = new DocRecord();
        record.setUserId(userId);
        record.setTemplateId(templateId);
        record.setTitle(title);
        record.setParamsJson(JsonUtil.toJson(safeParams));
        record.setContent(content);
        record.setCreatedAt(now);
        record.setUpdatedAt(now);
        Long id = docDao.insert(record);
        record.setId(id);
        record.setTemplateName(template.getName());
        log.info("生成文书: id={}, userId={}, template={}", id, userId, template.getCode());
        return record;
    }

    @Override
    public PageResult<DocRecord> myPage(Long userId, int pageNum, int pageSize) {
        pageNum = Math.max(1, pageNum);
        pageSize = clamp(pageSize);
        long total = docDao.countByUserId(userId);
        if (total == 0) {
            return PageResult.empty(pageNum, pageSize);
        }
        return PageResult.of(docDao.findByUserId(userId, (pageNum - 1) * pageSize, pageSize),
                total, pageNum, pageSize);
    }

    @Override
    public PageResult<DocRecord> page(String keyword, Long userId, int pageNum, int pageSize) {
        pageNum = Math.max(1, pageNum);
        pageSize = clamp(pageSize);
        long total = docDao.countByCondition(keyword, userId);
        if (total == 0) {
            return PageResult.empty(pageNum, pageSize);
        }
        return PageResult.of(docDao.findByCondition(keyword, userId, (pageNum - 1) * pageSize, pageSize),
                total, pageNum, pageSize);
    }

    @Override
    public DocRecord detail(Long id, Long operatorId, boolean admin) {
        DocRecord record = docDao.findByIdWithDetail(id);
        if (record == null) {
            throw new BizException(ResultCode.DATA_NOT_FOUND, "文书不存在");
        }
        if (!admin && !record.getUserId().equals(operatorId)) {
            throw new BizException(ResultCode.FORBIDDEN, "无权查看他人的文书");
        }
        return record;
    }

    @Override
    public DocRecord updateContent(Long id, Long operatorId, String title, String content) {
        DocRecord record = detail(id, operatorId, false);
        if (StringUtil.isNotEmpty(title)) {
            if (title.trim().length() > 200) {
                throw new BizException(ResultCode.PARAM_ERROR, "文书标题最多 200 个字符");
            }
            record.setTitle(title.trim());
        }
        if (StringUtil.isNotEmpty(content)) {
            if (content.length() > 15000) {
                throw new BizException(ResultCode.PARAM_ERROR, "文书内容最多 15000 字");
            }
            record.setContent(content);
        }
        record.setUpdatedAt(DateUtil.now());
        docDao.update(record);
        return record;
    }

    @Override
    public void delete(Long id, Long operatorId, boolean admin) {
        detail(id, operatorId, admin);
        docDao.deleteById(id);
        log.info("删除文书: id={}, operator={}", id, operatorId);
    }

    @Override
    public PageResult<DocTemplate> templatePage(String keyword, String category, int pageNum, int pageSize) {
        pageNum = Math.max(1, pageNum);
        pageSize = clamp(pageSize);
        long total = templateDao.countByCondition(keyword, category);
        if (total == 0) {
            return PageResult.empty(pageNum, pageSize);
        }
        return PageResult.of(templateDao.findByCondition(keyword, category, (pageNum - 1) * pageSize, pageSize),
                total, pageNum, pageSize);
    }

    @Override
    public DocTemplate saveTemplate(DocTemplate template) {
        validateTemplate(template);
        if (templateDao.findByCode(template.getCode()) != null) {
            throw new BizException(ResultCode.DUPLICATE_OPERATION, "模板编码 " + template.getCode() + " 已存在");
        }
        template.setCreatedAt(DateUtil.now());
        if (template.getSortNo() == null) {
            template.setSortNo(0);
        }
        if (template.getEnabled() == null) {
            template.setEnabled(1);
        }
        Long id = templateDao.insert(template);
        template.setId(id);
        return template;
    }

    @Override
    public DocTemplate updateTemplate(Long id, DocTemplate template) {
        DocTemplate old = getTemplate(id);
        validateTemplate(template);
        template.setId(old.getId());
        template.setCode(old.getCode());
        template.setCreatedAt(old.getCreatedAt());
        templateDao.update(template);
        return templateDao.findById(id);
    }

    @Override
    public void deleteTemplate(Long id) {
        DocTemplate t = getTemplate(id);
        // doc_record.template_id 有外键约束（ON DELETE RESTRICT），先翻译成业务提示
        try {
            templateDao.deleteById(id);
        } catch (RuntimeException e) {
            log.warn("删除模板失败: id={}", id, e);
            throw new BizException(ResultCode.OPERATION_NOT_ALLOWED,
                    "模板「" + t.getName() + "」已被用户使用，无法删除，可改为停用");
        }
    }

    @Override
    public List<Map<String, Object>> templateCategoryStats() {
        return templateDao.countGroupByCategory();
    }

    @Override
    public List<Map<String, Object>> templateUsageStats(int limit) {
        return docDao.topTemplates(limit);
    }

    // ------------------------------------------------------------------ 私有方法

    /** 用正则找出模板里所有占位符，按出现顺序去重 */
    /** 占位符解析（包级可见，便于单元测试） */
    List<String> parsePlaceholders(String template) {
        List<String> list = new ArrayList<>();
        if (template == null) {
            return list;
        }
        Matcher m = PLACEHOLDER.matcher(template);
        while (m.find()) {
            String key = m.group(1).trim();
            if (!list.contains(key)) {
                list.add(key);
            }
        }
        return list;
    }

    /** 渲染：逐个替换占位符，未填写的位置保持原样以便人工补齐 */
    /** 占位符渲染（包级可见，便于单元测试） */
    String render(String template, Map<String, String> params) {
        if (template == null) {
            return "";
        }
        Matcher m = PLACEHOLDER.matcher(template);
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
            String key = m.group(1).trim();
            String value = params.get(key);
            if (value == null) {
                value = lookup(params, key);
            }
            if (StringUtil.isEmpty(value)) {
                value = "（此处待补充：" + key + "）";
            }
            m.appendReplacement(sb, Matcher.quoteReplacement(value));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    /** 空字段标记，与 {@link #render} 里留的文案必须一致 */
    private static final java.util.regex.Pattern TODO_MARK =
            java.util.regex.Pattern.compile("（此处待补充：([^）]+)）");

    /**
     * 让模型补全用户留空的字段。
     *
     * <p><b>只做一件事</b>：把 {@code （此处待补充：X）} 换成模型写的内容。
     * 模板里其余文字（固定条款、格式、已有内容）一个字都不动 —— 文书是有法律效力的格式文本，
     * 让模型重写整篇风险太高。</p>
     *
     * <p>任何一步出问题（未启用 / 调用失败 / 返回不是合法 JSON / 字段对不上）都**原样返回**，
     * 也就是保留「（此处待补充：X）」让用户自己填 —— 保持原先的可预期行为。</p>
     */
    private String aiFillMissing(String content, String templateName, Map<String, String> params, boolean aiFill) {
        if (!aiFill || !AiConfig.isEnabled() || !AiConfig.fillDocPlaceholders() || StringUtil.isEmpty(content)) {
            return content;
        }
        java.util.LinkedHashSet<String> missing = new java.util.LinkedHashSet<>();
        java.util.regex.Matcher mm = TODO_MARK.matcher(content);
        while (mm.find()) {
            missing.add(mm.group(1).trim());
        }
        if (missing.isEmpty()) {
            return content;
        }
        try {
            String raw = LlmClient.chat(DOC_SYSTEM_PROMPT,
                    buildDocUserMessage(templateName, params, missing));
            Map<String, String> filled = parseJsonObject(raw);
            int n = 0;
            for (Map.Entry<String, String> e : filled.entrySet()) {
                String key = e.getKey() == null ? "" : e.getKey().trim();
                String val = e.getValue();
                if (key.isEmpty() || StringUtil.isEmpty(val)) {
                    continue;
                }
                content = content.replace("（此处待补充：" + key + "）", val);
                n++;
            }
            if (n == 0) {
                return content;
            }
            content = content + "\n\n（本份文书中 " + n + " 处内容由 AI 起草，请核对后再使用。）";
            log.info("文书 AI 补全 {} 个空字段: template={}", n, templateName);
            return content;
        } catch (Exception e) {
            log.warn("文书 AI 补全失败，保留待补充标记: {}", e.getMessage());
            return content;
        }
    }

    /* ================= 「一句话起草」：从口述里抽取模板字段 ================= */

    /** 选填字段（与前端 isOptionalField 口径一致）：缺失时不算「缺少信息」，不追问 */
    private static final Pattern OPTIONAL_FIELD = Pattern.compile("住址|备注|补充|其他|说明");

    /** 「一句话起草」系统提示词：只要 JSON，只填模板字段，禁止编造个人具体信息 */
    private static final String PREFILL_SYSTEM_PROMPT =
            "你是中国法律文书起草助手。用户用一两句话描述了自己的情况，你要从描述里抽取信息，"
          + "帮他填写一份法律文书的表单。\n"
          + "硬约束：\n"
          + "1. 只输出**一个 JSON 对象**，不要任何解释文字、不要用 ``` 代码块包裹：\n"
          + "   {\"fields\":{\"字段名\":\"值\"},\"missing\":[\"字段名\"],\"ask\":\"一句追问\"}\n"
          + "2. fields 的键必须是【模板需要的字段】里列出的字段名；只输出能从用户描述（含此前已填信息）中得知的字段，"
          + "此前已填写的字段除非这句话明确更正，否则不要重复输出。\n"
          + "3. 严禁编造具体信息：申请人姓名、性别、身份证号、联系电话、住址、被申请人（单位）名称、受理机构、"
          + "金额、日期等用户没给的，一律不要猜 —— 放进 missing 等用户补充。"
          + "「请求事项」「事实与理由」可以依据用户描述整理成规范、通顺的表述，但不得添加用户未提供的事实；"
          + "「标题」可直接用模板名称；「申请日期」可填【今天日期】。\n"
          + "4. missing 只列【模板需要的字段】中必填且目前仍缺的字段（「住址」等选填字段不要列）；按重要程度排序。\n"
          + "5. ask 用一句简短、口语化的中文告诉用户还需要补充哪些信息（一次问清、不要太长）；若已齐全则填空字符串。";

    @Override
    public Map<String, Object> prefillByAi(Long templateId, Map<String, String> known, String text) {
        DocTemplate template = getTemplate(templateId);
        if (template.getEnabled() == null || template.getEnabled() != 1) {
            throw new BizException(ResultCode.OPERATION_NOT_ALLOWED, "该模板已停用");
        }
        String utterance = text == null ? "" : text.trim();
        if (utterance.isEmpty()) {
            throw new BizException(ResultCode.PARAM_ERROR, "请先用一句话描述你的情况");
        }
        if (utterance.length() > 1200) {
            utterance = utterance.substring(0, 1200);
        }
        List<String> needs = template.getPlaceholders() == null
                ? new ArrayList<>() : template.getPlaceholders();
        Map<String, String> safeKnown = known == null ? new LinkedHashMap<>() : known;

        Map<String, Object> out = new LinkedHashMap<>();
        Map<String, String> fields = new LinkedHashMap<>();
        List<String> missing = new ArrayList<>();
        out.put("aiEnabled", AiConfig.isEnabled());
        out.put("ok", true);
        out.put("fields", fields);
        out.put("missing", missing);
        out.put("ask", "");
        if (!AiConfig.isEnabled() || needs.isEmpty()) {
            if (!AiConfig.isEnabled()) {
                out.put("ask", "AI 暂未启用，请直接在左侧手动填写");
            }
            return out;
        }

        try {
            String raw = LlmClient.chat(PREFILL_SYSTEM_PROMPT,
                    buildPrefillMessage(template, needs, safeKnown, utterance));
            com.fasterxml.jackson.databind.JsonNode node = parseJsonNode(raw);
            if (node == null || !node.isObject()) {
                throw new IllegalStateException("模型返回的不是合法 JSON 对象");
            }
            java.util.LinkedHashSet<String> allowed = new java.util.LinkedHashSet<>(needs);

            // 1) 抽取到的字段：只收模板里存在的字段名，值非空且限长
            com.fasterxml.jackson.databind.JsonNode fn = node.get("fields");
            if (fn != null && fn.isObject()) {
                java.util.Iterator<String> it = fn.fieldNames();
                while (it.hasNext()) {
                    String key = it.next();
                    if (key == null || !allowed.contains(key)) {
                        continue;
                    }
                    String val = fn.path(key).asText("");
                    val = val == null ? "" : val.trim();
                    if (val.isEmpty()) {
                        continue;
                    }
                    int cap = "标题".equals(key) ? 80 : 2000;
                    if (val.length() > cap) {
                        val = val.substring(0, cap);
                    }
                    fields.put(key, val);
                }
            }

            // 2) 还缺什么：模型给的 missing + 后端对「必填且没值」的字段兜底（选填不追问）
            java.util.LinkedHashSet<String> missSet = new java.util.LinkedHashSet<>();
            com.fasterxml.jackson.databind.JsonNode mn = node.get("missing");
            if (mn != null && mn.isArray()) {
                for (com.fasterxml.jackson.databind.JsonNode m : mn) {
                    String k = m.asText("");
                    if (k != null && allowed.contains(k)) {
                        missSet.add(k);
                    }
                }
            }
            for (String k : allowed) {
                if (OPTIONAL_FIELD.matcher(k).find()) {
                    continue;
                }
                boolean hasVal = fields.containsKey(k) || StringUtil.isNotEmpty(lookup(safeKnown, k));
                if (!hasVal) {
                    missSet.add(k);
                }
            }
            for (String k : new ArrayList<>(missSet)) {
                boolean hasVal = fields.containsKey(k) || StringUtil.isNotEmpty(lookup(safeKnown, k));
                if (hasVal) {
                    missSet.remove(k);
                }
            }
            missing.addAll(missSet);

            // 3) 追问话术：优先用模型给的；没有就按 missing 自动拼
            String ask = node.path("ask").asText("");
            ask = ask == null ? "" : ask.trim();
            if (missing.isEmpty()) {
                ask = "";
            } else if (ask.isEmpty()) {
                ask = "还需要你补充：" + String.join("、", missing) + "。可以直接再补一句，或在左侧表单填写。";
            }
            out.put("ask", ask);
        } catch (Exception e) {
            log.warn("文书「一句话起草」调用模型失败: {}", e.getMessage());
            fields.clear();
            missing.clear();
            out.put("ok", false);
            out.put("ask", "AI 暂时没响应，请稍后重试，或直接在左侧手动填写");
        }
        return out;
    }

    /** 「一句话起草」用户消息：今天日期 + 模板字段 + 此前已填 + 用户刚说的话 */
    private String buildPrefillMessage(DocTemplate template, List<String> needs,
                                       Map<String, String> known, String utterance) {
        java.util.LinkedHashSet<String> uniq = new java.util.LinkedHashSet<>(needs);
        StringBuilder sb = new StringBuilder();
        sb.append("【今天日期】").append(DateUtil.format(DateUtil.now()).substring(0, 10)).append("\n\n");
        sb.append("【文书模板】").append(template.getName()).append("\n\n");
        sb.append("【模板需要的字段】\n");
        for (String n : uniq) {
            sb.append("- ").append(n);
            if (OPTIONAL_FIELD.matcher(n).find()) {
                sb.append("（选填）");
            }
            sb.append("\n");
        }
        sb.append("\n【此前已填写的字段】\n");
        boolean any = false;
        for (String n : uniq) {
            String v = lookup(known, n);
            if (StringUtil.isNotEmpty(v)) {
                sb.append("- ").append(n).append("：").append(v).append("\n");
                any = true;
            }
        }
        if (!any) {
            sb.append("（无）\n");
        }
        sb.append("\n【用户刚说的话】\n").append(utterance).append("\n");
        sb.append("\n请输出 JSON。");
        return sb.toString();
    }

    /** 解析模型返回的 JSON 对象（允许被 ``` 包裹或前后带解释文字），失败返回 null */
    private com.fasterxml.jackson.databind.JsonNode parseJsonNode(String raw) {
        if (raw == null) {
            return null;
        }
        int a = raw.indexOf('{');
        int b = raw.lastIndexOf('}');
        if (a < 0 || b <= a) {
            return null;
        }
        try {
            return JsonUtil.mapper().readTree(raw.substring(a, b + 1));
        } catch (Exception e) {
            return null;
        }
    }

    /* ================= 「对话式 AI 起草」：识别模板 + 抽字段 + 代拟长文本 ================= */

    /** 对话式起草系统提示词 */
    private static final String AI_PARSE_SYSTEM_PROMPT =
            "你是中国法律文书起草助手。用户用一两句话描述了自己的情况，请你：\n"
          + "1. 从【可用模板】里挑一份最合适的文书模板；\n"
          + "2. 从用户的话里抽取能填进该模板表单的字段；\n"
          + "3. 必要时替用户代拟长文本字段（请求事项 / 仲裁请求、事实与理由 / 事实经过）。\n"
          + "硬约束：\n"
          + "1. 只输出**一个 JSON 对象**，不要任何解释文字、不要用 ``` 代码块包裹：\n"
          + "   {\"templateId\": 模板id数字, \"templateName\": \"模板名\", \"fields\": {\"占位符名\": \"值\"}, \"draft\": {\"占位符名\": \"长文本\"}}\n"
          + "2. fields 与 draft 的键必须是所选模板【模板字段】里列出的占位符名。\n"
          + "3. 严禁编造用户没给的具体信息：姓名、性别、身份证号、联系电话、住址、公司名称、受理机构、具体金额、日期等一律不要猜，留空让系统继续追问。\n"
          + "4. 用户给出「月薪 X 元、欠 N 个月」时，可按 X×N 计算金额填入金额类字段；给出「月薪 X 元、工作 N 年」且为违法辞退时，"
          + "赔偿金按 2N 计算（工作每满一年计 1 个月工资，六个月以上不满一年按一年计，不满六个月计半个月，赔偿金 = 月数×月薪×2），"
          + "并在请求事项中写明具体金额（例：工作 2 年、月薪 8000 元 → 赔偿金 32000 元）；说了「工作 N 年」也可换算为「N 个月」填工作月数。\n"
          + "5. 「请求事项」「事实与理由」可以依据已给出的信息代拟成规范、通顺的表述，但不得添加用户未提供的事实；「标题」可直接用所选模板名。\n"
          + "6. 选模板看用户意图：要「催薪 / 发函 / 催讨工资」选含「催讨 / 催告 / 催薪」的模板；「仲裁 / 被辞退 / 赔偿金」选含「仲裁」的模板；"
          + "「辞职」选含「辞职」的模板；其余按模板名称关键字对应（工伤、加班、二倍工资、社保补缴、竞业限制、解除劳动合同、借条等）。";

    @Override
    public Map<String, Object> aiParse(String text, Long templateId, Map<String, String> known) {
        String utterance = text == null ? "" : text.trim();
        if (utterance.isEmpty() || !AiConfig.isEnabled()) {
            return null;
        }
        if (utterance.length() > 1200) {
            utterance = utterance.substring(0, 1200);
        }
        List<DocTemplate> templates = templateDao.findEnabled();
        if (templates == null || templates.isEmpty()) {
            return null;
        }
        Map<String, String> safeKnown = known == null ? new LinkedHashMap<>() : known;
        try {
            String raw = LlmClient.chat(AI_PARSE_SYSTEM_PROMPT,
                    buildAiParseMessage(utterance, templates, templateId, safeKnown));
            com.fasterxml.jackson.databind.JsonNode node = parseJsonNode(raw);
            if (node == null || !node.isObject()) {
                return null;
            }
            // 选定模板：模型给的 id 优先（必须命中启用模板）；其次按名称匹配；再退到前端当前模板；最后第一个
            DocTemplate chosen = null;
            long mid = node.path("templateId").asLong(0);
            for (DocTemplate t : templates) {
                if (t.getId() != null && t.getId().longValue() == mid) {
                    chosen = t;
                    break;
                }
            }
            String mn = node.path("templateName").asText("");
            if (chosen == null && StringUtil.isNotEmpty(mn)) {
                String mnt = mn.trim();
                for (DocTemplate t : templates) {
                    if (StringUtil.isNotEmpty(t.getName())
                            && (t.getName().contains(mnt) || mnt.contains(t.getName()))) {
                        chosen = t;
                        break;
                    }
                }
            }
            if (chosen == null && templateId != null) {
                for (DocTemplate t : templates) {
                    if (t.getId() != null && t.getId().longValue() == templateId.longValue()) {
                        chosen = t;
                        break;
                    }
                }
            }
            if (chosen == null) {
                chosen = templates.get(0);
            }
            java.util.LinkedHashSet<String> allowed = new java.util.LinkedHashSet<>(
                    parsePlaceholders(chosen.getContentTemplate()));
            Map<String, String> fields = filterAiFields(node.get("fields"), allowed, 2000);
            Map<String, String> draft = filterAiFields(node.get("draft"), allowed, 4000);

            Map<String, Object> out = new LinkedHashMap<>();
            out.put("templateId", chosen.getId());
            out.put("templateName", chosen.getName());
            out.put("templateCode", chosen.getCode());
            out.put("fields", fields);
            out.put("draft", draft);
            return out;
        } catch (Exception e) {
            log.warn("文书 AI 解析失败，前端将降级本地规则: {}", e.getMessage());
            return null;
        }
    }

    /** 过滤模型返回的字段对象：键必须在模板占位符内，值非空并限长 */
    private Map<String, String> filterAiFields(com.fasterxml.jackson.databind.JsonNode arr,
                                               java.util.Set<String> allowed, int cap) {
        Map<String, String> out = new LinkedHashMap<>();
        if (arr == null || !arr.isObject()) {
            return out;
        }
        java.util.Iterator<String> it = arr.fieldNames();
        while (it.hasNext()) {
            String k = it.next();
            if (k == null || !allowed.contains(k)) {
                continue;
            }
            String v = arr.path(k).asText("");
            v = v == null ? "" : v.trim();
            if (v.isEmpty()) {
                continue;
            }
            if (v.length() > cap) {
                v = v.substring(0, cap);
            }
            out.put(k, v);
        }
        return out;
    }

    /** 对话式起草用户消息：当前模板 + 可用模板 + 字段清单 + 已收集字段 + 用户的话 */
    private String buildAiParseMessage(String utterance, List<DocTemplate> templates,
                                       Long currentTemplateId, Map<String, String> known) {
        StringBuilder sb = new StringBuilder();
        sb.append("【当前模板id】").append(currentTemplateId == null ? "无" : String.valueOf(currentTemplateId)).append("\n\n");
        sb.append("【可用模板】\n");
        java.util.LinkedHashSet<String> all = new java.util.LinkedHashSet<>();
        for (DocTemplate t : templates) {
            sb.append("- id=").append(t.getId()).append("：").append(t.getName());
            if (StringUtil.isNotEmpty(t.getCode())) {
                sb.append("（").append(t.getCode()).append("）");
            }
            sb.append("\n");
            all.addAll(parsePlaceholders(t.getContentTemplate()));
        }
        sb.append("\n【模板字段】（占位符名）\n- ").append(String.join("、", all)).append("\n");
        sb.append("\n【此前已收集的字段】\n");
        boolean any = false;
        for (String k : all) {
            String v = lookup(known, k);
            if (StringUtil.isNotEmpty(v)) {
                sb.append("- ").append(k).append("：").append(v).append("\n");
                any = true;
            }
        }
        if (!any) {
            sb.append("（无）\n");
        }
        sb.append("\n【用户说的话】\n").append(utterance).append("\n");
        sb.append("\n请输出 JSON。");
        return sb.toString();
    }

    /** 系统提示词：只要 JSON，且禁止编造具体身份信息 */
    private static final String DOC_SYSTEM_PROMPT =
            "你是中国法律文书起草助手。用户填了一份文书模板，其中若干字段留空了。\n"
          + "硬约束：\n"
          + "1. 只输出**一个 JSON 对象**：键是留空字段名，值是你为该字段写的内容。\n"
          + "   不要输出任何解释文字，不要用 ``` 代码块包裹。\n"
          + "2. 不要改动文书里已有的任何内容，你只负责补空。\n"
          + "3. **不要编造具体人名、公司名、金额、日期** —— 用户没给的，一律用「（待填）」占位。\n"
          + "4. 内容须符合中国大陆法律文书的行文习惯，简体中文，不用 Markdown 符号。";

    private String buildDocUserMessage(String templateName, Map<String, String> params,
                                       java.util.Collection<String> missing) {
        StringBuilder sb = new StringBuilder();
        sb.append("【文书模板】").append(templateName).append("\n\n");
        sb.append("【用户已填写的字段】\n");
        if (params == null || params.isEmpty()) {
            sb.append("（无）\n");
        } else {
            for (Map.Entry<String, String> e : params.entrySet()) {
                if (StringUtil.isNotEmpty(e.getValue())) {
                    sb.append("- ").append(e.getKey()).append("：").append(e.getValue()).append("\n");
                }
            }
        }
        sb.append("\n【需要你补写的字段】\n");
        for (String k : missing) {
            sb.append("- ").append(k).append("\n");
        }
        sb.append("\n请输出 JSON，键为上述字段名。");
        return sb.toString();
    }

    /** 宽松地从一个可能含多余文字的响应里抠出 JSON 对象 */
    private Map<String, String> parseJsonObject(String raw) {
        Map<String, String> out = new LinkedHashMap<>();
        if (raw == null) {
            return out;
        }
        int a = raw.indexOf('{');
        int b = raw.lastIndexOf('}');
        if (a < 0 || b <= a) {
            return out;
        }
        try {
            com.fasterxml.jackson.databind.JsonNode node =
                    new com.fasterxml.jackson.databind.ObjectMapper().readTree(raw.substring(a, b + 1));
            java.util.Iterator<String> it = node.fieldNames();
            while (it.hasNext()) {
                String k = it.next();
                out.put(k, node.path(k).asText(""));
            }
        } catch (Exception ignored) {
            // 解析不了就当没补，调用方会保留原标记
        }
        return out;
    }

    /** 宽松匹配：忽略首尾空白与全半角差异 */
    private String lookup(Map<String, String> params, String key) {
        for (Map.Entry<String, String> e : params.entrySet()) {
            if (e.getKey() != null && e.getKey().trim().equals(key)) {
                return e.getValue();
            }
        }
        return null;
    }

    private void validateTemplate(DocTemplate t) {
        if (StringUtil.isEmpty(t.getCode())) {
            throw new BizException(ResultCode.PARAM_ERROR, "模板编码不能为空");
        }
        if (StringUtil.isEmpty(t.getName())) {
            throw new BizException(ResultCode.PARAM_ERROR, "模板名称不能为空");
        }
        if (StringUtil.isEmpty(t.getContentTemplate())) {
            throw new BizException(ResultCode.PARAM_ERROR, "模板正文不能为空");
        }
    }

    private int clamp(int size) {
        return size < 1 ? 10 : Math.min(size, 100);
    }
}
