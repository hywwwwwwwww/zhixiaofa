package com.zhixiaofa.service.impl;

import com.zhixiaofa.common.PageResult;
import com.zhixiaofa.common.ResultCode;
import com.zhixiaofa.dao.ContractDao;
import com.zhixiaofa.dao.ContractRiskDao;
import com.zhixiaofa.dao.LawArticleDao;
import com.zhixiaofa.dao.impl.ContractDaoImpl;
import com.zhixiaofa.dao.impl.ContractRiskDaoImpl;
import com.zhixiaofa.dao.impl.LawArticleDaoImpl;
import com.zhixiaofa.exception.BizException;
import com.zhixiaofa.model.Contract;
import com.zhixiaofa.model.ContractRisk;
import com.zhixiaofa.model.LawArticle;
import com.zhixiaofa.util.AiConfig;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zhixiaofa.service.ContractService;
import com.zhixiaofa.util.DateUtil;
import com.zhixiaofa.util.JdbcExecutor;
import com.zhixiaofa.util.StringUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 合同审查业务实现。
 *
 * <p>审查引擎是一套<b>规则表</b>驱动的匹配：每条规则包含「风险等级 / 触发正则 /
 * 风险说明 / 修改建议 / 关联法条（法律名称 + 条号）」，命中的条款会生成一条 {@code contract_risk}。
 * 规则表放在类常量里，便于答辩时逐条讲解法条依据。</p>
 *
 * <p><b>两处关键修正（H5）</b>：</p>
 * <ul>
 *   <li><b>条款号不再写死</b>：从命中句所在的「第X条」或「一、」段落标题解析真实序号并归一化为
 *       「第N条」；没有标题的文本才留空。</li>
 *   <li><b>关联法条不再写死自增 ID</b>：规则只存「法律名称 + 条号」稳定键，扫描时按
 *       {@code law_name + article_no} 查库解析出 law_id（并缓存）；旧实现把 ID 写死且多处挂错
 *       （违约金→第二十条、发薪→第四十七条、罚款→第九条…）。</li>
 * </ul>
 *
 * @author 职小法小组
 * @version 1.0
 */
public class ContractServiceImpl implements ContractService {

    private static final Logger log = LoggerFactory.getLogger(ContractServiceImpl.class);

    private final ContractDao contractDao;
    private final ContractRiskDao riskDao;
    /** 用于按「法律名称 + 条号」解析关联法条 ID；仅做规则扫描的单测可为 null */
    private final LawArticleDao lawDao;
    /** 稳定键 → law_article.id 的进程内缓存，避免每次审查重复查库 */
    private final Map<String, Long> lawIdCache = new ConcurrentHashMap<>();

    /* ---------------- 构造器注入（便于单元测试注入 Mock DAO） ---------------- */

    /** 生产环境使用：装配各 Dao 的 JDBC 实现 */
    public ContractServiceImpl() {
        this(new ContractDaoImpl(), new ContractRiskDaoImpl(), new LawArticleDaoImpl());
    }

    /**
     * 测试 / 依赖注入使用：由外部传入 Dao 实现，便于用 Mockito 打桩（不查法条库，lawId 为 null）。
     *
     * @param contractDao contractDao
     * @param riskDao riskDao
     */
    public ContractServiceImpl(ContractDao contractDao, ContractRiskDao riskDao) {
        this(contractDao, riskDao, null);
    }

    /**
     * 测试 / 依赖注入使用：额外传入法条 Dao，用于验证「法律名 + 条号」→ lawId 的稳定解析。
     *
     * @param contractDao contractDao
     * @param riskDao riskDao
     * @param lawDao 法条 Dao，可为 null
     */
    public ContractServiceImpl(ContractDao contractDao, ContractRiskDao riskDao, LawArticleDao lawDao) {
        this.contractDao = contractDao;
        this.riskDao = riskDao;
        this.lawDao = lawDao;
    }

    /* ---------------- 规则表：正则触发 + 稳定法条键 ---------------- */

    private static final String LABOR_CONTRACT_LAW = "中华人民共和国劳动合同法";
    private static final String LABOR_LAW = "中华人民共和国劳动法";
    private static final String SOCIAL_INSURANCE_LAW = "中华人民共和国社会保险法";

    /** 合同类型（与前端下拉一致） */
    private static final String T_LABOR = "劳动合同";
    private static final String T_INTERN = "实习协议";
    private static final String T_NONCOMPETE = "竞业协议";
    private static final String T_OTHER = "其他";

    /** 单条规则：风险等级、触发正则、说明、建议、关联法条（法律全称 + 条号）、适用合同类型 */
    private static final class Rule {
        final String level;
        final Pattern pattern;
        final String desc;
        final String suggestion;
        final String lawName;
        final String articleNo;
        /** 适用合同类型；不传表示四种类型通用 */
        final java.util.Set<String> types;
        /** 否定语境检查定位用的关键词（仅以 .*关键词 结尾、m.start() 恒为 0 的规则需要显式指定） */
        String anchor;

        Rule withAnchor(String anchor) {
            this.anchor = anchor;
            return this;
        }

        Rule(String level, String regex, String desc, String suggestion, String lawName, String articleNo,
             String... appliesTo) {
            this.level = level;
            this.pattern = Pattern.compile(regex);
            this.desc = desc;
            this.suggestion = suggestion;
            this.lawName = lawName;
            this.articleNo = articleNo;
            this.types = appliesTo == null || appliesTo.length == 0
                    ? java.util.Collections.emptySet()
                    : new java.util.HashSet<>(java.util.Arrays.asList(appliesTo));
        }

        boolean appliesTo(String contractType) {
            return types.isEmpty() || types.contains(contractType);
        }
    }

