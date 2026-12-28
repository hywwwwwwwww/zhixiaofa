package com.zhixiaofa.service.impl;

import com.zhixiaofa.common.PageResult;
import com.zhixiaofa.common.ResultCode;
import com.zhixiaofa.dao.CourtCaseDao;
import com.zhixiaofa.dao.impl.CourtCaseDaoImpl;
import com.zhixiaofa.exception.BizException;
import com.zhixiaofa.model.CourtCase;
import com.zhixiaofa.util.AiConfig;
import com.zhixiaofa.service.CourtCaseService;
import com.zhixiaofa.util.DateUtil;
import com.zhixiaofa.util.StringUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * AI 小法庭业务实现。
 *
 * <p>推演规则（可解释的启发式模型，而非黑盒）：以案件类型为基准胜率，
 * 结合案情描述中的关键要素（是否书面通知、是否有证据、涉及金额、工作时间）加权修正，
 * 最后按内置的赔偿月数倍率给出估算区间。所有评分口径都在下方常量表中，便于答辩讲解。</p>
 *
 * <p><b>口径声明</b>：本系统没有接入真实裁判文书库，页面与结论均明确标注
 * 「基于内置规则的假设情景模拟，非真实判例统计，不构成法律意见」；
 * 不再生成「同类案件数」之类的伪统计数字。</p>
 *
 * @author 职小法小组
 * @version 1.0
 */
public class CourtCaseServiceImpl implements CourtCaseService {

    private static final Logger log = LoggerFactory.getLogger(CourtCaseServiceImpl.class);

    private final CourtCaseDao caseDao;

    /* ---------------- 构造器注入（便于单元测试注入 Mock DAO） ---------------- */

    /** 生产环境使用：装配各 Dao 的 JDBC 实现 */
    public CourtCaseServiceImpl() {
        this(new CourtCaseDaoImpl());
    }

    /**
     * 测试 / 依赖注入使用：由外部传入 Dao 实现，便于用 Mockito 打桩。
     *
     * @param caseDao caseDao
     */
    public CourtCaseServiceImpl(CourtCaseDao caseDao) {
        this.caseDao = caseDao;
    }

    /** 案件类型 → 基准胜诉率(%) */
    private static final Object[][] TYPE_BASE = {
            {"拖欠工资", new BigDecimal("90.00")},
            {"违法辞退", new BigDecimal("78.00")},
            {"加班费", new BigDecimal("72.00")},
            {"社保", new BigDecimal("85.00")},
            {"其他", new BigDecimal("70.00")},
    };

    /**
     * 案件类型 → 赔付概率分布的峰值段位（6 段等分区间，0 最低段 ~ 5 最高段）。
     * 拖欠工资的本金较明确、多半能全额支持 → 峰值偏上沿；加班费基数与时长争议大 → 偏下沿；
     * 违法辞退法定标准居中 → 居中。
     */
    private static final Object[][] AMOUNT_PEAK = {
            {"拖欠工资", new BigDecimal("3.80")},
            {"加班费", new BigDecimal("1.60")},
            {"违法辞退", new BigDecimal("2.50")},
            {"其他", new BigDecimal("2.50")},
    };
    /** 峰值段位兜底（居中） */
    private static final BigDecimal AMOUNT_PEAK_DEFAULT = new BigDecimal("2.50");
    /** 离散度基准、每项证据的收紧量、每项不利因素的放宽量，以及上下限 */
    private static final double SPREAD_BASE = 1.50;
    private static final double SPREAD_PER_EVIDENCE = 0.14;
    private static final double SPREAD_PER_NEGATIVE = 0.20;
    private static final double SPREAD_MIN = 0.75;
    private static final double SPREAD_MAX = 1.90;

