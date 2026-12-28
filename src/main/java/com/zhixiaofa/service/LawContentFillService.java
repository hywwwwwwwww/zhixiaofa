package com.zhixiaofa.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.zhixiaofa.dao.LawArticleDao;
import com.zhixiaofa.dao.impl.LawArticleDaoImpl;
import com.zhixiaofa.model.LawArticle;
import com.zhixiaofa.util.AiConfig;
import com.zhixiaofa.util.DateUtil;
import com.zhixiaofa.util.JdbcExecutor;
import com.zhixiaofa.util.JsonUtil;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 空正文自动补全服务：用官网全文缓存（{@code backup/law_fetch_result.json}，
 * 由 {@code tools/fetch-law-full.py} 从国家法律法规数据库阅读器提取）填补
 * {@code law_article} 中 {@code content} 为空的条文。
 *
 * <h3>为什么需要它</h3>
 * <p>官网目录接口（search/list、flfgDetails）只返回「条号 + 章节」骨架，不返回条文正文。
 * 当某条法条被删除后又被官网同步重建、或同步引入了新法规时，会 INSERT 出 content 为空的行。
 * 同步完成后调用本服务，把缓存里对应的官网全文补上，避免页面上出现「有标题没内容」的条目。</p>
 *
 * <h3>安全边界</h3>
 * <ul>
 *   <li><b>只补空正文</b>（NULL / 空白）：已有正文一律不覆盖，不碰人工编辑或历史导入的内容；</li>
 *   <li>补之前整表备份到 {@code law_article_bak_autofill}（每次重建），可回滚；</li>
 *   <li>缓存里没有的条文不动，只在结果里列为「待重新抓取」；</li>
 *   <li>不新增行，不改 title / category / seq / source 等字段（只动 content 与 updated_at）。</li>
 * </ul>
 *
 * <p>排版与 {@code fetch-law-full.py} 的 format_official 一致：分项「（一）…」前另起一行，
 * 指定条文（手工摘要曾回填过的 7 条）按款首断行，换行为 {@code \r\n}，与库内官方文档导入版风格一致。</p>
 *
 * @author 职小法小组
 * @version 1.0
 */
public class LawContentFillService {

    private static final Logger log = LoggerFactory.getLogger(LawContentFillService.class);

    private static final LawContentFillService INSTANCE = new LawContentFillService();

    /** 官网全文缓存（相对项目根） */
    static final String CACHE_REL_PATH = "backup/law_fetch_result.json";

    /** 补全前的整表备份表名 */
    static final String BACKUP_TABLE = "law_article_bak_autofill";

    /** 分项编号前的换行：：（一）…；（二）… */
    private static final Pattern ITEM_BREAK =
            Pattern.compile("(?<=[：；])(（[一二三四五六七八九十百]+）)");

    /**
     * 需要按款首断行的条文（键为「法规名\u0001条号」）：这些是当初手工精编摘要被官网全文替换的 7 条，
     * 款之间的句号处需要补换行才能还原官方文档版式；其余条文由通用规则（分项换行）处理。
     */
    private static final Map<String, List<String>> PARA_BREAKS = new HashMap<>();

    static {
        put("中华人民共和国劳动争议调解仲裁法", "第二十七条",
                "前款规定的仲裁时效", "因不可抗力或者有其他正当理由", "劳动关系存续期间因拖欠劳动报酬");
        put("中华人民共和国劳动合同法", "第十九条",
                "同一用人单位与同一劳动者", "以完成一定工作任务为期限", "试用期包含在劳动合同期限内");
        put("中华人民共和国劳动合同法", "第二十三条", "对负有保密义务的劳动者");
        put("中华人民共和国劳动合同法", "第三十八条", "用人单位以暴力、威胁或者非法限制");
        put("中华人民共和国劳动合同法", "第四十七条", "劳动者月工资高于", "本条所称月工资");
        put("中华人民共和国社会保险法", "第五十八条", "自愿参加社会保险", "国家建立全国统一的");
    }

    private static void put(String law, String no, String... breaks) {
        PARA_BREAKS.put(law + "\u0001" + no, Arrays.asList(breaks));
    }

    private final LawArticleDao lawDao;
    private final File cacheFile;
    private final Object lock = new Object();

    /** 生产环境使用：默认 DAO 与项目根下的缓存文件 */
    public LawContentFillService() {
        this(new LawArticleDaoImpl(), new File(AiConfig.projectRoot(), CACHE_REL_PATH));
    }

    /** 测试 / 依赖注入使用 */
    public LawContentFillService(LawArticleDao lawDao, File cacheFile) {
        this.lawDao = lawDao;
        this.cacheFile = cacheFile;
    }

    public static LawContentFillService getInstance() {
        return INSTANCE;
    }