    /**
     * 风险规则表（在去空白后的段落文本上匹配）。
     *
     * <p>相比旧版的裸关键词包含判断，这里补了语境排除：</p>
     * <ul>
     *   <li>违约金：排除「服务期 / 专项培训 / 竞业」三种法定可约定违约金情形；</li>
     *   <li>加班：已写明「加班费 / 调休 / 150%…」的条款不再命中泛化的「未约定加班费」规则；</li>
     *   <li>社保：同时覆盖「放弃」「转正后才缴」「补贴折现」等写法；</li>
     *   <li>竞业限制：同时覆盖「竞业限制…不支付经济补偿」与「离职后不得从事…无需支付补偿」两种表述；</li>
     *   <li>试用期时长/试用期工资比例需要数值比较，由 scan 内的专项检查处理。</li>
     * </ul>
     */
    private static final Rule[] RULES = {
            new Rule("高",
                    "(放弃|不缴|不缴纳|不予缴纳|不予办理|不办理|不购买)[^。；;]{0,15}(社保|社会保险|五险|公积金)"
                            // 后一段用「不跨否定词」的 tempered 匹配：避免把「不得要求乙方放弃社会保险」当成放弃社保条款
                            + "|(社保|社会保险|五险|公积金)(?:(?!不得|禁止|严禁|不应|无需|不必)[^。；;]){0,15}(放弃|折现|补贴|不缴)"
                            + "|(转正后|转正之后|试用期满后?)[^。；;]{0,15}(缴纳|办理|购买|参保|社保|五险|公积金)",
                    "约定劳动者放弃社保或转正后才缴社保，违反社会保险的强制性规定，该条款无效；用人单位应自用工之日起为劳动者办理社保登记并依法缴费。",
                    "删除“转正后缴纳/放弃社保”等表述，改为：甲方自用工之日起 30 日内依法为乙方办理社会保险登记并按时足额缴纳。",
                    SOCIAL_INSURANCE_LAW, "第五十八条", T_LABOR, T_OTHER),
            new Rule("高",
                    "(竞业|离职后[^。；;]{0,20}不得从事|不得从事[^。；;]{0,15}同)[^。；;]{0,80}"
                            + "(不支付|无需支付|不予支付|不另行支付|不给予|未约定|没有)[^，。；;]{0,12}(经济补偿|补偿)",
                    "竞业限制只约束劳动者而不支付经济补偿：劳动者履行竞业限制义务的，用人单位应按月支付经济补偿；未约定的，劳动者可依法主张。",
                    "约定竞业限制期限不超过 2 年，并按月支付不低于劳动者离职前十二个月平均工资 30% 的经济补偿。",
                    LABOR_CONTRACT_LAW, "第二十三条", T_LABOR, T_NONCOMPETE, T_OTHER),
            new Rule("高",
                    "^(?!.*(服务期|专项培训|培训费|培训费用|竞业)).*违约金",
                    "除服务期（专项培训）与竞业限制两种法定情形外，用人单位不得与劳动者约定由劳动者承担违约金，该条款无效。",
                    "删除该违约金条款；如确有专项培训费用，可另行签订服务期协议并保留培训费用凭证。",
                    LABOR_CONTRACT_LAW, "第二十五条", T_LABOR, T_OTHER).withAnchor("违约金"),
            new Rule("高",
                    "(单方|单方面|任意|随时)[^。；;]{0,12}(调岗|调薪|调整岗位|调整工作岗位|变更岗位|降薪|降低工资)"
                            + "|(甲方|公司|用人单位)[^。；;]{0,8}(有权|可以|可)[^。；;]{0,10}(调岗|调整岗位|调薪|降薪)",
                    "单方调岗降薪排除了劳动者的协商权，属于加重劳动者义务的无效条款。",
                    "改为“经双方协商一致可变更工作岗位与工作地点”，并约定书面确认方式。",
                    LABOR_CONTRACT_LAW, "第三十五条", T_LABOR, T_OTHER),
            new Rule("中",
                    "加班[^。；;]{0,40}(不另行支付|不支付|不付|无需支付|不予支付|不给|不计算)[^，。；;]{0,10}(加班费|加班工资)"
                            + "|(调休|补休)[^。；;]{0,12}(代替|替代|冲抵|不支付|不另行支付|无需支付)[^，。；;]{0,10}(加班费|加班工资)?"
                            + "|(加班费|加班工资)[^。；;]{0,15}(包干|已包含|包含在|按固定|定额)",
                    "约定以调休替代全部加班费或实行“加班费包干”，可能低于法定标准：工作日延时加班按 150%、休息日不能安排补休的按 200%、法定节假日加班按 300% 支付。",
                    "改为按实际加班时长依法结算：工作日延时 150%、休息日不能补休 200%、法定节假日 300%；调休仅适用于休息日加班。",
                    LABOR_LAW, "第四十四条", T_LABOR, T_OTHER),
            new Rule("中",
                    "^(?!.*(加班费|加班工资|150%|200%|300%|调休|补休|审批)).*加班",
                    "合同仅提到加班，未明确加班审批程序与加班费计算方式，后续易产生争议。",
                    "补充“加班需经书面审批，按法定标准支付加班费”条款。",
                    LABOR_LAW, "第四十四条", T_LABOR, T_OTHER).withAnchor("加班"),
            new Rule("中",
                    "罚款|克扣工资|以罚代管",
                    "用人单位对劳动者没有罚款权，扣减工资需有法律依据；因劳动者原因造成经济损失的扣除也有比例限制。",
                    "删除罚款条款，改为绩效考核与依法索赔（每月扣除不得超过当月工资的 20%，且剩余部分不低于当地最低工资标准）。",
                    LABOR_LAW, "第五十条", T_LABOR, T_OTHER),
            new Rule("中",
                    "次月(?:30|31|三十|三十一)日|(?:每月|次月)(?:30|31|三十|三十一)日[^。；;]{0,8}(?:发放|支付)",
                    "工资发放时间过晚（次月 30 日以后），容易被认定为无故拖欠劳动报酬。",
                    "调整为次月 15 日前发放，并明确遇节假日的提前发放规则。",
                    LABOR_LAW, "第五十条", T_LABOR, T_OTHER),
            new Rule("中",
                    "(随时|任意)[^。；;]{0,8}(解除|辞退|开除)"
                            + "|(甲方|公司|用人单位)[^。；;]{0,8}(可以|有权|可)[^。；;]{0,6}(随时|任意)[^。；;]{0,6}(解除|辞退)",
                    "赋予用人单位任意解除权，缩小了劳动者的权利，该约定不能对抗法定解除条件。",
                    "解除条件应限定为《劳动合同法》第三十九条、第四十条、第四十一条列明的情形，并依法支付经济补偿。",
                    LABOR_CONTRACT_LAW, "第三十九条", T_LABOR, T_OTHER),
            new Rule("低",
                    "规章制度",
                    "仅引用“依法制定的规章制度”，未将制度作为附件或送达劳动者，举证明晰度不足。",
                    "将员工手册等规章制度作为合同附件，并要求劳动者签署确认。",
                    LABOR_CONTRACT_LAW, "第四条", T_LABOR, T_OTHER),
            new Rule("低",
                    "^(?!.*竞业).*保密",
                    "保密条款未约定保密范围、期限与违约责任，履行标准不明确。",
                    "明确保密信息范围、保密期限、涉密人员范围与违约责任。",
                    LABOR_CONTRACT_LAW, "第二十三条", T_LABOR, T_NONCOMPETE, T_OTHER),
            /* ---------- 竞业协议 / 含竞业条款的劳动合同 ---------- */
            new Rule("高",
                    "(竞业限制|竞业|离职后)[^。；;]{0,20}?(?:超过|长达|为期|期限为|期限|：|:)?\\s*(?:[3-9]|1[0-9]|十[一二三四五六七八九]?|[三四五六七八九])\\s*年",
                    "竞业限制期限超过法定的 2 年上限，超过部分无效。",
                    "将竞业限制期限调整为不超过 2 年（自劳动合同解除或终止之日起算）。",
                    LABOR_CONTRACT_LAW, "第二十四条", T_LABOR, T_NONCOMPETE, T_OTHER),
            new Rule("中",
                    "(全体员工|所有员工|全体职工|所有职工|全员|一律适用)[^。；;]{0,20}竞业"
                            + "|竞业[^。；;]{0,30}(全体员工|所有员工|全体职工|所有职工|全员|一律)",
                    "竞业限制人员仅限于高级管理人员、高级技术人员和其他负有保密义务的人员，约定“全体员工”均适用超出法定范围。",
                    "将适用人员限定为高级管理人员、高级技术人员和其他负有保密义务的人员，并逐人签订竞业限制协议。",
                    LABOR_CONTRACT_LAW, "第二十四条", T_LABOR, T_NONCOMPETE, T_OTHER),
            /* ---------- 实习协议专属规则 ---------- */
            new Rule("高",
                    "(不支付|无|没有|不予支付|不发放|无需支付)[^。；;]{0,10}(实习)?(报酬|补助|补贴|工资|津贴)"
                            + "|(免费|无偿)实习",
                    "实习协议未约定或约定不支付实习报酬：顶岗实习原则上应按约定支付报酬，且不低于同岗位试用期工资标准的 80%，"
                            + "“无偿实习”易被认定为变相使用廉价劳动力。",
                    "明确实习报酬标准、计算方式与发放时间；顶岗实习报酬原则上不低于同岗位试用期工资标准的 80%，并购买实习责任保险。",
                    "", "", T_INTERN),
            new Rule("高",
                    "押金|保证金|(培训费|服装费|体检费|装备费)[^。；;]{0,8}(收取|缴纳|自理|由乙方承担)"
                            + "|(缴纳|收取|支付|交纳|扣留)[^。；;]{0,8}(押金|保证金|培训费|服装费|体检费|装备费|证件)"
                            + "|扣押[^。；;]{0,6}(证件|身份证|学生证)",
                    "以押金、培训费、服装费等名义向实习生收费或扣押证件缺乏法律依据，收取的费用应退还，相关条款应删除。",
                    "删除收费与扣押证件条款；实习期间不得向学生收取押金、培训费或扣押身份证、学生证等证件。",
                    "", "", T_INTERN),
            new Rule("高",
                    "(工伤|受伤|意外|人身损害|安全事故)[^。；;]{0,20}(自负|自行承担|概不负责|与[^。；;]{0,8}无关|不承担|免责|自行负责)"
                            + "|(安全|事故)[^。；;]{0,15}(自负|概不负责|自行承担)",
                    "约定实习期间发生工伤或意外由实习生自行承担、单位不承担责任，属于排除单位法定义务的免责条款，应属无效。",
                    "删除免责条款；为实习生投保实习责任保险或人身意外险，并明确安全事故的报告、处理与赔偿责任。",
                    "", "", T_INTERN),
            new Rule("中",
                    "(必须|强制|无条件)[^。；;]{0,10}(加班|超时工作|延长工作时间)"
                            + "|(加班|超时工作)[^。；;]{0,15}(不得拒绝|必须服从|无条件服从)|(要求|安排)[^。；;]{0,6}(实习生)?[^。；;]{0,6}(加班|夜班)",
                    "实习协议不得约定强制加班或安排夜班：原则上不得安排学生加班和夜班，应保障实习学生的休息权利。",
                    "删除强制加班条款，明确每日实习时间与休息安排，不安排加班和夜班。",
                    "", "", T_INTERN),
    };