    /**
     * 案件类型 → 胜诉案件中「完全胜诉（全部支持）」的基准占比（0~1）。
     * 拖欠工资本金明确、社保多为补缴之诉 → 全部支持比例高；
     * 加班费时长与基数争议大 → 多为部分支持；违法辞退居中。
     */
    private static final Object[][] FULL_SUPPORT_BASE = {
            {"拖欠工资", new BigDecimal("0.72")},
            {"加班费", new BigDecimal("0.35")},
            {"违法辞退", new BigDecimal("0.62")},
            {"社保", new BigDecimal("0.80")},
            {"其他", new BigDecimal("0.55")},
    };
    /** 完全胜诉占比兜底 */
    private static final BigDecimal FULL_SUPPORT_DEFAULT = new BigDecimal("0.55");
    /** 每项正向证据上调量、每项不利因素下调量，以及上下限 */
    private static final double FULL_SUPPORT_PER_EVIDENCE = 0.04;
    private static final double FULL_SUPPORT_PER_NEGATIVE = 0.06;
    private static final double FULL_SUPPORT_MIN = 0.25;
    private static final double FULL_SUPPORT_MAX = 0.90;

    /** 描述中出现这些词，说明证据较充分，胜率上浮 */
    private static final String[] POSITIVE = {
            "书面", "邮件", "微信", "聊天记录", "录音", "流水", "考勤", "打卡", "截图", "合同", "有证据", "盖章"};

    /** 描述中出现这些词，说明举证困难，胜率下调 */
    private static final String[] NEGATIVE = {
            "口头", "没有证据", "无证据", "记不清", "找不到", "没有记录", "私下"};

    /** 关键词命中时给出的分类提示 */
    private static final String[][] TYPE_KEYWORDS = {
            {"拖欠工资", "拖欠", "没发工资", "克扣", "不发工资", "工资没给"},
            {"加班费", "加班", "加班费", "延时工作"},
            {"社保", "社保", "公积金", "五险"},
            {"违法辞退", "辞退", "开除", "解雇", "解除", "裁员", "劝退"},
    };

    @Override
    public CourtCase evaluate(Long userId, String title, String description, String caseType) {
        return evaluate(userId, title, description, caseType, null, null);
    }

    @Override
    public CourtCase evaluate(Long userId, String title, String description, String caseType,
                              BigDecimal monthlySalary, Integer workMonths) {
        if (StringUtil.isEmpty(description) || description.trim().length() < 10) {
            throw new BizException(ResultCode.PARAM_ERROR, "案情描述不能少于 10 个字，请补充时间、金额、经过等要素");
        }
        String desc = description.trim();
        if (desc.length() > 10000) {
            throw new BizException(ResultCode.PARAM_ERROR, "案情描述最多 10000 字，请精简后重试");
        }
        if (title != null && title.trim().length() > 100) {
            throw new BizException(ResultCode.PARAM_ERROR, "案件标题最多 100 个字符");
        }
        // 赔偿参数：要么月薪+工龄同时填写，要么都不填（不填就不估算具体金额，绝不从描述里猜或默认 6000）
        if ((monthlySalary == null) != (workMonths == null)) {
            throw new BizException(ResultCode.PARAM_ERROR, "月工资与工作年限（月）需同时填写，或都不填");
        }
        if (monthlySalary != null) {
            if (monthlySalary.compareTo(BigDecimal.ZERO) <= 0) {
                throw new BizException(ResultCode.PARAM_ERROR, "月工资必须大于 0");
            }
            if (monthlySalary.compareTo(new BigDecimal("1000000")) > 0) {
                throw new BizException(ResultCode.PARAM_ERROR, "月工资不能超过 1000000 元");
            }
            monthlySalary = monthlySalary.setScale(2, RoundingMode.HALF_UP);
        }
        if (workMonths != null && (workMonths < 0 || workMonths > 720)) {
            throw new BizException(ResultCode.PARAM_ERROR, "工作年限（月）需在 0~720 之间");
        }
        if (StringUtil.isEmpty(caseType)) {
            caseType = inferType(desc);
        }
        String finalTitle = StringUtil.defaultIfEmpty(title,
                StringUtil.abbreviate(desc, 24) == null ? "未命名案件" : StringUtil.abbreviate(desc, 24));

        BigDecimal probability = calcProbability(desc, caseType);
        BigDecimal[] range = calcCompensation(caseType, monthlySalary, workMonths);
        List<Map<String, Object>> items = buildCalcItems(caseType, monthlySalary, workMonths);

        CourtCase c = new CourtCase();
        c.setUserId(userId);
        c.setTitle(finalTitle.trim());
        c.setDescription(desc);
        c.setCaseType(caseType);
        c.setMonthlySalary(monthlySalary);
        c.setWorkMonths(workMonths);
        c.setWinProbability(probability);
        c.setCompensationMin(range[0]);
        c.setCompensationMax(range[1]);
        // 没有真实裁判文书案例库：不再用案情哈希生成伪随机「类案数量」，字段统一记 0
        c.setSimilarCount(0);
        c.setResultSummary(buildSummary(desc, caseType, probability, range, monthlySalary, workMonths, items));
        c.setCreatedAt(DateUtil.now());
        applyAmountShape(c);

        Long id = caseDao.insert(c);
        c.setId(id);
        log.info("案件推演完成: id={}, type={}, prob={}%, salary={}, months={}",
                id, caseType, probability, monthlySalary, workMonths);
        return c;
    }

