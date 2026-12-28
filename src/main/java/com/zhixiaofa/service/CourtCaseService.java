package com.zhixiaofa.service;

import com.zhixiaofa.common.PageResult;
import com.zhixiaofa.model.CourtCase;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

/**
 * AI 小法庭案件推演业务接口。
 *
 * @author 职小法小组
 * @version 1.0
 */
public interface CourtCaseService {

    /**
     * 提交案件并推演出胜诉概率与赔偿区间。
     *
     * @param userId      提交人
     * @param title       案件标题
     * @param description 案情描述
     * @param caseType    案件类型（可空，由描述推断）
     * @return 含推演结论的案件
     */
    CourtCase evaluate(Long userId, String title, String description, String caseType);

    /**
     * 提交案件并推演（显式传入月工资与工作年限，用于确定性赔偿计算）。
     *
     * @param userId        提交人
     * @param title         案件标题
     * @param description   案情描述
     * @param caseType      案件类型（可空，由描述推断）
     * @param monthlySalary 月工资（元，可空；与 workMonths 同时填写才计算金额）
     * @param workMonths    工作年限（月，可空）
     * @return 含推演结论、赔偿区间与计算明细的案件
     */
    CourtCase evaluate(Long userId, String title, String description, String caseType,
                       BigDecimal monthlySalary, Integer workMonths);

    PageResult<CourtCase> myPage(Long userId, int pageNum, int pageSize);

    PageResult<CourtCase> page(String keyword, String caseType, int pageNum, int pageSize);

    /**
     * 案件详情（仅本人或管理员可读；非本人一律按「不存在」处理，避免按 ID 探测他人案情）
     *
     * @param id         案件 ID
     * @param operatorId 当前登录用户 ID
     * @param admin      是否管理员
     */
    CourtCase getById(Long id, Long operatorId, boolean admin);

    void delete(Long id, Long operatorId, boolean admin);

    /** 案件类型分布 */
    List<Map<String, Object>> typeStats();

    /** 各类案件平均胜诉率 */
    List<Map<String, Object>> probabilityStats();

    /** 每日推演量 */
    List<Map<String, Object>> dailyStats(int days);
}
