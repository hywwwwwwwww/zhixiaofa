package com.zhixiaofa.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.zhixiaofa.dao.LawArticleDao;
import com.zhixiaofa.dao.impl.LawArticleDaoImpl;
import com.zhixiaofa.model.LawArticle;
import com.zhixiaofa.util.DateUtil;
import com.zhixiaofa.util.JdbcExecutor;
import com.zhixiaofa.util.JsonUtil;
import com.zhixiaofa.util.StringUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;

/**
 * 国家法律法规数据库「职场新人法规」镜像同步服务（白名单 22 部核心法规）。
 *
 * <h3>同步语义（镜像式）</h3>
 * <ol>
 *   <li><b>发现</b>：用一组劳动相关关键词调用官网 {@code POST /law-search/search/list}（模糊检索，
 *       会全文召回，因此再按<b>标题</b>做二次过滤），只保留中央层面的法规分类
 *       （{@code 法律 / 行政法规 / 监察法规 / 司法解释 / 宪法}，排除地方法规、修改废止决定等），
 *       得到「官网劳动相关法规」目标集合；</li>
 *   <li><b>删除</b>：库中存在、但不在目标集合里的法规 <b>整部删除</b>（先整表备份到
 *       {@code law_article_bak_sync}；被问答引用表 {@code qa_reference} 或合同风险点 {@code contract_risk} 引用的法规跳过保留）；</li>
 *   <li><b>新增</b>：目标集合里库中没有的法规，抓 {@code flfgDetails} 解析目录树写入条文骨架
 *       （只写条号/章节/分类/施行日期，正文为空，由后续「官网全文」补全或文档导入负责）；
 *       官网无目录树的行政法规/司法解释记录在结果里，不入库；</li>
 *   <li><b>不变</b>：已在库且官网仍有的法规保持现状（正文、标题、分类、序号都不动）；
 *       同步收尾仍会跑「空正文补全」（{@link LawContentFillService}）。</li>
 * </ol>
 *
 * <h3>安全阀（防止官网异常导致误删）</h3>
 * <ul>
 *   <li>发现阶段任一检索失败（异常/非 JSON/风控页）→ 整个同步<b>中止且不改任何数据</b>；</li>
 *   <li>目标集合少于 10 部，或缺少 6 部核心法律 → 判定检索不完整，<b>中止且不改任何数据</b>；</li>
 *   <li>删除前整表备份；读取引用关系失败时宁可一部也不删；</li>
 *   <li>核心法律永远不会进入删除清单（再次校验，命中即中止）。</li>
 * </ul>
 *
 * @author 职小法小组
 * @version 2.0
 */
public class LawSyncService {

    private static final Logger log = LoggerFactory.getLogger(LawSyncService.class);

    private static final LawSyncService INSTANCE = new LawSyncService();

    /** 官网域名 */
    private static final String BASE = "https://flk.npc.gov.cn";
    private static final String SEARCH_URL = BASE + "/law-search/search/list";
    private static final String DETAIL_URL = BASE + "/law-search/search/flfgDetails";

    /** 同步数据来源标识（写入 law_article.source） */
    public static final String SOURCE = "flk_npc";

    /** 每次请求间隔，避免触发官网限流 */
    private static final long REQUEST_INTERVAL_MS = 800L;

    /** 每页条数 / 每个关键词最多翻几页（防异常 total 导致无限翻页） */
    private static final int PAGE_SIZE = 100;
    private static final int MAX_PAGES_PER_KEYWORD = 3;

    /** 删除前的整表备份表名 */
    static final String BACKUP_TABLE = "law_article_bak_sync";

    /**
     * 发现用的搜索关键词（覆盖项目「职场法律助手」定位）：
     * 官网搜索接口是模糊检索（会全文命中），所以关键词只负责「尽量召回」，最终由标题二次过滤收敛。
     */
    private static final String[] SEARCH_KEYWORDS = {
            "劳动", "劳动合同", "劳动争议", "劳动保护", "劳动保障", "劳动监察", "劳动保险",
            "工资", "最低工资", "工伤", "社会保险", "社会保险费", "社保", "失业保险",
            "养老", "医疗", "生育", "就业", "失业", "工会", "职工", "农民工", "女职工",
            "劳务派遣", "劳务合作", "集体合同", "工作时间和休息休假", "工时", "休假", "年休假",
            "职业病", "职业健康", "职业培训", "经济补偿", "竞业限制", "探亲", "放假", "退休"
    };