    @Override
    public PageResult<CourtCase> myPage(Long userId, int pageNum, int pageSize) {
        pageNum = Math.max(1, pageNum);
        pageSize = clamp(pageSize);
        long total = caseDao.countByUserId(userId);
        if (total == 0) {
            return PageResult.empty(pageNum, pageSize);
        }
        return PageResult.of(caseDao.findByUserId(userId, (pageNum - 1) * pageSize, pageSize),
                total, pageNum, pageSize);
    }

    @Override
    public PageResult<CourtCase> page(String keyword, String caseType, int pageNum, int pageSize) {
        pageNum = Math.max(1, pageNum);
        pageSize = clamp(pageSize);
        long total = caseDao.countByCondition(keyword, caseType);
        if (total == 0) {
            return PageResult.empty(pageNum, pageSize);
        }
        return PageResult.of(caseDao.findByCondition(keyword, caseType, (pageNum - 1) * pageSize, pageSize),
                total, pageNum, pageSize);
    }

    @Override
    public CourtCase getById(Long id, Long operatorId, boolean admin) {
        CourtCase c = caseDao.findById(id);
        // 归属校验：非本人且非管理员，一律按「不存在」返回，不泄露他人案情是否存在
        if (c == null || (!admin && (operatorId == null || !operatorId.equals(c.getUserId())))) {
            throw new BizException(ResultCode.DATA_NOT_FOUND, "案件不存在");
        }
        // 历史记录同样按原案情重算分布参数，保证打开旧记录看到的图形与推演当时一致
        applyAmountShape(c);
        return c;
    }

    @Override
    public void delete(Long id, Long operatorId, boolean admin) {
        CourtCase c = caseDao.findById(id);
        if (c == null) {
            throw new BizException(ResultCode.DATA_NOT_FOUND, "案件不存在");
        }
        if (!admin && !c.getUserId().equals(operatorId)) {
            throw new BizException(ResultCode.FORBIDDEN, "只能删除自己提交的案件");
        }
        caseDao.deleteById(id);
    }

    @Override
    public List<Map<String, Object>> typeStats() {
        return caseDao.countGroupByType();
    }

    @Override
    public List<Map<String, Object>> probabilityStats() {
        return caseDao.avgProbabilityByType();
    }

    @Override
    public List<Map<String, Object>> dailyStats(int days) {
        return caseDao.countByDay(days);
    }

    // ------------------------------------------------------------------ 推演算法

    /** 按描述推断案件类型 */
    /** 案件类型推断（包级可见，便于单元测试） */
    String inferType(String desc) {
        for (String[] pair : TYPE_KEYWORDS) {
            for (int i = 1; i < pair.length; i++) {
                if (desc.contains(pair[i])) {
                    return pair[0];
                }
            }
        }
        return "其他";
    }

