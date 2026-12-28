package com.zhixiaofa.model;

import com.fasterxml.jackson.annotation.JsonIgnore;
import java.io.Serializable;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;

/**
 * AI小法庭案件推演记录 实体类，对应数据库表 {@code court_case}。
 *
 * <p>本类为纯 POJO（Model 层），只承载数据，不含任何业务逻辑与 SQL。</p>
 *
 * @author 职小法小组
 * @version 1.0
 */
public class CourtCase implements Serializable {

    private static final long serialVersionUID = 1L;

    /* ---------------- 数据库字段 ---------------- */
    /** 案件主键 */
    private Long id;
    /** 提交用户ID */
    private Long userId;
    /** 案件标题 */
    private String title;
    /** 案情描述 */
    private String description;
    /** 案件类型 */
    private String caseType;
    /** 用户填写的月工资（元，可空：老记录或未填写） */
    private BigDecimal monthlySalary;
    /** 用户填写的工作年限（月，可空） */
    private Integer workMonths;
    /** 胜诉概率(%) */
    private BigDecimal winProbability;
    /** 赔偿下限 */
    private BigDecimal compensationMin;
    /** 赔偿上限 */
    private BigDecimal compensationMax;
    /** 参考类案数量 */
    private Integer similarCount;
    /** 推演结论 */
    private String resultSummary;
    /** 提交时间 */
    private LocalDateTime createdAt;

    /* ---------------- 非数据库字段（关联查询/展示用） ---------------- */
    /** 提交人昵称（关联查询） */
    private String userNickname;

    /* ---------------- 非数据库字段（推演派生参数，按案情确定性重算，不落库） ---------------- */
    /**
     * 赔付金额概率分布的峰值位置（0 ~ 5 的段位；6 段等分区间中 0 为最低段、5 为最高段）。
     * 由案件类型决定：拖欠工资偏区间上沿、加班费偏下沿、违法辞退居中。
     */
    private BigDecimal amountPeak;
    /** 赔付金额概率分布的离散度（sigma，单位：段）；证据越完整越小，分布越集中 */
    private BigDecimal amountSpread;
    /**
     * 胜诉案件中「完全胜诉（全部支持）」的占比（0~1），其余为部分胜诉。
     * 由案件类型基准比例 + 证据完整度修正得出，与胜诉概率一起决定环形图三段占比。
     */
    private BigDecimal fullSupportRatio;
    /** 赔偿计算过程明细（按显式月薪/工龄计算，不落库，详情与推演时重算） */
    private java.util.List<java.util.Map<String, Object>> calcItems;

    public BigDecimal getMonthlySalary() {
        return monthlySalary;
    }

    public void setMonthlySalary(BigDecimal monthlySalary) {
        this.monthlySalary = monthlySalary;
    }

    public Integer getWorkMonths() {
        return workMonths;
    }

    public void setWorkMonths(Integer workMonths) {
        this.workMonths = workMonths;
    }

    public java.util.List<java.util.Map<String, Object>> getCalcItems() {
        return calcItems;
    }

    public void setCalcItems(java.util.List<java.util.Map<String, Object>> calcItems) {
        this.calcItems = calcItems;
    }

    public BigDecimal getFullSupportRatio() {
        return fullSupportRatio;
    }

    public void setFullSupportRatio(BigDecimal fullSupportRatio) {
        this.fullSupportRatio = fullSupportRatio;
    }

    public BigDecimal getAmountPeak() {
        return amountPeak;
    }

    public void setAmountPeak(BigDecimal amountPeak) {
        this.amountPeak = amountPeak;
    }

    public BigDecimal getAmountSpread() {
        return amountSpread;
    }

    public void setAmountSpread(BigDecimal amountSpread) {
        this.amountSpread = amountSpread;
    }

    public Long getId() {
        return id;
    }

    public void setId(Long id) {
        this.id = id;
    }

    public Long getUserId() {
        return userId;
    }

    public void setUserId(Long userId) {
        this.userId = userId;
    }

    public String getTitle() {
        return title;
    }

    public void setTitle(String title) {
        this.title = title;
    }

    public String getDescription() {
        return description;
    }

    public void setDescription(String description) {
        this.description = description;
    }

    public String getCaseType() {
        return caseType;
    }

    public void setCaseType(String caseType) {
        this.caseType = caseType;
    }

    public BigDecimal getWinProbability() {
        return winProbability;
    }

    public void setWinProbability(BigDecimal winProbability) {
        this.winProbability = winProbability;
    }

    public BigDecimal getCompensationMin() {
        return compensationMin;
    }

    public void setCompensationMin(BigDecimal compensationMin) {
        this.compensationMin = compensationMin;
    }

    public BigDecimal getCompensationMax() {
        return compensationMax;
    }

    public void setCompensationMax(BigDecimal compensationMax) {
        this.compensationMax = compensationMax;
    }

    public Integer getSimilarCount() {
        return similarCount;
    }

    public void setSimilarCount(Integer similarCount) {
        this.similarCount = similarCount;
    }

    public String getResultSummary() {
        return resultSummary;
    }

    public void setResultSummary(String resultSummary) {
        this.resultSummary = resultSummary;
    }

    public LocalDateTime getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(LocalDateTime createdAt) {
        this.createdAt = createdAt;
    }

    public String getUserNickname() {
        return userNickname;
    }

    public void setUserNickname(String userNickname) {
        this.userNickname = userNickname;
    }

    @Override
    public String toString() {
        return "CourtCase{" + "id=" + id + ", " + "userId=" + userId + ", " + "title=" + title + ", " + "description=" + description + ", " + "caseType=" + caseType + ", " + "winProbability=" + winProbability + ", " + "compensationMin=" + compensationMin + ", " + "compensationMax=" + compensationMax + ", " + "similarCount=" + similarCount + ", " + "resultSummary=" + resultSummary + ", " + "createdAt=" + createdAt + "}";
    }
}
