package com.zhixiaofa.service.impl;

import com.zhixiaofa.common.PageResult;
import com.zhixiaofa.dao.CourtCaseDao;
import com.zhixiaofa.exception.BizException;
import com.zhixiaofa.model.CourtCase;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * 小法庭业务 CRUD 分支单元测试：补齐推演落库、分页、详情、删除权限与统计透传。
 * （与 {@link CourtCaseServiceImplTest} 的算法边界测试互补）
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("CourtCaseService 业务分支测试")
class CourtCaseServiceImplCrudTest {

    @Mock private CourtCaseDao caseDao;

    private CourtCaseServiceImpl service;

    @BeforeEach
    void setUp() {
        service = new CourtCaseServiceImpl(caseDao);
    }

    private CourtCase caseOf(Long id, Long userId) {
        CourtCase c = new CourtCase();
        c.setId(id);
        c.setUserId(userId);
        c.setTitle("无故辞退");
        return c;
    }

    @Test
    @DisplayName("推演：落库并回填主键、默认标题与结论")
    void evaluatePersists() {
        when(caseDao.insert(any(CourtCase.class))).thenReturn(7L);
        CourtCase c = service.evaluate(1L, null,
                "公司无故把我辞退，没有提前通知也没有支付任何经济补偿，已经工作两年", null);
        assertEquals(7L, c.getId());
        assertNotNull(c.getTitle());
        assertNotNull(c.getCaseType());
        assertNotNull(c.getWinProbability());
        assertTrue(c.getResultSummary().contains("【推演结论】"));
        // H4：不再生成伪随机类案数，结论不再声称「检索到 X 件同类案件」并带模拟声明
        assertEquals(Integer.valueOf(0), c.getSimilarCount());
        assertFalse(c.getResultSummary().contains("同类案件"));
        assertTrue(c.getResultSummary().contains("假设情景模拟，非真实判例统计"));
        verify(caseDao).insert(any(CourtCase.class));
    }

    @Test
    @DisplayName("字段长度：超长标题与超长案情描述返回明确业务提示")
    void evaluateRejectsOverlongInput() {
        assertThrows(BizException.class, () -> service.evaluate(1L, "标".repeat(101),
                "公司无故把我辞退，没有提前通知也没有支付任何经济补偿", "违法辞退"));
        assertThrows(BizException.class, () -> service.evaluate(1L, null,
                "辞".repeat(10001), "违法辞退"));
    }

    @Test
    @DisplayName("推演：显式月薪/工龄写入记录并返回计算明细；只填一项被拒绝")
    void evaluateWithSalaryAndMonths() {
        when(caseDao.insert(any(CourtCase.class))).thenReturn(9L);
        CourtCase c = service.evaluate(1L, "违法辞退案",
                "公司无故把我辞退，没有提前通知也没有支付任何经济补偿", "违法辞退",
                new BigDecimal("8000"), 24);
        assertEquals(new BigDecimal("8000.00"), c.getMonthlySalary());
        assertEquals(Integer.valueOf(24), c.getWorkMonths());
        assertEquals(new BigDecimal("32000.00"), c.getCompensationMin());
        assertEquals(new BigDecimal("32000.00"), c.getCompensationMax());
        assertNotNull(c.getCalcItems());
        assertTrue(c.getCalcItems().size() >= 2);

        assertThrows(BizException.class, () -> service.evaluate(1L, null,
                "公司无故把我辞退，没有提前通知也没有支付任何经济补偿", "违法辞退",
                new BigDecimal("8000"), null));
        assertThrows(BizException.class, () -> service.evaluate(1L, null,
                "公司无故把我辞退，没有提前通知也没有支付任何经济补偿", "违法辞退",
                new BigDecimal("-1"), 12));
    }

    @Test
    @DisplayName("推演：标题明确给出时保留原标题")
    void evaluateKeepsTitle() {
        when(caseDao.insert(any(CourtCase.class))).thenReturn(8L);
        CourtCase c = service.evaluate(1L, "我的案件",
                "公司无故把我辞退，没有提前通知也没有支付任何经济补偿，已经工作两年", "违法辞退");
        assertEquals("我的案件", c.getTitle());
        assertEquals("违法辞退", c.getCaseType());
    }

    @Test
    @DisplayName("我的推演：空数据不查列表，有数据按页返回")
    void myPageBranches() {
        when(caseDao.countByUserId(1L)).thenReturn(0L);
        PageResult<CourtCase> empty = service.myPage(1L, 0, 0);
        assertEquals(0, empty.getTotal());
        verify(caseDao, never()).findByUserId(anyLong(), anyInt(), anyInt());

        when(caseDao.countByUserId(1L)).thenReturn(2L);
        when(caseDao.findByUserId(1L, 0, 10)).thenReturn(List.of(caseOf(1L, 1L)));
        PageResult<CourtCase> page = service.myPage(1L, 1, 10);
        assertEquals(2, page.getTotal());
        assertEquals(1, page.getList().size());
    }

