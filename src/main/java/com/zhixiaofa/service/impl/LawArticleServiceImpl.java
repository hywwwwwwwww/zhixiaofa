package com.zhixiaofa.service.impl;

import com.zhixiaofa.common.PageResult;
import com.zhixiaofa.common.ResultCode;
import com.zhixiaofa.dao.LawArticleDao;
import com.zhixiaofa.dao.impl.LawArticleDaoImpl;
import com.zhixiaofa.exception.BizException;
import com.zhixiaofa.model.LawArticle;
import com.zhixiaofa.service.LawArticleService;
import com.zhixiaofa.util.DateUtil;
import com.zhixiaofa.util.StringUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 法条业务实现。
 *
 * <p>关键词检索优先走 MySQL 的 ngram 全文索引（{@code MATCH ... AGAINST}），
 * 相比 {@code LIKE '%关键词%'} 不会退化成全表扫描，这是本项目索引优化的一个落点。</p>
 *
 * @author 职小法小组
 * @version 1.0
 */
public class LawArticleServiceImpl implements LawArticleService {

    private static final Logger log = LoggerFactory.getLogger(LawArticleServiceImpl.class);

    /** 预设的职场分类及其业务展示顺序（实际下拉只展示库中真正有法条的分类） */
    private static final List<String> CATEGORIES = List.of(
            "劳动合同", "劳动报酬", "工作时间与休息休假", "社会保险", "解除与终止", "保密与竞业限制", "其他");

    /** 手工录入的来源标识（与自动同步的 flk_npc 区分；source 列非空） */
    private static final String SOURCE_MANUAL = "manual";

    private final LawArticleDao lawDao;

    /* ---------------- 构造器注入（便于单元测试注入 Mock DAO） ---------------- */

    /** 生产环境使用：装配各 Dao 的 JDBC 实现 */
    public LawArticleServiceImpl() {
        this(new LawArticleDaoImpl());
    }

    /**
     * 测试 / 依赖注入使用：由外部传入 Dao 实现，便于用 Mockito 打桩。
     *
     * @param lawDao lawDao
     */
    public LawArticleServiceImpl(LawArticleDao lawDao) {
        this.lawDao = lawDao;
    }

    @Override
    public PageResult<LawArticle> page(String keyword, String category, String lawName, int pageNum, int pageSize) {
        pageNum = Math.max(1, pageNum);
        pageSize = pageSize < 1 ? 10 : Math.min(pageSize, 100);
        // 用户输入的是「38条 / 第38条 / 第三十八条」这类纯条号查询时，精确按条号匹配，
        // 不再走全文检索（实测全文检索「第三十八条」会把其它提到该条号的条文排到前面）
        String articleNo = articleNoFromKeyword(keyword);
        if (articleNo != null) {
            long noTotal = lawDao.countByArticleNo(lawName, articleNo);
            if (noTotal == 0) {
                return PageResult.empty(pageNum, pageSize);
            }
            return PageResult.of(lawDao.findByArticleNo(lawName, articleNo, (pageNum - 1) * pageSize, pageSize),
                    noTotal, pageNum, pageSize);
        }
        long total = lawDao.countByCondition(keyword, category, lawName);
        if (total == 0) {
            return PageResult.empty(pageNum, pageSize);
        }
        return PageResult.of(lawDao.findByCondition(keyword, category, lawName, (pageNum - 1) * pageSize, pageSize),
                total, pageNum, pageSize);
    }

    /** 纯条号查询解析：「38条 / 第38条 / 第三十八条」→「第三十八条」；不是纯条号返回 null */
    static String articleNoFromKeyword(String keyword) {
        String k = keyword == null ? "" : keyword.trim();
        if (k.isEmpty()) {
            return null;
        }
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("^第?\\s*([0-9]{1,3}|[一二三四五六七八九十百零〇两]+)\\s*条$").matcher(k);
        if (!m.matches()) {
            return null;
        }
        String body = m.group(1);
        if (body.matches("[0-9]{1,3}")) {
            int n = Integer.parseInt(body);
            if (n < 1 || n > 999) {
                return null;
            }
            return "第" + toChineseNumber(n) + "条";
        }
        return "第" + body + "条";
    }