    /** 基准胜率 + 证据要素修正，结果限制在 35%~97% */
    /** 胜诉概率模型（包级可见，便于单元测试） */
    BigDecimal calcProbability(String desc, String caseType) {
        BigDecimal base = new BigDecimal("70.00");
        for (Object[] row : TYPE_BASE) {
            if (row[0].equals(caseType)) {
                base = (BigDecimal) row[1];
                break;
            }
        }
        int positive = 0;
        for (String kw : POSITIVE) {
            if (desc.contains(kw)) {
                positive++;
            }
        }
        int negative = 0;
        for (String kw : NEGATIVE) {
            if (desc.contains(kw)) {
                negative++;
            }
        }
        // 每个正向证据 +2%，每个不利因素 -3%，最多各计 5 项
        BigDecimal delta = new BigDecimal(Math.min(positive, 5) * 2 - Math.min(negative, 5) * 3);
        BigDecimal result = base.add(delta);
        if (result.compareTo(new BigDecimal("97.00")) > 0) {
            result = new BigDecimal("97.00");
        }
        if (result.compareTo(new BigDecimal("35.00")) < 0) {
            result = new BigDecimal("35.00");
        }
        return result.setScale(2, RoundingMode.HALF_UP);
    }

    /**
     * 赔偿/请求金额模型（显式参数版，包级可见便于单测）。
     *
     * <p>不再从案情描述里抓数字，也不再默认月薪 6000：只用用户明确填写的「月工资 + 工作年限（月）」计算；
     * 任一缺失返回 {0, 0}（前端显示为暂无金额区间）。</p>
     *
     * <p>口径：</p>
     * <ul>
     *   <li>工作年限折算 N：每满 1 年 1 个月；6 个月以上不满 1 年按 1 年；不满 6 个月按 0.5 个月（《劳动合同法》第四十七条）；</li>
     *   <li>违法辞退：赔偿金 2N × 月工资（《劳动合同法》第八十七条）；</li>
     *   <li>拖欠工资：欠薪本金按 1 个月 × 月工资计，另可主张经济补偿 N × 月工资；区间为 [本金, 本金 + N×月工资]；</li>
     *   <li>加班费：需另填加班时长才能算金额（时薪 = 月工资 ÷ 21.75 ÷ 8，150% / 200% / 300%），此处金额区间为 0；</li>
     *   <li>社保：补缴而非金钱赔偿，区间为 0；</li>
     *   <li>其他：经济补偿 N ~ 2N × 月工资。</li>
     * </ul>
     */
    BigDecimal[] calcCompensation(String caseType, BigDecimal salary, Integer workMonths) {
        if (salary == null || workMonths == null || salary.compareTo(BigDecimal.ZERO) <= 0) {
            return new BigDecimal[]{BigDecimal.ZERO, BigDecimal.ZERO};
        }
        BigDecimal s = salary;
        BigDecimal n = serviceYears(workMonths);
        switch (caseType) {
            case "违法辞退": {
                BigDecimal comp = s.multiply(n).multiply(new BigDecimal("2")).setScale(2, RoundingMode.HALF_UP);
                return new BigDecimal[]{comp, comp};
            }
            case "拖欠工资": {
                BigDecimal principal = s.setScale(2, RoundingMode.HALF_UP);
                BigDecimal severance = s.multiply(n).setScale(2, RoundingMode.HALF_UP);
                return new BigDecimal[]{principal, principal.add(severance)};
            }
            case "加班费":
            case "社保":
                return new BigDecimal[]{BigDecimal.ZERO, BigDecimal.ZERO};
            default: {
                BigDecimal comp = s.multiply(n).setScale(2, RoundingMode.HALF_UP);
                return new BigDecimal[]{comp, comp.multiply(new BigDecimal("2"))};
            }
        }
    }

    /**
     * 工作年限（月）折算补偿月数系数 N（包级可见，便于单测）：
     * 每满 1 年计 1；6 个月以上不满 1 年计 1；不满 6 个月计 0.5。
     */
    BigDecimal serviceYears(int workMonths) {
        int full = Math.max(0, workMonths) / 12;
        int rem = Math.max(0, workMonths) % 12;
        BigDecimal n = new BigDecimal(full);
        if (rem >= 6) {
            n = n.add(BigDecimal.ONE);
        } else if (rem > 0) {
            n = n.add(new BigDecimal("0.5"));
        }
        return n;
    }