    @Test
    @DisplayName("后台分页：空数据与有数据两条路径")
    void pageBranches() {
        when(caseDao.countByCondition(any(), any())).thenReturn(0L);
        assertEquals(0, service.page(null, null, 1, 10).getTotal());

        when(caseDao.countByCondition(any(), any())).thenReturn(3L);
        when(caseDao.findByCondition(any(), any(), anyInt(), anyInt()))
                .thenReturn(List.of(caseOf(1L, 1L)));
        PageResult<CourtCase> page = service.page("辞退", "违法辞退", 1, 10);
        assertEquals(3, page.getTotal());
        assertEquals(1, page.getList().size());
    }

    @Test
    @DisplayName("推演：返回赔付分布形状参数，不同类型峰值与离散度不同")
    void evaluateFillsAmountShape() {
        when(caseDao.insert(any(CourtCase.class))).thenReturn(11L);
        CourtCase wage = service.evaluate(1L, null,
                "公司拖欠我三个月工资共两万元，有工资流水和聊天记录", "拖欠工资");
        CourtCase overtime = service.evaluate(1L, null,
                "公司天天让我加班，不给加班费，没有记录", "加班费");
        assertNotNull(wage.getAmountPeak());
        assertNotNull(wage.getAmountSpread());
        assertTrue(wage.getAmountPeak().compareTo(overtime.getAmountPeak()) > 0);
        assertTrue(wage.getAmountSpread().compareTo(overtime.getAmountSpread()) < 0);
        assertNotNull(wage.getFullSupportRatio());
        assertTrue(wage.getFullSupportRatio().compareTo(overtime.getFullSupportRatio()) > 0);
    }

    @Test
    @DisplayName("详情：历史记录按原案情重算分布参数")
    void getByIdFillsAmountShape() {
        CourtCase c = caseOf(1L, 1L);
        c.setDescription("公司无故把我辞退，有劳动合同和工资流水");
        c.setCaseType("违法辞退");
        when(caseDao.findById(1L)).thenReturn(c);
        CourtCase got = service.getById(1L, 1L, false);
        assertEquals(0, new BigDecimal("2.50").compareTo(got.getAmountPeak()));
        assertTrue(got.getAmountSpread().doubleValue() < 1.5);
        // 违法辞退基准 0.62，命中「合同、流水」两项证据各 +0.04 → 0.70
        assertEquals(0, new BigDecimal("0.70").compareTo(got.getFullSupportRatio()));
    }

    @Test
    @DisplayName("详情：不存在报 DATA_NOT_FOUND；存在返回实体")
    void getByIdBranches() {
        when(caseDao.findById(9L)).thenReturn(null);
        BizException e = assertThrows(BizException.class, () -> service.getById(9L, 1L, false));
        assertEquals(10104, e.getCode());

        when(caseDao.findById(1L)).thenReturn(caseOf(1L, 1L));
        assertEquals(1L, service.getById(1L, 1L, false).getId());
        // 越权：他人 / 未登录按不存在处理，管理员可读
        BizException other = assertThrows(BizException.class, () -> service.getById(1L, 2L, false));
        assertEquals(10104, other.getCode());
        BizException anon = assertThrows(BizException.class, () -> service.getById(1L, null, false));
        assertEquals(10104, anon.getCode());
        assertEquals(1L, service.getById(1L, 99L, true).getId());
    }

    @Test
    @DisplayName("删除：非本人被拒绝；管理员可删；不存在报错")
    void deletePermissions() {
        when(caseDao.findById(1L)).thenReturn(caseOf(1L, 100L));
        BizException e = assertThrows(BizException.class, () -> service.delete(1L, 200L, false));
        assertEquals(11302, e.getCode());
        verify(caseDao, never()).deleteById(anyLong());

        service.delete(1L, 1L, true);
        verify(caseDao).deleteById(1L);
    }

    @Test
    @DisplayName("统计方法：透传 DAO 结果")
    void statsDelegation() {
        when(caseDao.countGroupByType()).thenReturn(Collections.emptyList());
        when(caseDao.avgProbabilityByType()).thenReturn(Collections.emptyList());
        when(caseDao.countByDay(7)).thenReturn(Collections.emptyList());
        assertNotNull(service.typeStats());
        assertNotNull(service.probabilityStats());
        assertNotNull(service.dailyStats(7));
    }
}