    /** 阿拉伯数字 1~999 → 中文条号数字（38→三十八，105→一百零五，110→一百一十） */
    static String toChineseNumber(int n) {
        String[] d = {"零", "一", "二", "三", "四", "五", "六", "七", "八", "九"};
        if (n < 10) {
            return d[n];
        }
        if (n < 20) {
            return "十" + (n % 10 == 0 ? "" : d[n % 10]);
        }
        if (n < 100) {
            return d[n / 10] + "十" + (n % 10 == 0 ? "" : d[n % 10]);
        }
        int h = n / 100;
        int r = n % 100;
        StringBuilder sb = new StringBuilder(d[h]).append("百");
        if (r == 0) {
            return sb.toString();
        }
        if (r < 10) {
            return sb.append("零").append(d[r]).toString();
        }
        if (r < 20) {
            return sb.append("一十").append(r % 10 == 0 ? "" : d[r % 10]).toString();
        }
        return sb.append(d[r / 10]).append("十").append(r % 10 == 0 ? "" : d[r % 10]).toString();
    }

    @Override
    public LawArticle getById(Long id) {
        LawArticle article = lawDao.findById(id);
        if (article == null) {
            throw new BizException(ResultCode.DATA_NOT_FOUND, "法条不存在");
        }
        return article;
    }

    @Override
    public List<LawArticle> related(Long id, int limit) {
        LawArticle cur = lawDao.findById(id);
        if (cur == null) {
            throw new BizException(ResultCode.DATA_NOT_FOUND, "法条不存在");
        }
        int want = limit < 1 ? 2 : Math.min(limit, 5);
        Set<Long> used = new HashSet<>();
        used.add(cur.getId());
        List<LawArticle> out = new ArrayList<>();
        String lawName = cur.getLawName();

        // ① 主题词：取 keywords 里的业务词（过滤「第X条」条号本身）+ 非章节标题，如第十九条 → 试用期/期限/六个月/一个月/试用期期限
        List<String> terms = new ArrayList<>();
        String kw = cur.getKeywords() == null ? "" : cur.getKeywords();
        for (String t : kw.split("[\\s,，、;；/|]+")) {
            String s = t.trim();
            if (s.length() >= 2 && !s.matches("第[一二三四五六七八九十百零〇两\\d]+条") && !terms.contains(s)) {
                terms.add(s);
            }
        }
        String title = cur.getTitle() == null ? "" : cur.getTitle().trim();
        if (title.length() >= 2 && title.length() <= 20
                && !title.matches("第[一二三四五六七八九十百零〇两\\d]+[章节].*") && !terms.contains(title)) {
            terms.add(title);
        }
        if (!terms.isEmpty()) {
            String queryText = String.join(" ", terms);
            String topic = terms.get(0);
            for (LawArticle r : lawDao.findRelatedByText(lawName, cur.getId(), queryText, topic, want * 2)) {
                if (r != null && r.getId() != null && used.add(r.getId())) {
                    out.add(r);
                    if (out.size() >= want) {
                        break;
                    }
                }
            }
        }
        // ② 不足时用同一法规内条号距离最近的相邻条文补位
        if (out.size() < want) {
            final int curSeq = cur.getSeq() == null ? Integer.MAX_VALUE : cur.getSeq();
            List<LawArticle> sameLaw = new ArrayList<>(lawDao.findByCondition(null, null, lawName, 0, 200));
            sameLaw.sort(new Comparator<LawArticle>() {
                @Override
                public int compare(LawArticle a, LawArticle b) {
                    int da = a.getSeq() == null ? Integer.MAX_VALUE : Math.abs(a.getSeq() - curSeq);
                    int db = b.getSeq() == null ? Integer.MAX_VALUE : Math.abs(b.getSeq() - curSeq);
                    return da != db ? Integer.compare(da, db) : Long.compare(a.getId(), b.getId());
                }
            });
            for (LawArticle a : sameLaw) {
                if (a != null && a.getId() != null && used.add(a.getId())) {
                    out.add(a);
                    if (out.size() >= want) {
                        break;
                    }
                }
            }
        }
        // ③ 按法律内序号正序展示（如第十九条 → 第二十条、第八十三条）
        out.sort(new Comparator<LawArticle>() {
            @Override
            public int compare(LawArticle a, LawArticle b) {
                int sa = a.getSeq() == null ? Integer.MAX_VALUE : a.getSeq();
                int sb = b.getSeq() == null ? Integer.MAX_VALUE : b.getSeq();
                return sa != sb ? Integer.compare(sa, sb) : Long.compare(a.getId(), b.getId());
            }
        });
        return out;
    }

    @Override
    public List<LawArticle> listByIds(List<Long> ids) {
        return ids == null || ids.isEmpty() ? new ArrayList<>() : lawDao.findByIds(ids);
    }