    /** 合同类型归一化：前端下拉四种类型；未知值归「其他」，空值默认「劳动合同」 */
    static String normalizeContractType(String contractType) {
        if (StringUtil.isEmpty(contractType)) {
            return T_LABOR;
        }
        String t = contractType.trim();
        if (t.contains("实习")) {
            return T_INTERN;
        }
        if (t.contains("竞业")) {
            return T_NONCOMPETE;
        }
        if (t.contains("劳动")) {
            return T_LABOR;
        }
        return T_OTHER;
    }

    /** 命中前的否定语境：「不得/禁止/严禁/不应/不允许/杜绝/避免」出现在句内且紧邻命中之前（≤16 字）时，视为合规表述不报风险 */
    private static final Pattern NEGATION_BEFORE = Pattern.compile("(?:不得|禁止|严禁|不应|不许|不允许|杜绝|避免|无需|不必|不用)[^。；;]{0,12}$");

    /**
     * 判断命中关键词前（同一句、≤12 字）是否紧邻否定词（如「不得要求乙方放弃社保」「不得安排加班」）。
     * 只看关键词之前、不看之后：避免把「离职后不得从事同类业务，公司不支付经济补偿」里的
     * 前一个「不得」误当成对「不支付经济补偿」的否定。
     *
     * @param text         段落文本（去空白）
     * @param keywordStart 风险关键词在段落中的起始下标
     */
    private static boolean isNegated(String text, int keywordStart) {
        int from = Math.max(0, keywordStart - 28);
        return NEGATION_BEFORE.matcher(text.substring(from, keywordStart)).find();
    }