    /**
     * 扫描全表，把空正文的条文用官网全文缓存补上。
     *
     * @return 结果摘要（checked / missing / filled / stillBlank / unfillable / message 等，供接口与同步状态展示）
     */
    public Map<String, Object> fillMissing() {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("checked", false);
        result.put("missing", 0);
        result.put("filled", 0);
        result.put("stillBlank", 0);
        result.put("unfillable", new ArrayList<String>());
        if (cacheFile == null || !cacheFile.isFile()) {
            result.put("message", "正文补全：跳过（未找到官网全文缓存 " + CACHE_REL_PATH + "）");
            return result;
        }
        synchronized (lock) {
            result.put("checked", true);
            JsonNode root;
            try {
                root = JsonUtil.mapper().readTree(cacheFile);
            } catch (Exception e) {
                log.warn("正文补全：读取官网全文缓存失败: {}", e.getMessage());
                result.put("message", "正文补全：读取缓存失败（" + e.getMessage() + "）");
                return result;
            }

            List<LawArticle> blanks = new ArrayList<>();
            for (LawArticle a : lawDao.findAll()) {
                if (isBlank(a.getContent())) {
                    blanks.add(a);
                }
            }
            result.put("missing", blanks.size());
            if (blanks.isEmpty()) {
                result.put("message", "正文补全：无空正文，无需处理");
                return result;
            }

            List<LawArticle> toFill = new ArrayList<>();
            List<String> toFillText = new ArrayList<>();
            List<String> unfillable = new ArrayList<>();
            for (LawArticle a : blanks) {
                String text = cacheText(root, a.getLawName(), a.getArticleNo());
                if (isBlank(text)) {
                    unfillable.add(a.getLawName() + " " + a.getArticleNo());
                } else {
                    toFill.add(a);
                    toFillText.add(text);
                }
            }
            result.put("unfillable", unfillable);
            if (toFill.isEmpty()) {
                result.put("stillBlank", blanks.size());
                result.put("message", String.format(
                        "正文补全：发现 %d 条空正文，但均不在官网全文缓存中（需重新抓取或走文档导入）", blanks.size()));
                return result;
            }

            try {
                backupTable();
            } catch (Exception e) {
                log.warn("正文补全：备份 law_article 失败，已中止回填", e);
                result.put("stillBlank", blanks.size());
                result.put("message", "正文补全：备份失败，已中止（" + e.getMessage() + "）");
                return result;
            }

            int filled = 0;
            List<String> filledItems = new ArrayList<>();
            for (int i = 0; i < toFill.size(); i++) {
                LawArticle a = toFill.get(i);
                a.setContent(formatOfficial(a.getLawName(), a.getArticleNo(), toFillText.get(i)));
                a.setUpdatedAt(DateUtil.now());
                try {
                    lawDao.update(a);
                    filled++;
                    filledItems.add(a.getLawName() + " " + a.getArticleNo());
                } catch (Exception e) {
                    log.warn("正文补全：更新失败 {} {}", a.getLawName(), a.getArticleNo(), e);
                }
            }
            result.put("filled", filled);
            result.put("filledItems", filledItems);
            result.put("stillBlank", blanks.size() - filled);
            StringBuilder msg = new StringBuilder("正文补全：发现 ").append(blanks.size())
                    .append(" 条空正文，已从官网全文缓存回填 ").append(filled).append(" 条");
            int remain = blanks.size() - filled;
            if (remain > 0) {
                msg.append("，仍有 ").append(remain).append(" 条待补");
                if (!unfillable.isEmpty()) {
                    msg.append("（其中 ").append(unfillable.size()).append(" 条不在缓存中）");
                }
            }
            String message = msg.toString();
            result.put("message", message);
            log.info("{}{}", message, filledItems.isEmpty() ? "" : "：" + String.join("、", filledItems));
            return result;
        }
    }

    /**
     * 整表备份到 {@link #BACKUP_TABLE}（DDL 在 MySQL 会隐式提交，所以不放在事务里）。
     * 包级可见：单元测试用匿名子类覆盖它，避免测试依赖数据库。
     */
    void backupTable() {
        JdbcExecutor.update(null, "DROP TABLE IF EXISTS " + BACKUP_TABLE);
        JdbcExecutor.update(null, "CREATE TABLE " + BACKUP_TABLE + " AS SELECT * FROM law_article");
    }

    /** 从缓存树里取某部法规某条的官网全文；没有则返回 null */
    private static String cacheText(JsonNode root, String law, String no) {
        if (root == null || law == null || no == null) {
            return null;
        }
        JsonNode item = root.get(law);
        if (item == null || item.isNull()) {
            return null;
        }
        JsonNode arts = item.get("articles");
        if (arts == null || !arts.isObject()) {
            return null;
        }
        JsonNode text = arts.get(no);
        return (text == null || text.isNull()) ? null : text.asText();
    }

    /**
     * 官网提取文本 → 贴近官方文档导入版的排版。
     *
     * @param law  法规名（决定是否走款首断行规则）
     * @param no   条号
     * @param text 提取的纯文本
     * @return 规整空白、分项/分款换行（\r\n）后的正文
     */
    static String formatOfficial(String law, String no, String text) {
        String s = text == null ? "" : text.replaceAll("\\s+", " ").trim();
        s = ITEM_BREAK.matcher(s).replaceAll("\r\n$1");
        List<String> breaks = PARA_BREAKS.get(law + "\u0001" + no);
        if (breaks != null) {
            for (String brk : breaks) {
                s = s.replace("。" + brk, "。\r\n" + brk);
            }
        }
        return s;
    }

    /** 与 fetch-law-full.py 的 norm_cmp 一致：字面量 \n 转空白后去掉所有空白，用于比较 */
    static String normCmp(String s) {
        if (s == null) {
            return "";
        }
        s = s.replace("\\n", " ").replace("\\r", " ").replace("\\t", " ")
                .replace('\u3000', ' ').replace('\u00a0', ' ').replace("\ufeff", "");
        return s.replaceAll("\\s+", "");
    }

    private static boolean isBlank(String s) {
        return s == null || s.replace('\u3000', ' ').trim().isEmpty();
    }
}