    @Override
    public List<String> listCategories() {
        // 返回**完整的预设分类清单**（按业务顺序），而不是「只返回库中有法条的分类」。
        //   · 保留空分类：与本项目原有行为一致（筛选下拉一直是全量），
        //     下拉里能看到完整的 7 个业务分类维度；
        //   · 库中若出现预设之外的分类，追加到末尾，避免丢数据。
        // 注：此写法**有意偏离**源项目（源项目会隐藏空分类，实测会让
        //     「工作时间与休息休假」这类暂无数据的分类从下拉里消失，容易被误判为「分类变少了」）。
        List<String> result = new ArrayList<>(CATEGORIES);
        for (String c : lawDao.listCategories()) {
            if (!result.contains(c)) {
                result.add(c);
            }
        }
        return result;
    }

    @Override
    public List<String> listLawNames() {
        return lawDao.listLawNames();
    }

    @Override
    public int recomputeSeq() {
        int total = 0;
        for (String lawName : lawDao.listLawNames()) {
            total += recomputeSeqForLaw(lawName);
        }
        log.info("重算法条序号完成，共 {} 条", total);
        return total;
    }

    /**
     * 只重排某一部法律的「法律内序号」，返回处理的条数。
     *
     * <p>新增法条后自动调用，保证列表始终按条号顺序展示，无需人工干预。</p>
     */
    private int recomputeSeqForLaw(String lawName) {
        if (StringUtil.isEmpty(lawName)) {
            return 0;
        }
        // 取该法律的全部法条（上限放宽到 1 万条，足够覆盖单部法律）
        List<LawArticle> list = lawDao.findByCondition(null, null, lawName, 0, 10000);
        if (list.isEmpty()) {
            return 0;
        }
        // 按条号的中文数字排序：第一条、第二条 … 第十条 … 第九十八条
        list.sort(Comparator.comparingInt(a -> StringUtil.parseArticleNo(a.getArticleNo())));
        int seq = 1;
        for (LawArticle a : list) {
            lawDao.updateSeq(a.getId(), seq++);
        }
        return list.size();
    }

    @Override
    public LawArticle create(LawArticle article) {
        validate(article);
        // source 是 NOT NULL 列：手工录入统一标 manual。
        // 注意：表单不传该字段时若原样带 NULL 进 INSERT，会绕过列默认值直接触发非空约束报错。
        if (StringUtil.isEmpty(article.getSource())) {
            article.setSource(SOURCE_MANUAL);
        }
        LocalDateTime now = DateUtil.now();
        article.setCreatedAt(now);
        article.setUpdatedAt(now);
        Long id = lawDao.insert(article);
        article.setId(id);
        // 新增后自动重排该法律的顺序号（新条目 seq 为空，不重排会排到最前面）
        recomputeSeqForLaw(article.getLawName());
        log.info("新增法条: id={}, {} {}", id, article.getLawName(), article.getArticleNo());
        return article;
    }

    @Override
    public LawArticle update(Long id, LawArticle article) {
        LawArticle old = getById(id);
        validate(article);
        article.setId(id);
        // 以下三个字段不由前端表单维护，必须沿用原值：
        //   source     —— 非空列，写空会触发约束报错
        //   created_at —— 非空列，写空同样报错
        //   seq        —— 系统维护的顺序号，写空会让该条排到最前面
        if (StringUtil.isEmpty(article.getSource())) {
            article.setSource(old.getSource());
        }
        article.setCreatedAt(old.getCreatedAt());
        article.setSeq(old.getSeq());
        article.setUpdatedAt(DateUtil.now());
        lawDao.update(article);
        // 条号可能被改动过，重排该法律的顺序号
        recomputeSeqForLaw(article.getLawName());
        return lawDao.findById(id);
    }

    @Override
    public void delete(Long id) {
        getById(id);
        lawDao.deleteById(id);
        log.info("删除法条: id={}", id);
    }

    @Override
    public List<Map<String, Object>> categoryStats() {
        return lawDao.countGroupByCategory();
    }

    /** 必填校验：法规名称、条号、正文缺一不可 */
    private void validate(LawArticle a) {
        if (StringUtil.isEmpty(a.getLawName())) {
            throw new BizException(ResultCode.PARAM_ERROR, "法规名称不能为空");
        }
        if (StringUtil.isEmpty(a.getArticleNo())) {
            throw new BizException(ResultCode.PARAM_ERROR, "条号不能为空");
        }
        if (StringUtil.isEmpty(a.getContent())) {
            throw new BizException(ResultCode.PARAM_ERROR, "条文正文不能为空");
        }
        if (StringUtil.isEmpty(a.getCategory())) {
            a.setCategory("其他");
        }
    }
}