    /** 段落标题：「第X条」或「一、」（须位于行首或句末标点之后，避免把正文里的法条引用当标题） */
    private static final Pattern CLAUSE_HEADER = Pattern.compile(
            "(?:^|[\\n。；;])\\s*(第[0-9一二三四五六七八九十百零〇]+条|[一二三四五六七八九十]+、)");
    /** 试用期时长：「试用期(为)6个月」「试用期为六个月」 */
    private static final Pattern PROBATION_RE = Pattern.compile(
            "试用期(?:为|是|约定为|：|:)?([0-9一二两三四五六七八九十]+)个?月");
    /** 试用期工资比例：「试用期工资按80%」 */
    private static final Pattern PROBATION_WAGE_RE = Pattern.compile(
            "试用期[^。；;]{0,20}?工资[^0-9]{0,10}([0-9]{1,3})%");

    @Override
    public Contract review(Long userId, String fileName, String contractType,
                           String partyA, String partyB, String signDate, String content) {
        if (StringUtil.isEmpty(fileName)) {
            throw new BizException(ResultCode.PARAM_ERROR, "合同文件名不能为空");
        }
        if (StringUtil.isEmpty(content)) {
            throw new BizException(ResultCode.PARAM_ERROR, "合同正文不能为空");
        }
        // 长度与 DB 列宽 / TEXT 容量对齐（TEXT 上限 65535 字节，15000 个字符按 UTF-8 最多 4 字节/字符也安全）
        if (fileName.trim().length() > 200) {
            throw new BizException(ResultCode.PARAM_ERROR, "合同文件名最多 200 个字符");
        }
        String typeInput = StringUtil.defaultIfEmpty(contractType, "劳动合同");
        if (typeInput.length() > 30) {
            throw new BizException(ResultCode.PARAM_ERROR, "合同类型最多 30 个字符");
        }
        if (partyA != null && partyA.trim().length() > 100) {
            throw new BizException(ResultCode.PARAM_ERROR, "甲方名称最多 100 个字符");
        }
        if (partyB != null && partyB.trim().length() > 100) {
            throw new BizException(ResultCode.PARAM_ERROR, "乙方名称最多 100 个字符");
        }
        if (content.length() > 15000) {
            throw new BizException(ResultCode.PARAM_ERROR, "合同正文最多 15000 字，请精简或分段上传审查");
        }
        if (!looksLikeContract(content)) {
            throw new BizException(ResultCode.PARAM_ERROR,
                    "上传的内容不是合同文本（未找到「甲方/乙方」「劳动合同/协议」等要素），请确认文件后重新上传");
        }
        // ① 规则扫描：决定「有没有风险 / 什么等级 / 哪一条 / 关联哪条法律」——
        //    这一步是**可解释、可复现**的，不交给模型。
        // ② 模型富化：只重写每条风险的「说明」与「建议」，且必须结合合同的**实际条款原文**。
        //    scan 本身保持纯粹（单测直接依赖它的规则文本），AI 是外面包的一层。
        List<ContractRisk> risks = enrichByAi(scan(content, typeInput));

        // 事务：合同主表 + 风险点子表一起提交
        return JdbcExecutor.inTransaction(conn -> {
            LocalDateTime now = DateUtil.now();
            Contract c = new Contract();
            c.setUserId(userId);
            c.setFileName(fileName.trim());
            c.setContractType(typeInput);
            c.setPartyA(StringUtil.trim(partyA));
            c.setPartyB(StringUtil.trim(partyB));
            c.setSignDate(DateUtil.parseDate(signDate));
            c.setContent(content);
            c.setRiskLevel(overallLevel(risks));
            c.setRiskCount(risks.size());
            c.setStatus(1);
            c.setCreatedAt(now);
            c.setUpdatedAt(now);

            long id = JdbcExecutor.insertAndReturnKey(conn,
                    "INSERT INTO contract (user_id, file_name, contract_type, party_a, party_b, sign_date,"
                            + " content, risk_level, risk_count, status, created_at, updated_at)"
                            + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 1, ?, ?)",
                    c.getUserId(), c.getFileName(), c.getContractType(), c.getPartyA(), c.getPartyB(),
                    c.getSignDate(), c.getContent(), c.getRiskLevel(), c.getRiskCount(), now, now);
            c.setId(id);

            for (ContractRisk r : risks) {
                r.setContractId(id);
                riskDao.insertRisk(conn, r);
            }
            c.setRisks(risks);
            log.info("合同审查完成: id={}, 风险点 {} 条, 总体等级 {}", id, risks.size(), c.getRiskLevel());
            return c;
        });
    }

    @Override
    public PageResult<Contract> myPage(Long userId, int pageNum, int pageSize) {
        pageNum = Math.max(1, pageNum);
        pageSize = clamp(pageSize);
        long total = contractDao.countByUserId(userId);
        if (total == 0) {
            return PageResult.empty(pageNum, pageSize);
        }
        return PageResult.of(contractDao.findByUserId(userId, (pageNum - 1) * pageSize, pageSize),
                total, pageNum, pageSize);
    }

    @Override
    public PageResult<Contract> page(String keyword, String riskLevel, Integer status, int pageNum, int pageSize) {
        return page(keyword, riskLevel, status, pageNum, pageSize, null, null);
    }

    @Override
    public PageResult<Contract> page(String keyword, String riskLevel, Integer status, int pageNum, int pageSize,
                                     String sortName, String sortOrder) {
        pageNum = Math.max(1, pageNum);
        pageSize = clamp(pageSize);
        long total = contractDao.countByCondition(keyword, riskLevel, status);
        if (total == 0) {
            return PageResult.empty(pageNum, pageSize);
        }
        return PageResult.of(contractDao.findByCondition(keyword, riskLevel, status,
                (pageNum - 1) * pageSize, pageSize, sortName, sortOrder), total, pageNum, pageSize);
    }

    @Override
    public Contract detail(Long id, Long operatorId, boolean admin) {
        Contract c = contractDao.findById(id);
        if (c == null) {
            throw new BizException(ResultCode.DATA_NOT_FOUND, "合同不存在");
        }
        if (!admin && !c.getUserId().equals(operatorId)) {
            throw new BizException(ResultCode.FORBIDDEN, "无权查看他人的合同");
        }
        c.setRisks(riskDao.findByContractId(id));
        return c;
    }

    @Override
    public void delete(Long id, Long operatorId, boolean admin) {
        detail(id, operatorId, admin);
        // contract_risk 配置了 ON DELETE CASCADE，随合同一并清理
        contractDao.deleteById(id);
        log.info("删除合同: id={}, operator={}", id, operatorId);
    }

    @Override
    public List<Map<String, Object>> riskLevelStats() {
        return riskDao.countGroupByLevel();
    }

    @Override
    public List<Map<String, Object>> typeStats() {
        return contractDao.countGroupByType();
    }

    @Override
    public List<Map<String, Object>> dailyStats(int days) {
        return contractDao.countByDay(days);
    }

    @Override
    public List<ContractRisk> risks(Long contractId) {
        return riskDao.findByContractId(contractId);
    }

    // ------------------------------------------------------------------ 审查引擎

    /**
     * 粗略判断正文是否像一份合同/协议（包级可见便于单测）。
     *
     * <p>审查用的是关键词规则，随便上传一份无关文档（如格式要求、课程作业）时一条规则都不会命中，
     * 若直接放行就会得到「0 个风险点 / 总体等级低」——看起来像「条款正确」。
     * 因此入口先做最低限度的文本类型校验：正文须同时出现「合同/协议」字样与「甲方/乙方/用人单位/劳动者」等主体词。</p>
     */
    static boolean looksLikeContract(String content) {
        if (content == null) {
            return false;
        }
        String t = content.replaceAll("\\s+", "");
        if (t.length() < 40) {
            return false;
        }
        boolean hasKind = t.contains("合同") || t.contains("协议");
        boolean hasParty = t.contains("甲方") || t.contains("乙方") || t.contains("用人单位")
                || t.contains("劳动者") || t.contains("雇员") || t.contains("雇主");
        return hasKind && hasParty;
    }

    /** 逐条规则扫描正文（默认按劳动合同规则；单测直接调用） */
    List<ContractRisk> scan(String content) {
        return scan(content, T_LABOR);
    }

    /**
     * 按合同类型扫描正文，命中即生成风险点（条款号取自命中段落标题；法条 ID 按稳定键解析）。
     *
     * <p>类型化：劳动合同走通用劳动规则，实习协议走实习专属规则（不套用劳动合同法条款），
     * 竞业协议走竞业相关规则；否定语境（「不得要求放弃社保」「不得安排加班」）不误报。</p>
     */
    List<ContractRisk> scan(String content, String contractType) {
        String type = normalizeContractType(contractType);
        List<ContractRisk> list = new ArrayList<>();
        LocalDateTime now = DateUtil.now();
        List<Segment> segments = splitSegments(content);

        for (Rule rule : RULES) {
            if (!rule.appliesTo(type)) {
                continue;
            }
            for (Segment seg : segments) {
                Matcher m = rule.pattern.matcher(seg.text);
                if (!m.find()) {
                    continue;
                }
                int negPos = m.start();
                if (rule.anchor != null) {
                    int ai = seg.text.indexOf(rule.anchor);
                    if (ai >= 0) {
                        negPos = ai;
                    }
                }
                if (isNegated(seg.text, negPos)) {
                    continue; // 否定语境下的合规表述（「不得要求放弃社保」「不得安排加班」）不报风险
                }
                ContractRisk r = new ContractRisk();
                r.setRiskLevel(rule.level);
                r.setClauseNo(seg.clauseNo);
                r.setClauseContent(snippet(seg.text, m.start(), m.end()));
                r.setRiskDesc(rule.desc);
                r.setSuggestion(rule.suggestion);
                linkLaw(r, rule.lawName, rule.articleNo);
                r.setCreatedAt(now);
                list.add(r);
                break; // 同一规则只报一次（同一合同多处相同问题不重复刷屏）
            }
        }

        // 需要数值比较的两类专项检查（仅劳动关系/其他合同适用；实习协议、竞业协议不套用试用期规定）
        if (T_LABOR.equals(type) || T_OTHER.equals(type)) {
            String fullCompact = compact(content);
            addProbationLengthRisk(list, segments, fullCompact, now);
            addProbationWageRisk(list, segments, now);
        }
        return list;
    }

    /** 正文段落：clauseNo 为归一化后的真实条款号（如「第4条」），text 为去空白后的段落文本 */
    private static final class Segment {
        final String clauseNo;
        final String text;

        Segment(String clauseNo, String text) {
            this.clauseNo = clauseNo;
            this.text = text;
        }
    }

    /** 按「第X条 / 一、」标题把正文切成段落；没有任何标题时整篇作为一段（条款号留空） */
    private List<Segment> splitSegments(String content) {
        List<Segment> list = new ArrayList<>();
        if (content == null) {
            return list;
        }
        String src = content.replace("\r", "");
        Matcher m = CLAUSE_HEADER.matcher(src);
        List<int[]> starts = new ArrayList<>();
        List<String> headers = new ArrayList<>();
        while (m.find()) {
            starts.add(new int[]{m.start(1)});
            headers.add(m.group(1));
        }
        if (starts.isEmpty()) {
            String body = compact(src);
            if (!body.isEmpty()) {
                list.add(new Segment(null, body));
            }
            return list;
        }
        for (int i = 0; i < starts.size(); i++) {
            int st = starts.get(i)[0];
            int ed = (i + 1 < starts.size()) ? starts.get(i + 1)[0] : src.length();
            list.add(new Segment(normalizeClauseNo(headers.get(i)), compact(src.substring(st, ed))));
        }
        return list;
    }

    /** 归一化条款号：「第四条」「四、」→「第4条」；无法解析返回 null */
    private static String normalizeClauseNo(String header) {
        String h = header.replace("、", "");
        if (h.startsWith("第")) {
            h = h.substring(1);
        }
        if (h.endsWith("条")) {
            h = h.substring(0, h.length() - 1);
        }
        int n = parseCnNumber(h);
        return n > 0 ? "第" + n + "条" : null;
    }

    /** 解析中文数字（支持 0~999：如「十九」「二十五」「一百零二」）或阿拉伯数字；失败返回 -1 */
    static int parseCnNumber(String text) {
        if (StringUtil.isEmpty(text)) {
            return -1;
        }
        String t = text.trim();
        if (t.matches("\\d+")) {
            try {
                return Integer.parseInt(t);
            } catch (NumberFormatException e) {
                return -1;
            }
        }
        int total = 0;
        int current = 0;
        boolean any = false;
        for (int i = 0; i < t.length(); i++) {
            char ch = t.charAt(i);
            int d = "零一二三四五六七八九".indexOf(ch);
            if (ch == '两') {
                d = 2;
            }
            if (d >= 0) {
                current = d;
                any = true;
            } else if (ch == '十') {
                if (current == 0) {
                    current = 1;
                }
                total += current * 10;
                current = 0;
                any = true;
            } else if (ch == '百') {
                if (current == 0) {
                    current = 1;
                }
                total += current * 100;
                current = 0;
                any = true;
            } else {
                return -1;
            }
        }
        return any ? total + current : -1;
    }

    /** 试用期时长专项检查：1 年内最长 1 个月、1~3 年最长 2 个月、3 年以上或无固定期限最长 6 个月 */
    private void addProbationLengthRisk(List<ContractRisk> list, List<Segment> segments,
                                        String fullCompact, LocalDateTime now) {
        for (Segment seg : segments) {
            Matcher m = PROBATION_RE.matcher(seg.text);
            if (!m.find()) {
                continue;
            }
            int months = parseCnNumber(m.group(1));
            if (months <= 0) {
                continue;
            }
            int termMonths = parseTermMonths(fullCompact);
            int allowed = termMonths < 0 ? -1 : allowedProbationMonths(termMonths);
            ContractRisk r = new ContractRisk();
            r.setClauseNo(seg.clauseNo);
            r.setClauseContent(snippet(seg.text, m.start(), m.end()));
            linkLaw(r, LABOR_CONTRACT_LAW, "第十九条");
            r.setCreatedAt(now);
            if (allowed < 0) {
                r.setRiskLevel("中");
                r.setRiskDesc("约定试用期 " + months + " 个月，但合同未写明劳动合同期限，无法核对法定上限"
                        + "（1 年以上不满 3 年最长 2 个月，3 年以上或无固定期限最长 6 个月）。");
                r.setSuggestion("补充明确的劳动合同期限，并按期限核对试用期上限：3 个月以上不满 1 年最长 1 个月；"
                        + "1 年以上不满 3 年最长 2 个月；3 年以上或无固定期限最长 6 个月。");
            } else if (months > allowed) {
                r.setRiskLevel("高");
                r.setRiskDesc("合同期限约 " + termText(termMonths) + "，约定试用期 " + months
                        + " 个月，超过法定上限 " + allowed + " 个月（《劳动合同法》第十九条）；"
                        + "违法约定的试用期已经履行的，用人单位还需按转正后工资标准支付赔偿金。");
                r.setSuggestion("按合同期限调整试用期：3 个月以上不满 1 年最长 1 个月；1 年以上不满 3 年最长 2 个月；"
                        + "3 年以上或无固定期限最长 6 个月。本合同的试用期应不超过 " + allowed + " 个月。");
            } else {
                continue; // 未超上限，不产生风险点
            }
            list.add(r);
            return; // 试用期期限只报一处
        }
    }

    /** 试用期工资比例检查：低于 80% 为高风险；80%~99% 为低风险提示（触及下限） */
    private void addProbationWageRisk(List<ContractRisk> list, List<Segment> segments, LocalDateTime now) {
        for (Segment seg : segments) {
            Matcher m = PROBATION_WAGE_RE.matcher(seg.text);
            if (!m.find()) {
                continue;
            }
            int pct = Integer.parseInt(m.group(1));
            if (pct >= 100) {
                continue;
            }
            ContractRisk r = new ContractRisk();
            r.setClauseNo(seg.clauseNo);
            r.setClauseContent(snippet(seg.text, m.start(), m.end()));
            linkLaw(r, LABOR_CONTRACT_LAW, "第二十条");
            r.setCreatedAt(now);
            if (pct < 80) {
                r.setRiskLevel("高");
                r.setRiskDesc("试用期工资仅约定为约定工资的 " + pct + "%，低于法定 80% 下限"
                        + "（且不得低于本单位相同岗位最低档工资或当地最低工资标准），该约定无效。");
                r.setSuggestion("将试用期工资提高到不低于约定工资的 80%，并确保不低于当地最低工资标准。");
            } else {
                r.setRiskLevel("低");
                r.setRiskDesc("试用期工资按约定工资的 " + pct + "% 发放，已触及法定下限 80%；"
                        + "还须同时不低于本单位相同岗位最低档工资或当地最低工资标准。");
                r.setSuggestion("核对当地最低工资标准与本岗位最低档工资；条件允许时可提高至 100%，减少争议。");
            }
            list.add(r);
            return; // 只报第一处
        }
    }

    /** 从全文解析合同期限（月）：日期区间优先，其次「期限N年」；0 表示无固定期限；-1 表示未写明 */
    int parseTermMonths(String fullCompact) {
        if (StringUtil.isEmpty(fullCompact)) {
            return -1;
        }
        if (fullCompact.contains("无固定期限")) {
            return 0;
        }
        Matcher dm = Pattern.compile("自(\\d{4})年(\\d{1,2})月(\\d{1,2})日起至(\\d{4})年(\\d{1,2})月(\\d{1,2})日止")
                .matcher(fullCompact);
        if (dm.find()) {
            try {
                LocalDate s = LocalDate.of(Integer.parseInt(dm.group(1)),
                        Integer.parseInt(dm.group(2)), Integer.parseInt(dm.group(3)));
                LocalDate e = LocalDate.of(Integer.parseInt(dm.group(4)),
                        Integer.parseInt(dm.group(5)), Integer.parseInt(dm.group(6)));
                long months = ChronoUnit.MONTHS.between(s, e);
                if (s.plusMonths(months).isBefore(e)) {
                    months++;
                }
                return months > 0 ? (int) months : -1;
            } catch (Exception ignore) {
                // 日期非法时走下面的文字解析
            }
        }
        Matcher ym = Pattern.compile("(?:合同期限|固定期限|期限)[^，。；;]{0,10}?([0-9一二两三四五六七八九十]+)年")
                .matcher(fullCompact);
        if (ym.find()) {
            int years = parseCnNumber(ym.group(1));
            return years > 0 ? years * 12 : -1;
        }
        return -1;
    }

    /** 合同期限（月）→ 法定试用期上限（月）；0 表示无固定期限 */
    static int allowedProbationMonths(int termMonths) {
        if (termMonths == 0 || termMonths >= 36) {
            return 6;
        }
        if (termMonths >= 12) {
            return 2;
        }
        if (termMonths >= 3) {
            return 1;
        }
        return 0;
    }

    private static String termText(int termMonths) {
        if (termMonths == 0) {
            return "无固定期限";
        }
        if (termMonths % 12 == 0) {
            return (termMonths / 12) + " 年";
        }
        return termMonths + " 个月";
    }

    /**
     * 给风险点挂上关联法条：落库用 lawId，同时回填 transient 的 lawName / lawArticleNo，
     * 让「刚审查完、直接展示接口返回值」的前端也能看到「关联法规：《…》第X条」，
     * 不必再发一次详情请求。
     */
    private void linkLaw(ContractRisk r, String lawName, String articleNo) {
        Long lawId = resolveLawId(lawName, articleNo);
        r.setLawId(lawId);
        if (lawId != null) {
            r.setLawName(lawName);
            r.setLawArticleNo(articleNo);
        }
    }

    /** 稳定键（法律全称 + 条号）→ law_article.id；查不到或未注入 Dao 时返回 null（不阻断审查） */
    private Long resolveLawId(String lawName, String articleNo) {
        if (StringUtil.isEmpty(lawName) || StringUtil.isEmpty(articleNo) || lawDao == null) {
            return null;
        }
        String key = lawName + "#" + articleNo;
        Long cached = lawIdCache.get(key);
        if (cached != null) {
            return cached;
        }
        try {
            LawArticle a = lawDao.findByLawNameAndNo(lawName, articleNo);
            if (a != null && a.getId() != null) {
                lawIdCache.put(key, a.getId());
                return a.getId();
            }
            log.warn("未找到关联法条: {} {}", lawName, articleNo);
        } catch (Exception e) {
            log.warn("解析关联法条失败 {} {}: {}", lawName, articleNo, e.getMessage());
        }
        return null;
    }

    private static String compact(String s) {
        return s == null ? "" : s.replaceAll("\\s+", "");
    }

    /** 取命中片段附近的一段原文作为「问题条款」，便于前端定位 */
    private String snippet(String text, int start, int end) {
        int s = Math.max(0, start - 12);
        int e = Math.min(text.length(), end + 45);
        return "..." + text.substring(s, e) + "...";
    }

    // ------------------------------------------------------------------ 模型富化

    /**
     * 让模型把每条风险的「说明 / 建议」改写成**针对这份合同实际条款**的话。
     *
     * <h4>为什么现在的规则话术不够</h4>
     * <p>规则表里的 {@code riskDesc} / {@code suggestion} 是**通用话术**：只要命中关键词，
     * 每份合同看到的说明都一模一样，压根没看用户合同到底怎么写的。
     * 而 {@link #scan} 其实已经把命中的**条款原文**抓出来了（{@code clauseContent}）——
     * 把这段原文交给模型，它就能指出「你这份合同第 15 条是怎么写的、具体问题在哪」。</p>
     *
     * <h4>职责划分（与问答 / 小法庭一致）</h4>
     * <p><b>判定归规则，表述归模型</b>：风险等级、条款编号、关联法条全部保留规则结果，
     * 模型只改两段文字，且在提示词里明令不得改动已给出的法定标准（30%、200%/300%、2 年等）。</p>
     *
     * <p>任何一步出问题（未启用 / 调用失败 / 返回不是合法 JSON / 条目对不上）都**原样返回规则话术**，
     * 也就是回到本次改动之前的行为 —— 审查功能不会因为模型挂了而不可用。</p>
     *
     * @param risks 规则扫描结果（会被就地修改）
     * @return 同一个 list（便于链式调用）
     */
    List<ContractRisk> enrichByAi(List<ContractRisk> risks) {
        if (risks == null || risks.isEmpty() || !AiConfig.isEnabled()) {
            return risks;
        }
        try {
            String raw = LlmClient.chat(CONTRACT_SYSTEM_PROMPT, buildContractUserMessage(risks));
            int n = applyAiText(risks, raw);
            if (n > 0) {
                log.info("合同审查：{} 条风险点的说明与建议由模型结合合同原文重写（规则判定未改动）", n);
            }
            return risks;
        } catch (Exception e) {
            // 降级是设计内的退路，只 warn 不抛
            log.warn("模型重写风险点失败，保留规则话术: {}", e.getMessage());
            return risks;
        }
    }

    /** 系统提示词。⚠️ 「只输出 JSON 数组」是硬约束，调用方按 {@code i} 序号回填 */
    private static final String CONTRACT_SYSTEM_PROMPT =
            "你是中国劳动合同风险审查助手。用户上传了一份劳动合同，系统已用规则命中了几处风险条款。\n"
          + "你只负责**把每处风险讲清楚**；风险等级与条款编号由规则判定，不由你决定，也不得改动。\n"
          + "硬约束：\n"
          + "1. 只输出**一个 JSON 数组**，不要任何解释文字，不要用 ``` 代码块包裹。\n"
          + "2. 每个元素形如 {\"i\": 1, \"desc\": 风险说明, \"suggestion\": 修改建议}；\n"
          + "   i 必须与下方的「风险点编号」一一对应，不增不减、不打乱。\n"
          + "3. desc：结合给出的**合同原文字段**说明这处条款为什么有风险（2~3 句），要能让用户对照自己的合同看懂。\n"
          + "4. suggestion：给出能直接落到合同文字上的修改方案 —— 改成什么表述、补什么条款，不要空泛。\n"
          + "5. **原说明与原建议里已有的法定标准（如「不低于 30%」「200%、300%」「不超过 2 年」）与法条条号\n"
          + "   （如《劳动合同法》第三十九条）必须原样保留，不得改动数字、不得新增或更换条号。**\n"
          + "6. 不要编造合同里没写的内容，不要新增风险点。\n"
          + "7. 简体中文，平实，不用任何 Markdown 符号。";

    /** 把「风险点编号 + 条款原文 + 原说明原建议」拼成用户消息 */
    private String buildContractUserMessage(List<ContractRisk> risks) {
        StringBuilder sb = new StringBuilder();
        sb.append("【风险点】共 ").append(risks.size()).append(" 处（等级与条款编号由系统判定，不得改动）\n");
        for (int i = 0; i < risks.size(); i++) {
            ContractRisk r = risks.get(i);
            sb.append("\n--- 风险点 ").append(i + 1).append(" ---\n");
            sb.append("风险等级：").append(r.getRiskLevel()).append("\n");
            sb.append("条款编号：").append(StringUtil.defaultIfEmpty(r.getClauseNo(), "未标注")).append("\n");
            sb.append("合同原文：").append(StringUtil.defaultIfEmpty(r.getClauseContent(), "（未截取到原文）")).append("\n");
            sb.append("系统原说明：").append(r.getRiskDesc()).append("\n");
            sb.append("系统原建议：").append(r.getSuggestion()).append("\n");
        }
        sb.append("\n请按要求输出 JSON 数组。");
        return sb.toString();
    }

    /**
     * 把模型返回的 JSON 数组回填到风险点。
     *
     * <p>用 {@code i}（1 起）作为对应关系，**不用条款号** —— 同一份合同里
     * 「第 6 条」可能被判出两处风险（加班费包干 + 加班审批），用条款号会串。</p>
     *
     * @return 成功改写的条数；0 表示这份返回不可用（调用方据此决定要不要打日志）
     */
    private int applyAiText(List<ContractRisk> risks, String raw) {
        if (StringUtil.isEmpty(raw)) {
            return 0;
        }
        // 模型偶尔会在 JSON 前后带一句话，宽进：取第一个 [ 到最后一个 ]
        int a = raw.indexOf('[');
        int b = raw.lastIndexOf(']');
        if (a < 0 || b <= a) {
            return 0;
        }
        JsonNode arr;
        try {
            arr = new ObjectMapper().readTree(raw.substring(a, b + 1));
        } catch (Exception e) {
            log.warn("模型返回的 JSON 解析失败，保留规则话术: {}", e.getMessage());
            return 0;
        }
        if (arr == null || !arr.isArray()) {
            return 0;
        }
        int n = 0;
        for (JsonNode node : arr) {
            int i = node.path("i").asInt(0);
            if (i < 1 || i > risks.size()) {
                continue;
            }
            ContractRisk r = risks.get(i - 1);
            String desc = node.path("desc").asText("");
            String sug = node.path("suggestion").asText("");
            if (StringUtil.isNotEmpty(desc)) {
                r.setRiskDesc(desc.trim());
                n++;
            }
            if (StringUtil.isNotEmpty(sug)) {
                r.setSuggestion(sug.trim());
            }
        }
        return n;
    }

    /** 整体风险等级：有 1 条高风险即为「高」，否则有中风险为「中」，否则「低」 */
    /** 整体风险等级判定（包级可见，便于单元测试） */
    String overallLevel(List<ContractRisk> risks) {
        boolean hasMid = false;
        for (ContractRisk r : risks) {
            if ("高".equals(r.getRiskLevel())) {
                return "高";
            }
            if ("中".equals(r.getRiskLevel())) {
                hasMid = true;
            }
        }
        return hasMid ? "中" : "低";
    }

    private int clamp(int size) {
        return size < 1 ? 10 : Math.min(size, 100);
    }
}