    /**
     * 标题二次过滤词：清洗后的法规标题必须包含其中之一，才算「劳动相关」。
     * 例：全文检索会召回《国有土地上房屋征收与补偿条例》《全国经济普查条例》等，靠这里剔除。
     */
    private static final String[] RELEVANT_TITLE_WORDS = {
            "劳动", "工资", "工伤", "社会保险", "社会保险费", "社保", "就业", "失业", "工会",
            "职工", "农民工", "女职工", "劳务派遣", "劳务合作", "集体合同", "休假", "年休假",
            "放假", "职业病", "职业健康", "职业培训", "经济补偿", "竞业", "探亲", "工作时间",
            "工时", "退休", "养老保险", "医疗保险", "生育保险", "失业保险", "用工"
    };

    /**
     * 标题排除词：只含「劳动 / 职工 / 社会保险 / 退休」字眼、但实质与劳动法无关的法规
     * （刑事减刑/贪污、计划生育、对外劳务经贸、军队房产等），在标题过滤里直接剔除。
     */
    private static final String[] EXCLUDE_TITLE_WORDS = {
            "减刑", "贪污", "计划生育", "超生子女", "对外劳务合作", "收受财物", "军队离退休", "军产房"
    };

    /**
     * 职场新人法规白名单（22 部）：同步只收录这些与新人入职签合同、试用期、工资、社保、工时休假、
     * 工伤、女职工保护、离职补偿、劳动仲裁直接相关且现行常用的法规；
     * 其余「劳动相关但偏历史 / 特定人群 / 冷门程序」的法规不入库
     * （库内已剔除 26 部，备份在 law_article_bak_newbie，完整数据在 backup/law_fetch_result.json）。
     */
    static final Set<String> NEWBIE_LAWS = new HashSet<>(Arrays.asList(
            "中华人民共和国劳动法",
            "中华人民共和国劳动合同法",
            "中华人民共和国社会保险法",
            "中华人民共和国劳动争议调解仲裁法",
            "中华人民共和国就业促进法",
            "中华人民共和国工会法",
            "中华人民共和国职业病防治法",
            "中华人民共和国劳动合同法实施条例",
            "保障农民工工资支付条例",
            "职工带薪年休假条例",
            "女职工劳动保护特别规定",
            "工伤保险条例",
            "失业保险条例",
            "社会保险费征缴暂行条例",
            "社会保险经办条例",
            "劳动保障监察条例",
            "国务院关于职工工作时间的规定",
            "全国年节及纪念日放假办法",
            "关于工资总额组成的规定",
            "最高人民法院关于审理劳动争议案件适用法律问题的解释一",
            "最高人民法院关于审理劳动争议案件适用法律问题的解释二",
            "最高人民法院关于审理工伤保险行政案件若干问题的规定"));

    /** 收录的官网法规分类（中央层面；地方法规、修改/废止决定等不收录） */
    static final Set<String> ALLOWED_CATEGORIES = new HashSet<>(Arrays.asList(
            "法律", "行政法规", "监察法规", "司法解释", "宪法"));

    /** 目标集合必须包含的核心法律；缺任何一部都说明检索不完整，中止且不改库 */
    static final String[] MUST_HAVE_LAWS = {
            "中华人民共和国劳动合同法", "中华人民共和国劳动法", "中华人民共和国社会保险法",
            "中华人民共和国劳动争议调解仲裁法", "中华人民共和国就业促进法", "中华人民共和国工会法"
    };

    /** 匹配「第X条」的条号 */
    private static final Pattern ARTICLE_NO_PATTERN =
            Pattern.compile("第[一二三四五六七八九十百零]+条");

    private final LawArticleDao lawDao = new LawArticleDaoImpl();

    /* ---------------- 同步状态（线程安全） ---------------- */

    private final AtomicBoolean running = new AtomicBoolean(false);
    private volatile java.time.LocalDateTime lastSyncTime;
    private volatile String lastResult = "尚未同步";
    /** 同步收尾时「空正文自动补全」的结果摘要（给前端状态展示） */
    private volatile String lastFillResult = "尚未执行";
    /** 库中条文总数（同步完成后的快照） */
    private volatile int lastArticleCount;
    /** 官网劳动相关法规总数（最近一次同步发现的目标集合大小） */
    private volatile int lastLawCount;