    /**
     * 生成赔偿计算过程明细（不落库，推演响应与历史详情时重算）。
     * 每项：label 项目名、formula 计算式、amount 金额（可为 null）、note 依据/说明。
     */
    List<Map<String, Object>> buildCalcItems(String caseType, BigDecimal salary, Integer workMonths) {
        List<Map<String, Object>> items = new ArrayList<>();
        if (salary == null || workMonths == null) {
            items.add(calcItem("赔偿测算", "未填写月工资与工作年限（月）", null,
                    "填写后可按 N / 2N / 加班倍率给出确定的计算过程"));
            return items;
        }
        BigDecimal s = salary;
        BigDecimal n = serviceYears(workMonths);
        String sStr = s.stripTrailingZeros().toPlainString();
        String nStr = n.stripTrailingZeros().toPlainString();
        items.add(calcItem("工作年限折算 N",
                "工作 " + workMonths + " 个月 → N = " + nStr + "（满 1 年计 1；6 个月以上不满 1 年计 1；不满 6 个月计 0.5）",
                null, "《劳动合同法》第四十七条"));
        switch (caseType) {
            case "违法辞退": {
                BigDecimal comp = s.multiply(n).multiply(new BigDecimal("2")).setScale(2, RoundingMode.HALF_UP);
                items.add(calcItem("违法解除赔偿金（2N）",
                        "2 × N × 月工资 = 2 × " + nStr + " × " + sStr,
                        comp, "《劳动合同法》第八十七条；若属第四十条情形且未提前 30 日书面通知，另涉及 +1 个月代通知金（N+1）"));
                break;
            }
            case "拖欠工资": {
                BigDecimal principal = s.setScale(2, RoundingMode.HALF_UP);
                BigDecimal severance = s.multiply(n).setScale(2, RoundingMode.HALF_UP);
                items.add(calcItem("欠薪本金（按 1 个月计）", "1 × 月工资 = " + sStr, principal,
                        "若拖欠多个月，请按月数 × 月工资计算"));
                items.add(calcItem("经济补偿（若以此解除）", "N × 月工资 = " + nStr + " × " + sStr, severance,
                        "《劳动合同法》第三十八条、第四十七条；以未及时足额支付劳动报酬为由解除时可主张"));
                break;
            }
            case "加班费": {
                BigDecimal hourly = s.divide(new BigDecimal("21.75"), 4, RoundingMode.HALF_UP)
                        .divide(new BigDecimal("8"), 4, RoundingMode.HALF_UP);
                items.add(calcItem("小时工资基数", "月工资 ÷ 21.75 天 ÷ 8 小时 = " + hourly.setScale(2, RoundingMode.HALF_UP).toPlainString() + " 元/小时",
                        hourly.setScale(2, RoundingMode.HALF_UP), "月计薪天数按 21.75 天"));
                items.add(calcItem("工作日延时加班费", "时薪 × 150% × 加班小时（需补充加班时长）", null, "《劳动法》第四十四条"));
                items.add(calcItem("休息日加班费", "时薪 × 200% × 加班小时（不能安排补休时）", null, "《劳动法》第四十四条"));
                items.add(calcItem("法定节假日加班费", "时薪 × 300% × 加班小时", null, "《劳动法》第四十四条"));
                break;
            }
            case "社保": {
                items.add(calcItem("补缴社会保险", "不涉及金钱赔偿，由社保征收机构责令补缴", null,
                        "《社会保险法》第五十八条、第八十六条"));
                break;
            }
            default: {
                BigDecimal comp = s.multiply(n).setScale(2, RoundingMode.HALF_UP);
                items.add(calcItem("经济补偿（N）", "N × 月工资 = " + nStr + " × " + sStr, comp,
                        "《劳动合同法》第四十七条（协商一致、非过失性解除等情形）"));
                items.add(calcItem("违法解除赔偿金（2N）", "2 × N × 月工资 = 2 × " + nStr + " × " + sStr,
                        comp.multiply(new BigDecimal("2")), "《劳动合同法》第八十七条（若构成违法解除）"));
            }
        }
        return items;
    }

