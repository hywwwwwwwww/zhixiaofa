package com.zhixiaofa.service;

import com.zhixiaofa.common.PageResult;
import com.zhixiaofa.model.QaRecord;

import java.util.List;
import java.util.Map;

/**
 * 智能法律问答业务接口。
 *
 * @author 职小法小组
 * @version 1.0
 */
public interface QaService {

    /**
     * 提交一次法律咨询：检索相关法条 → 生成结构化回答 → 同一事务写入问答记录与法条引用。
     *
     * @param userId   提问用户
     * @param question 问题
     * @param category 分类（可空，由系统按关键词推断）
     * @return 已生成的问答记录（含引用法条）
     */
    QaRecord ask(Long userId, String question, String category);

    /**
     * 提交一次法律咨询（支持多轮上下文）。
     *
     * @param userId         提问用户
     * @param question       问题
     * @param category       分类（可空，系统推断）
     * @param conversationId 对话 ID（可空：空则开启新对话，由后端生成并随返回值返回）
     * @return 已生成的问答记录（含引用法条与 conversationId）
     */
    QaRecord ask(Long userId, String question, String category, String conversationId);

    /** 某用户的问答分页 */
    PageResult<QaRecord> myPage(Long userId, int pageNum, int pageSize);

    /** 某用户的问答分页（支持按问题/回答关键词服务端搜索） */
    PageResult<QaRecord> myPage(Long userId, String keyword, int pageNum, int pageSize);

    /** 问答详情（含引用法条、是否已收藏） */
    /**
     * 问答详情（仅本人或管理员可读；非本人一律按「不存在」处理，避免按 ID 探测他人记录）
     *
     * @param id            问答 ID
     * @param currentUserId 当前登录用户 ID
     * @param admin         是否管理员
     */
    QaRecord detail(Long id, Long currentUserId, boolean admin);

    /** 后台问答分页 */
    PageResult<QaRecord> page(String keyword, String category, Integer status, int pageNum, int pageSize);

    /** 后台问答分页（支持列头排序） */
    PageResult<QaRecord> page(String keyword, String category, Integer status, int pageNum, int pageSize, String sortName, String sortOrder);

    /** 点赞 */
    void like(Long id, Long userId);

    /** 后台补充 / 修改回答 */
    QaRecord answer(Long id, String answer);

    /** 删除（仅本人或管理员） */
    void delete(Long id, Long operatorId, boolean admin);

    /** 每日提问量统计 */
    List<Map<String, Object>> dailyStats(int days);

    /** 问题分类分布统计 */
    List<Map<String, Object>> categoryStats();

    /** 热门问题榜 */
    List<Map<String, Object>> hotQuestions(int limit);
}