    /** 异步同步的工作线程（单线程，避免并发抓取被官网限流） */
    private final java.util.concurrent.ExecutorService syncExecutor =
            java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "law-sync-worker");
                t.setDaemon(true);
                return t;
            });

    static {
        // 官网证书链在部分环境不完整，宽松校验 SSL，保证抓取可用。
        trustAllHttps();
    }

    private LawSyncService() {
    }

    public static LawSyncService getInstance() {
        return INSTANCE;
    }

    /* ================================================================== 对外接口 */

    /**
     * 执行一次镜像同步（阻塞，直接返回结果）：默认允许删除「官网查无此法规」。
     *
     * <p>定时任务不应调用这个无参版本，见 {@link #sync(boolean)}。</p>
     */
    public Map<String, Object> sync() {
        return sync(true);
    }

    /**
     * 执行一次镜像同步（阻塞，直接返回结果）。
     *
     * @param allowDelete 是否允许删除「官网查无」的库内法规。
     *                    管理端手动「立即同步」传 {@code true}（前端已有确认弹窗）；
     *                    每日定时任务传 {@code false}：只新增/补齐，不擅自删生产法规
     *                    （删除清单在结果里返回，由管理员确认后再手动同步）
     */
    public Map<String, Object> sync(boolean allowDelete) {
        if (!running.compareAndSet(false, true)) {
            return busyResult();
        }
        try {
            return syncInternal(allowDelete);
        } finally {
            running.set(false);
        }
    }

    /**
     * 异步触发一次同步，立即返回。供管理端「立即同步」按钮调用，
     * 前端随后轮询 {@link #status()} 获取进度与结果。
     */
    public Map<String, Object> triggerAsync() {
        if (!running.compareAndSet(false, true)) {
            return busyResult();
        }
        syncExecutor.submit(() -> {
            try {
                syncInternal(true);
            } catch (Exception e) {
                log.error("异步同步失败", e);
                lastResult = "同步失败：" + e.getMessage();
            } finally {
                running.set(false);
            }
        });
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("success", true);
        r.put("message", "同步已启动，正在后台执行，请稍候刷新查看结果");
        return r;
    }

    /** 当前同步状态 */
    public Map<String, Object> status() {
        Map<String, Object> s = new LinkedHashMap<>();
        s.put("running", running.get());
        s.put("lastSyncTime", lastSyncTime == null ? null : DateUtil.format(lastSyncTime));
        s.put("lastResult", lastResult);
        s.put("lastFillResult", lastFillResult);
        s.put("lastArticleCount", lastArticleCount);
        s.put("lastLawCount", lastLawCount);
        return s;
    }

    private Map<String, Object> busyResult() {
        Map<String, Object> busy = new LinkedHashMap<>();
        busy.put("success", false);
        busy.put("message", "同步正在进行中，请稍候");
        return busy;
    }

    /* ================================================================== 同步核心 */

    /** 目标法规（官网检索结果中的一部） */
    private static final class TargetLaw {
        final String title;
        final String bbbs;
        final String category;

        TargetLaw(String title, String bbbs, String category) {
            this.title = title;
            this.bbbs = bbbs;
            this.category = category;
        }
    }

    private Map<String, Object> syncInternal(boolean allowDelete) {
        long start = System.currentTimeMillis();
        Map<String, Object> result = new LinkedHashMap<>();

        /* ---------- 1. 发现官网劳动相关法规（失败/异常 → 中止不改库） ---------- */
        Map<String, TargetLaw> targets;
        try {
            targets = discoverTargets();
        } catch (Exception e) {
            log.warn("镜像同步中止：发现阶段失败: {}", e.getMessage());
            lastResult = "镜像同步中止：官网检索失败（" + e.getMessage() + "），未改动任何数据，请稍后重试";
            result.put("success", false);
            result.put("message", lastResult);
            return result;
        }
        if (!targetsLookSane(targets)) {
            lastResult = String.format(
                    "镜像同步中止：官网检索结果异常（仅 %d 部，缺少核心法规），疑似被限流/风控，未改动任何数据，请稍后重试",
                    targets.size());
            log.warn(lastResult);
            result.put("success", false);
            result.put("targetLawCount", targets.size());
            result.put("message", lastResult);
            return result;
        }
        log.info("官网劳动相关法规发现完成：共 {} 部", targets.size());

        /* ---------- 2. 库中现状 + 引用关系 ---------- */
        List<LawArticle> all = lawDao.findAll();
        Set<String> dbLaws = new LinkedHashSet<>();
        Map<String, Set<String>> existingArticleNos = new LinkedHashMap<>();
        for (LawArticle a : all) {
            dbLaws.add(a.getLawName());
            existingArticleNos.computeIfAbsent(a.getLawName(), k -> new HashSet<>()).add(a.getArticleNo());
        }
        Set<String> referenced = new HashSet<>();
        try {
            // 问答引用（qa_reference）与合同风险点关联（contract_risk.law_id）引用的法规都要保护：
            // 漏掉 contract_risk 会导致同步删除法条后历史审查报告的「关联法规」被置空（ON DELETE SET NULL）
            for (String law : JdbcExecutor.queryList(null,
                    "SELECT DISTINCT a.law_name FROM qa_reference r JOIN law_article a ON a.id = r.law_id"
                            + " UNION "
                            + "SELECT DISTINCT a.law_name FROM contract_risk cr JOIN law_article a ON a.id = cr.law_id",
                    rs -> rs.getString(1))) {
                referenced.add(law);
            }
        } catch (Exception e) {
            // 读不到引用关系时宁可一部也不删（安全优先）
            log.warn("读取问答/合同引用关系失败，本次不删除任何法规: {}", e.getMessage());
            referenced.addAll(dbLaws);
        }

        List<String> toDelete = new ArrayList<>();
        List<String> deleteSkipped = new ArrayList<>();
        for (String law : dbLaws) {
            if (targets.containsKey(law)) {
                continue;
            }
            if (referenced.contains(law)) {
                deleteSkipped.add(law);
            } else {
                toDelete.add(law);
            }
        }
        // 双重安全阀：核心法律绝不能出现在删除清单（若出现说明发现集合漏了它 → 中止）
        for (String law : toDelete) {
            for (String must : MUST_HAVE_LAWS) {
                if (must.equals(law)) {
                    lastResult = "镜像同步中止：删除清单包含核心法规「" + law + "」，疑似检索不完整，未改动任何数据";
                    log.warn(lastResult);
                    result.put("success", false);
                    result.put("message", lastResult);
                    return result;
                }
            }
        }

        /* ---------- 3. 删除「官网没有的」法规（先整表备份；定时同步不执行删除） ---------- */
        int deletedArticles = 0;
        List<String> scheduleSkipped = new ArrayList<>();
        if (!toDelete.isEmpty() && !allowDelete) {
            // 无人值守的每日同步只做新增/补齐，不自动删法规；删除清单交回结果里展示
            scheduleSkipped.addAll(toDelete);
            log.info("定时同步不执行删除：跳过 {} 部（{}）", toDelete.size(), toDelete);
            toDelete = new ArrayList<>();
        }
        if (!toDelete.isEmpty()) {
            try {
                backupTable();
            } catch (Exception e) {
                lastResult = "镜像同步中止：备份 law_article 失败（" + e.getMessage() + "），未改动任何数据";
                log.warn(lastResult);
                result.put("success", false);
                result.put("message", lastResult);
                return result;
            }
            for (String law : toDelete) {
                int c = JdbcExecutor.update(null, "DELETE FROM law_article WHERE law_name = ?", law);
                deletedArticles += c;
                log.info("镜像同步删除（官网查无此法规）: {}（{} 条）", law, c);
            }
        }

        /* ---------- 4. 已有法规补齐缺失条文（只补被删的条号）；新法规入库骨架 ---------- */
        List<String> addedLaws = new ArrayList<>();
        List<String> noTreeLaws = new ArrayList<>();
        List<String> failedLaws = new ArrayList<>();
        List<String> repairedLaws = new ArrayList<>();
        int addedArticles = 0;
        int repairedArticles = 0;
        for (TargetLaw t : targets.values()) {
            if (dbLaws.contains(t.title)) {
                // 已有法规的正文/标题/分类/序号保持不动；但若某条被整条删除，
                // 以前这里直接 continue 导致「同步成功但缺的那条回不来」。
                // 现在按官网目录树比对本库条号，把缺失的条号重新插入骨架（正文随后由第 6 步从全文缓存补）。
                try {
                    List<String> missing = repairMissingArticles(t, existingArticleNos.get(t.title));
                    if (!missing.isEmpty()) {
                        repairedLaws.add(t.title);
                        repairedArticles += missing.size();
                    }
                } catch (Exception e) {
                    log.warn("已有法规补缺失条文失败（跳过，不影响其它法规）: {} - {}", t.title, e.getMessage());
                }
                continue;
            }
            try {
                int n = addNewLaw(t);
                if (n <= 0) {
                    noTreeLaws.add(t.title);
                } else {
                    addedLaws.add(t.title);
                    addedArticles += n;
                }
            } catch (Exception e) {
                failedLaws.add(t.title);
                log.warn("新增法规失败: {} - {}", t.title, e.getMessage());
            }
        }

        /* ---------- 5. 重排序号 ---------- */
        if (addedArticles > 0 || deletedArticles > 0 || repairedArticles > 0) {
            try {
                ServiceFactory.lawArticle().recomputeSeq();
            } catch (Exception e) {
                log.warn("镜像同步后重排法条序号失败（不影响同步结果）", e);
            }
        }

        /* ---------- 6. 空正文自动补全（官网全文缓存；新增法规无缓存则保持空正文） ---------- */
        Map<String, Object> fill;
        try {
            fill = LawContentFillService.getInstance().fillMissing();
        } catch (Exception e) {
            log.warn("同步后自动补正文失败（不影响同步结果）", e);
            fill = new LinkedHashMap<>();
            fill.put("message", "正文补全失败：" + e.getMessage());
        }
        lastFillResult = String.valueOf(fill.get("message"));

        /* ---------- 7. 汇总状态 ---------- */
        int dbLawCount = dbLaws.size() - toDelete.size() + addedLaws.size();
        int totalArticles = (int) lawDao.countAll();
        lastSyncTime = DateUtil.now();
        lastLawCount = targets.size();
        lastArticleCount = totalArticles;

        StringBuilder msg = new StringBuilder("镜像同步完成：官网职场新人法规 ")
                .append(targets.size()).append(" 部｜库内 ").append(dbLawCount).append(" 部 / ")
                .append(totalArticles).append(" 条｜本次新增 ").append(addedLaws.size())
                .append(" 部（").append(addedArticles).append(" 条骨架，正文待补）")
                .append("｜删除 ").append(toDelete.size()).append(" 部（").append(deletedArticles).append(" 条）");
        if (repairedArticles > 0) {
            msg.append("｜补回缺失条文 ").append(repairedArticles).append(" 条");
        }
        if (!deleteSkipped.isEmpty()) {
            msg.append("｜被问答/合同引用保留 ").append(deleteSkipped.size()).append(" 部");
        }
        if (!scheduleSkipped.isEmpty()) {
            msg.append("｜定时同步不删除，跳过 ").append(scheduleSkipped.size()).append(" 部（待管理员确认）");
        }
        if (!noTreeLaws.isEmpty()) {
            msg.append("｜官网无目录树未入库 ").append(noTreeLaws.size()).append(" 部");
        }
        if (!failedLaws.isEmpty()) {
            msg.append("｜失败 ").append(failedLaws.size()).append(" 部");
        }
        lastResult = msg.toString();

        long cost = System.currentTimeMillis() - start;
        result.put("success", true);
        result.put("targetLawCount", targets.size());
        result.put("dbLawCount", dbLawCount);
        result.put("dbArticleCount", totalArticles);
        result.put("addedLaws", addedLaws);
        result.put("addedArticles", addedArticles);
        result.put("deletedLaws", toDelete);
        result.put("deletedArticles", deletedArticles);
        result.put("repairedLaws", repairedLaws);
        result.put("repairedArticles", repairedArticles);
        result.put("deleteSkippedLaws", deleteSkipped);
        result.put("scheduleSkippedLaws", scheduleSkipped);
        result.put("noTreeLaws", noTreeLaws);
        result.put("failedLaws", failedLaws);
        result.put("fill", fill);
        result.put("durationMs", cost);
        result.put("message", lastResult);
        log.info("{}（耗时 {} ms）", lastResult, cost);
        return result;
    }

    /* ================================================================== 发现阶段 */

    /**
     * 多关键词检索官网，收集「中央层面 + 标题劳动相关」的法规（按标题去重）。
     * 任一关键词检索（含重试）失败即抛异常，由调用方中止同步（不改库）。
     */
    private Map<String, TargetLaw> discoverTargets() {
        Map<String, TargetLaw> targets = new LinkedHashMap<>();
        for (String kw : SEARCH_KEYWORDS) {
            int page = 1;
            int total = -1;
            while (page <= MAX_PAGES_PER_KEYWORD) {
                JsonNode resp = fetchSearchOnce(kw, page);
                if (resp == null) {
                    throw new IllegalStateException("关键词「" + kw + "」第 " + page + " 页检索失败");
                }
                if (total < 0) {
                    total = resp.path("total").asInt(0);
                }
                JsonNode rows = resp.path("rows");
                if (!rows.isArray() || rows.size() == 0) {
                    break;
                }
                for (JsonNode row : rows) {
                    String category = row.path("flxz").asText("");
                    String title = cleanTitle(row.path("title").asText(""));
                    String bbbs = row.path("bbbs").asText("");
                    if (bbbs.isEmpty() || !isAllowedCategory(category) || !isRelevantTitle(title)
                            || !isNewbieLaw(title)) {
                        continue;
                    }
                    targets.putIfAbsent(title, new TargetLaw(title, bbbs, category));
                }
                if (page * PAGE_SIZE >= total) {
                    break;
                }
                page++;
            }
            log.info("关键词「{}」检索完成：官网累计 {} 部劳动相关法规", kw, targets.size());
        }
        return targets;
    }

    /** 单次搜索请求（失败重试 1 次，仍失败返回 null） */
    private JsonNode fetchSearchOnce(String keyword, int pageNum) {
        for (int attempt = 1; attempt <= 2; attempt++) {
            try {
                return httpPost(SEARCH_URL, searchBody(keyword, pageNum));
            } catch (Exception e) {
                log.warn("搜索失败(第 {} 次): 关键词={}, 页={}, {}", attempt, keyword, pageNum, e.getMessage());
                if (attempt < 2) {
                    sleepQuietly(3000L);
                }
            }
        }
        return null;
    }

    /** 构造搜索请求体 */
    private String searchBody(String keyword, int pageNum) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("searchRange", 1);
        body.put("sxrq", new ArrayList<>());
        body.put("gbrq", new ArrayList<>());
        body.put("sxx", new ArrayList<>());
        body.put("searchType", 1);
        body.put("xgzlSearch", false);
        body.put("searchContent", keyword);
        body.put("pageSize", PAGE_SIZE);
        body.put("pageNum", pageNum);
        return JsonUtil.toJson(body);
    }

    /** 发现结果可信度校验（防官网限流/风控导致不完整目标集合进而误删） */
    private boolean targetsLookSane(Map<String, TargetLaw> targets) {
        if (targets == null || targets.size() < 10) {
            return false;
        }
        for (String must : MUST_HAVE_LAWS) {
            if (!targets.containsKey(must)) {
                return false;
            }
        }
        return true;
    }

    /** 官网法规分类是否在收录范围（中央层面） */
    static boolean isAllowedCategory(String category) {
        return category != null && ALLOWED_CATEGORIES.contains(category);
    }

    /** 是否在「职场新人法规白名单」内（22 部核心法规） */
    static boolean isNewbieLaw(String title) {
        return title != null && NEWBIE_LAWS.contains(title);
    }

    /** 清洗后的标题是否属于劳动相关（标题包含任一过滤词，且不含排除词） */
    static boolean isRelevantTitle(String title) {
        if (title == null || title.isEmpty()) {
            return false;
        }
        for (String ex : EXCLUDE_TITLE_WORDS) {
            if (title.contains(ex)) {
                return false;
            }
        }
        for (String w : RELEVANT_TITLE_WORDS) {
            if (title.contains(w)) {
                return true;
            }
        }
        return false;
    }

    /** 清洗标题：去高亮标签、去书名号、去全角括号、去首尾空白 */
    private String cleanTitle(String title) {
        return title.replaceAll("<[^>]+>", "")
                .replace("《", "").replace("》", "")
                .replace("（", "").replace("）", "")
                .trim();
    }

    /* ================================================================== 新增单部法规 */

    /**
     * 抓官网详情，解析目录树，写入条文骨架（正文为空）。
     *
     * @return 写入的条文数；官网无目录树返回 0
     */
    private int addNewLaw(TargetLaw t) throws Exception {
        JsonNode detail = httpGet(DETAIL_URL + "?bbbs=" + java.net.URLEncoder.encode(t.bbbs, "UTF-8"));
        JsonNode data = detail.path("data");
        if (data.isMissingNode()) {
            throw new IllegalStateException("详情数据缺失");
        }
        LocalDate effectiveDate = DateUtil.parseDate(data.path("sxrq").asText(""));
        JsonNode tree = data.path("content");
        List<LawArticle> articles = new ArrayList<>();
        collectArticles(tree, null, null, t.title, effectiveDate, t.bbbs, articles);
        if (articles.isEmpty()) {
            log.info("新增候选「{}」官网无目录树，暂不入库（{}）", t.title, t.category);
            return 0;
        }
        sortByArticleNo(articles);
        for (LawArticle a : articles) {
            lawDao.upsert(a);
        }
        log.info("镜像同步新增法规: {}（{} 条骨架，{}）", t.title, articles.size(), t.category);
        return articles.size();
    }

    /** 按条号自然顺序排序，保证首次插入时顺序稳定 */
    private void sortByArticleNo(List<LawArticle> articles) {
        articles.sort(Comparator.comparingInt(a -> StringUtil.parseArticleNo(a.getArticleNo())));
    }

    /**
     * 已有法规：拉官网目录树与库内条号比对，把缺失的条号按骨架插入（正文留空，由补正文步骤回填）。
     *
     * <p>解决「某条被删除 → 点同步 → 提示同步成功但缺的那条回不来」：官网有的条号应当补回来，
     * 已有条目的正文/标题/分类依旧不动。</p>
     *
     * @return 补回的条号列表（无缺失返回空列表）
     */
    private List<String> repairMissingArticles(TargetLaw t, Set<String> existingNos) throws Exception {
        sleepQuietly(REQUEST_INTERVAL_MS);
        JsonNode detail = httpGet(DETAIL_URL + "?bbbs=" + java.net.URLEncoder.encode(t.bbbs, "UTF-8"));
        JsonNode data = detail.path("data");
        if (data.isMissingNode()) {
            return new ArrayList<>();
        }
        LocalDate effectiveDate = DateUtil.parseDate(data.path("sxrq").asText(""));
        List<LawArticle> official = new ArrayList<>();
        collectArticles(data.path("content"), null, null, t.title, effectiveDate, t.bbbs, official);
        List<LawArticle> missing = missingArticles(official, existingNos);
        List<String> nos = new ArrayList<>();
        for (LawArticle a : missing) {
            lawDao.upsert(a);
            nos.add(a.getArticleNo());
        }
        if (!nos.isEmpty()) {
            log.info("镜像同步补回缺失条文: {}（{} 条：{}）", t.title, nos.size(), String.join("、", nos));
        }
        return nos;
    }

    /** 官网目录树中「本库该法规还没有的条号」列表（包级可见便于单测） */
    List<LawArticle> missingArticles(List<LawArticle> official, Set<String> existingNos) {
        List<LawArticle> missing = new ArrayList<>();
        if (official == null) {
            return missing;
        }
        Set<String> have = existingNos == null ? new HashSet<>() : existingNos;
        for (LawArticle a : official) {
            if (!have.contains(a.getArticleNo())) {
                missing.add(a);
            }
        }
        return missing;
    }

    /** 删除前整表备份（MySQL DDL 会隐式提交，故不放在事务里） */
    private void backupTable() {
        JdbcExecutor.update(null, "DROP TABLE IF EXISTS " + BACKUP_TABLE);
        JdbcExecutor.update(null, "CREATE TABLE " + BACKUP_TABLE + " AS SELECT * FROM law_article");
    }

    private static void sleepQuietly(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /* ================================================================== 目录树解析 */

    /**
     * 递归遍历目录树，收集「第X条」条文节点。
     *
     * @param node     当前树节点
     * @param chapter  当前章名
     * @param section  当前节名
     * @param lawName  法规名
     * @param effectiveDate 施行日期
     * @param sourceId 官网 bbbs
     * @param out      收集结果
     */
    void collectArticles(JsonNode node, String chapter, String section,
                         String lawName, LocalDate effectiveDate, String sourceId,
                         List<LawArticle> out) {
        if (node == null || node.isMissingNode()) {
            return;
        }
        String title = node.path("title").asText("");

        // 官网目录树里的章/节标题带名称，如「第一章 总则」「第一节 一般规定」，
        // 故不能写成 ^第.+章$（会匹配不到，导致 title / category 全面失真）
        if (title.matches("^第[一二三四五六七八九十百零〇两]+章(\\s.*)?$")) {
            chapter = title;
            section = null;
        } else if (title.matches("^第[一二三四五六七八九十百零〇两]+节(\\s.*)?$")) {
            section = title;
        } else if (ARTICLE_NO_PATTERN.matcher(title).matches()) {
            // 条文节点
            LawArticle a = new LawArticle();
            a.setLawName(lawName);
            a.setArticleNo(title);
            a.setTitle(buildChapterTitle(chapter, section));
            a.setCategory(inferCategory(buildChapterTitle(chapter, section) + " " + lawName));
            a.setEffectiveDate(effectiveDate);
            a.setSource(SOURCE);
            a.setSourceId(sourceId);
            a.setContent(null);
            a.setKeywords(null);
            // created_at / updated_at 由 upsert 显式写入，必须非空
            a.setCreatedAt(java.time.LocalDateTime.now());
            a.setUpdatedAt(a.getCreatedAt());
            out.add(a);
        }

        JsonNode children = node.path("children");
        if (children.isArray()) {
            for (JsonNode child : children) {
                collectArticles(child, chapter, section, lawName, effectiveDate, sourceId, out);
            }
        }
    }

    /** 拼章节标题：「第五章 特别规定」+「第一节 集体合同」→「第五章 特别规定 · 第一节 集体合同」 */
    private String buildChapterTitle(String chapter, String section) {
        if (chapter == null && section == null) {
            return null;
        }
        if (section == null) {
            return chapter;
        }
        if (chapter == null) {
            return section;
        }
        return chapter + " · " + section;
    }

    /* ================================================================== 分类推断 */

    /** 按章节名 / 法规名推断职场分类 */
    private String inferCategory(String text) {
        if (text == null) {
            return "其他";
        }
        if (containsAny(text, "劳动合同", "订立", "集体合同", "劳务派遣", "非全日制", "竞业限制")) {
            return "劳动合同";
        }
        if (containsAny(text, "工资", "报酬", "最低工资", "支付")) {
            return "劳动报酬";
        }
        if (containsAny(text, "工时", "休息", "休假", "年假", "加班", "工作时间")) {
            return "工作时间与休息休假";
        }
        if (containsAny(text, "社会保险", "社保", "工伤", "失业", "生育", "养老", "医疗")) {
            return "社会保险";
        }
        if (containsAny(text, "解除", "终止", "经济补偿", "赔偿")) {
            return "解除与终止";
        }
        if (containsAny(text, "竞业", "保密")) {
            return "保密与竞业限制";
        }
        return "其他";
    }

    private boolean containsAny(String text, String... keys) {
        for (String k : keys) {
            if (text.contains(k)) {
                return true;
            }
        }
        return false;
    }

    /* ================================================================== HTTP 底层 */

    private JsonNode httpGet(String url) throws Exception {
        return request(url, null, "GET", 0);
    }

    private JsonNode httpPost(String url, String bodyJson) throws Exception {
        return request(url, bodyJson, "POST", 0);
    }

    /**
     * 发起请求并解析 JSON，带限流重试。
     *
     * <p>官网在高频访问时会返回 307 重定向（跳验证页），此时不跟随重定向，
     * 而是等待后重试原请求，最多 6 次，避免「重定向循环 20 次」异常。</p>
     */
    private JsonNode request(String url, String body, String method, int retry) throws Exception {
        HttpURLConnection conn = open(url);
        conn.setRequestMethod(method);
        conn.setInstanceFollowRedirects(false);
        if (body != null) {
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json;charset=UTF-8");
            try (OutputStream os = conn.getOutputStream()) {
                os.write(body.getBytes(StandardCharsets.UTF_8));
            }
        }
        int code = conn.getResponseCode();
        if (code >= 300 && code < 400) {
            conn.disconnect();
            if (retry < 6) {
                long wait = 2000L * (retry + 1);
                log.warn("官网返回 {}，疑似限流，{} 秒后重试（第 {} 次）", code, wait / 1000, retry + 1);
                Thread.sleep(wait);
                return request(url, body, method, retry + 1);
            }
            throw new IllegalStateException("官网持续重定向（疑似限流），已放弃: " + code);
        }
        return readJson(conn);
    }

    private HttpURLConnection open(String url) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        conn.setConnectTimeout(15000);
        conn.setReadTimeout(20000);
        conn.setRequestProperty("User-Agent",
                "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Safari/537.36");
        conn.setRequestProperty("Accept", "application/json, text/plain, */*");
        conn.setRequestProperty("Referer", BASE + "/");
        conn.setRequestProperty("Origin", BASE);
        return conn;
    }

    private JsonNode readJson(HttpURLConnection conn) throws Exception {
        int code = conn.getResponseCode();
        try (BufferedReader br = new BufferedReader(new InputStreamReader(
                code >= 400 ? conn.getErrorStream() : conn.getInputStream(), StandardCharsets.UTF_8))) {
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = br.readLine()) != null) {
                sb.append(line);
            }
            // 请求间隔，避免限流
            Thread.sleep(REQUEST_INTERVAL_MS);
            if (code >= 400) {
                log.warn("官网接口返回 {}: {}", code, sb);
                throw new IllegalStateException("官网接口返回 " + code);
            }
            String body = sb.toString();
            if (body.trim().isEmpty()) {
                throw new IllegalStateException("官网接口返回空响应");
            }
            return JsonUtil.mapper().readTree(body);
        }
    }

    /** 信任所有 HTTPS 证书（官网证书链在部分环境不完整） */
    private static void trustAllHttps() {
        try {
            TrustManager[] trustAll = new TrustManager[]{new X509TrustManager() {
                @Override
                public void checkClientTrusted(X509Certificate[] chain, String authType) {
                }

                @Override
                public void checkServerTrusted(X509Certificate[] chain, String authType) {
                }

                @Override
                public X509Certificate[] getAcceptedIssuers() {
                    return new X509Certificate[0];
                }
            }};
            SSLContext sc = SSLContext.getInstance("TLS");
            sc.init(null, trustAll, new SecureRandom());
            HttpsURLConnection.setDefaultSSLSocketFactory(sc.getSocketFactory());
            HttpsURLConnection.setDefaultHostnameVerifier((hostname, session) -> true);
        } catch (Exception e) {
            log.warn("宽松 SSL 校验设置失败（不影响 HTTP 抓取）", e);
        }
    }
}