    private Map<String, Object> calcItem(String label, String formula, BigDecimal amount, String note) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("label", label);
        m.put("formula", formula);
        m.put("amount", amount);
        m.put("note", note);
        return m;
    }

    /**
     * 赔付金额概率分布的形状参数（包级可见，便于单元测试）。
     *
     * <p>只返回两个可解释的参数，前端据此把区间等分 6 段后画钟形分布：</p>
     * <ul>
     *   <li><b>峰值段位</b>：由案件类型决定 —— 拖欠工资本金明确（峰值偏区间上沿 3.8）、
     *       加班费计算基数与时长争议大（偏下沿 1.6）、违法辞退与其他居中（2.5）；</li>
     *   <li><b>离散度</b>：由证据完整度决定 —— 基准 1.5，每命中一类正向证据收紧 0.14
     *       （最多计 5 项），每命中一项不利因素放宽 0.20（最多计 5 项），限定在 0.75~1.90。
     *       证据越充分，分布越集中、峰值概率越高。</li>
     * </ul>
     *
     * @param desc 案情描述
     * @param caseType 案件类型
     * @return double[]{peak, spread}：peak 为 0~5 的段位，spread 为 sigma（单位：段）
     */
    double[] calcAmountShape(String desc, String caseType) {
        BigDecimal peak = AMOUNT_PEAK_DEFAULT;
        for (Object[] row : AMOUNT_PEAK) {
            if (row[0].equals(caseType)) {
                peak = (BigDecimal) row[1];
                break;
            }
        }
        String d = desc == null ? "" : desc;
        int positive = 0;
        for (String kw : POSITIVE) {
            if (d.contains(kw)) {
                positive++;
            }
        }
        int negative = 0;
        for (String kw : NEGATIVE) {
            if (d.contains(kw)) {
                negative++;
            }
        }
        double spread = SPREAD_BASE - SPREAD_PER_EVIDENCE * Math.min(positive, 5)
                + SPREAD_PER_NEGATIVE * Math.min(negative, 5);
        if (spread < SPREAD_MIN) {
            spread = SPREAD_MIN;
        }
        if (spread > SPREAD_MAX) {
            spread = SPREAD_MAX;
        }
        return new double[]{peak.doubleValue(), Math.round(spread * 100) / 100.0};
    }

    /**
     * 胜诉案件中「完全胜诉（全部支持）」的占比（包级可见，便于单元测试）。
     *
     * <p>由案件类型基准比例（拖欠工资 0.72、社保 0.80、违法辞退 0.62、加班费 0.35、其他 0.55）
     * 加上证据完整度修正：每项正向证据 +0.04、每项不利因素 -0.06（各最多计 5 项），
     * 限定在 0.25~0.90。其余部分归入「部分胜诉」，两者之和恒等于胜诉概率。</p>
     *
     * @param desc 案情描述
     * @param caseType 案件类型
     * @return 0~1 之间的占比（保留两位小数）
     */
    double calcFullSupportRatio(String desc, String caseType) {
        BigDecimal base = FULL_SUPPORT_DEFAULT;
        for (Object[] row : FULL_SUPPORT_BASE) {
            if (row[0].equals(caseType)) {
                base = (BigDecimal) row[1];
                break;
            }
        }
        String d = desc == null ? "" : desc;
        int positive = 0;
        for (String kw : POSITIVE) {
            if (d.contains(kw)) {
                positive++;
            }
        }
        int negative = 0;
        for (String kw : NEGATIVE) {
            if (d.contains(kw)) {
                negative++;
            }
        }
        double ratio = base.doubleValue() + FULL_SUPPORT_PER_EVIDENCE * Math.min(positive, 5)
                - FULL_SUPPORT_PER_NEGATIVE * Math.min(negative, 5);
        if (ratio < FULL_SUPPORT_MIN) {
            ratio = FULL_SUPPORT_MIN;
        }
        if (ratio > FULL_SUPPORT_MAX) {
            ratio = FULL_SUPPORT_MAX;
        }
        return Math.round(ratio * 100) / 100.0;
    }

    /** 把形状参数写入案件对象（推演与查看历史详情共用，保证同一案情图形一致） */
    private void applyAmountShape(CourtCase c) {
        if (c == null || StringUtil.isEmpty(c.getCaseType())) {
            return;
        }
        double[] shape = calcAmountShape(c.getDescription(), c.getCaseType());
        c.setAmountPeak(BigDecimal.valueOf(shape[0]).setScale(2, RoundingMode.HALF_UP));
        c.setAmountSpread(BigDecimal.valueOf(shape[1]).setScale(2, RoundingMode.HALF_UP));
        c.setFullSupportRatio(BigDecimal.valueOf(calcFullSupportRatio(c.getDescription(), c.getCaseType()))
                .setScale(2, RoundingMode.HALF_UP));
        // 新记录按落库的月薪/工龄重算明细；未填写（含历史旧记录）也给一条「未填写参数」提示
        c.setCalcItems(buildCalcItems(c.getCaseType(), c.getMonthlySalary(), c.getWorkMonths()));
    }

    /**
     * 生成推演结论。
     *
     * <p><b>职责划分（这条不能破）</b>：胜诉倾向、赔偿区间、计算明细都是
     * {@link #calcProbability} / {@link #calcCompensation} / {@link #buildCalcItems} <b>算出来的</b>，
     * 是「可解释、可复现」的数值 —— 模型只负责**把这些数字讲成人话**，
     * 提示词里明令不得改动任何数字。数值归算法、表述归模型。</p>
     *
     * <p><b>真实性口径</b>：系统没有接入真实裁判文书案例库，结论必须注明
     * 「假设情景模拟，非真实判例统计，不构成法律意见」，不得再出现「检索到 X 件同类案件」。</p>
     */
    private String buildSummary(String description, String caseType, BigDecimal probability,
                                BigDecimal[] range, BigDecimal salary, Integer workMonths,
                                List<Map<String, Object>> calcItems) {
        if (AiConfig.isEnabled()) {
            try {
                return LlmClient.chat(COURT_SYSTEM_PROMPT,
                        buildCourtUserMessage(description, caseType, probability, range, salary, workMonths, calcItems));
            } catch (Exception e) {
                log.warn("模型生成推演结论失败，降级为规则拼装: {}", e.getMessage());
            }
        }
        return buildSummaryByRule(caseType, probability, range, salary, workMonths);
    }

    /** 系统提示词。⚠️ 三段式小节名是硬约束：前端会把【…】渲染成小节标题 */
    private static final String COURT_SYSTEM_PROMPT =
            "你是「职小法」的劳动争议情景推演助手，面向不懂法的普通劳动者。必须遵守：\n"
          + "1. **绝对不得改动用户消息里给出的任何数字**（胜诉倾向、赔偿区间、赔偿计算明细中的月工资/年限/金额）——\n"
          + "   那些是系统按内置规则与用户填写参数算出来的，你只负责用它们成文，不得重算、不得四舍五入成别的值，也不得新增计算项。\n"
          + "2. 严格按三段式输出，小节名用中文方括号包裹且不得增删改：\n"
          + "   【推演结论】\n【维权路径】\n【举证提示】\n"
          + "3. 【推演结论】结合案情说清「这类争议通常怎么认、用户主张是否站得住」，2~4 句；\n"
          + "   并在小节末尾明确注明「本结果为基于内置规则的假设情景模拟，非真实判例统计，不构成法律意见」。\n"
          + "4. 【维权路径】写成「协商 → 劳动监察投诉 → 劳动仲裁 → 起诉」的递进链条，并点明时效。\n"
          + "5. 【举证提示】列出 3~5 项对本类案件最关键的证据，说明各自能证明什么。\n"
          + "6. 不得声称检索过真实案例或给出类案数量；不对胜诉作承诺性保证；若用户未填月薪/工龄，不要自行假设工资或年限。\n"
          + "7. 简体中文，平实，不写客套话，不用任何 Markdown 符号。";

    private String buildCourtUserMessage(String description, String caseType, BigDecimal probability,
                                         BigDecimal[] range, BigDecimal salary, Integer workMonths,
                                         List<Map<String, Object>> calcItems) {
        StringBuilder sb = new StringBuilder();
        sb.append("【案情描述】\n").append(description).append("\n\n");
        sb.append("【系统判定（内置规则估算）】\n");
        sb.append("案件类型：").append(caseType).append("\n");
        sb.append("估算胜诉倾向：").append(probability).append("%（假设情景模拟，非判例统计）\n");
        if (salary != null && workMonths != null) {
            sb.append("用户填写的月工资：").append(salary.stripTrailingZeros().toPlainString()).append(" 元\n");
            sb.append("用户填写的工作年限：").append(workMonths).append(" 个月\n");
            if (range[1].compareTo(BigDecimal.ZERO) > 0) {
                sb.append("参考赔偿区间：").append(range[0].stripTrailingZeros().toPlainString())
                  .append(" ~ ").append(range[1].stripTrailingZeros().toPlainString()).append(" 元\n");
            } else {
                sb.append("参考赔偿区间：该类案件通常不支持直接金钱赔偿，或需补充时长/月数才能计算\n");
            }
            sb.append("赔偿计算明细（不得改动）：\n");
            if (calcItems != null) {
                for (Map<String, Object> it : calcItems) {
                    sb.append("- ").append(it.get("label")).append("：").append(it.get("formula"));
                    if (it.get("amount") != null) {
                        sb.append(" = ").append(it.get("amount")).append(" 元");
                    }
                    sb.append("\n");
                }
            }
        } else {
            sb.append("用户未填写月工资与工作年限，不要自行假设数字，也不要给出具体赔偿金额；只说明补充这两项后可按 N / 2N / 加班倍率计算。\n");
        }
        sb.append("\n请据此输出三段式推演结论，数字必须与上面完全一致，并注明假设情景模拟声明。");
        return sb.toString();
    }

    /** 原来的规则拼装，作为降级路径保留 */
    private String buildSummaryByRule(String caseType, BigDecimal probability, BigDecimal[] range,
                                      BigDecimal salary, Integer workMonths) {
        StringBuilder sb = new StringBuilder();
        sb.append("【推演结论】本案属于「").append(caseType).append("」类劳动争议，")
                .append("按内置规则估算的胜诉倾向约 ").append(probability).append("%。");
        if (salary == null || workMonths == null) {
            sb.append("您未填写月工资与工作年限（月），暂不估算具体赔偿金额；补充后可按 N / 2N / 加班倍率给出确定计算过程。");
        } else if (range[1].compareTo(BigDecimal.ZERO) > 0) {
            sb.append("按您填写的月工资 ").append(salary.stripTrailingZeros().toPlainString())
                    .append(" 元、工作年限 ").append(workMonths).append(" 个月计算，参考金额区间为 ")
                    .append(range[0].stripTrailingZeros().toPlainString())
                    .append(" ~ ").append(range[1].stripTrailingZeros().toPlainString()).append(" 元。");
        } else {
            sb.append("按您填写的月工资 ").append(salary.stripTrailingZeros().toPlainString())
                    .append(" 元、工作年限 ").append(workMonths)
                    .append(" 个月，该类请求通常不涉及直接金钱赔偿或需补充具体时长（如加班费需提供加班小时数）。");
        }
        sb.append("\n【维权路径】协商 → 劳动监察投诉 → 劳动仲裁（一般时效一年） → 不服可起诉。");
        sb.append("\n【举证提示】书面通知、工资流水、考勤记录、聊天记录是提高胜率的关键证据。");
        sb.append("\n（本结果为基于内置规则的假设情景模拟，非真实判例统计，不构成法律意见。）");
        return sb.toString();
    }

    private int clamp(int size) {
        return size < 1 ? 10 : Math.min(size, 100);
    }
}
