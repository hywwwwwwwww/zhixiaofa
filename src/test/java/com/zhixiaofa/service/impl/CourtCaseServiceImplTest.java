package com.zhixiaofa.service.impl;

import com.zhixiaofa.dao.CourtCaseDao;
import com.zhixiaofa.exception.BizException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 小法庭推演模型单元测试：验证胜诉概率与赔偿区间的取值边界。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("CourtCaseService 推演模型测试")
class CourtCaseServiceImplTest {

    @Mock private CourtCaseDao caseDao;

    private CourtCaseServiceImpl service;

    @BeforeEach
    void setUp() {
        service = new CourtCaseServiceImpl(caseDao);
    }

    @Test
    @DisplayName("参数校验：案情描述过短被拒绝")
    void evaluateValidatesDescription() {
        assertThrows(BizException.class, () -> service.evaluate(1L, "标题", "太短", null));
        assertThrows(BizException.class, () -> service.evaluate(1L, "标题", null, null));
    }

    @Test
    @DisplayName("类型推断：按关键词识别案件类型")
    void inferTypeByKeywords() {
        assertEquals("拖欠工资", service.inferType("公司拖欠我三个月工资一直没发"));
        assertEquals("加班费", service.inferType("周末加班但不给加班费"));
        assertEquals("社保", service.inferType("公司一直没给我交社保"));
        assertEquals("违法辞退", service.inferType("公司突然把我辞退了"));
        assertEquals("其他", service.inferType("我想咨询一个法律问题"));
    }

    @Test
    @DisplayName("胜诉概率：有证据则上浮，无证据则下调，且始终落在 35~97 区间")
    void probabilityBounds() {
        BigDecimal strong = service.calcProbability(
                "有书面通知、邮件、微信聊天记录、录音、工资流水、考勤打卡截图等证据", "拖欠工资");
        BigDecimal weak = service.calcProbability(
                "只是口头说的，没有证据，也找不到任何记录，合同也没签", "加班费");
        assertTrue(strong.compareTo(weak) > 0, "有证据的胜诉率应高于无证据的");
        assertTrue(strong.compareTo(new BigDecimal("97")) <= 0);
        assertTrue(weak.compareTo(new BigDecimal("35")) >= 0);
    }

    @Test
    @DisplayName("胜诉概率：同类案件基准值不同（拖欠工资高于加班费）")
    void probabilityDiffersByType() {
        String desc = "公司行为导致我的权益受损，我已保存相关材料";
        BigDecimal wage = service.calcProbability(desc, "拖欠工资");
        BigDecimal overtime = service.calcProbability(desc, "加班费");
        assertTrue(wage.compareTo(overtime) > 0);
    }

    @Test
    @DisplayName("工作年限折算 N：满 1 年计 1、6 个月以上不满 1 年计 1、不满 6 个月计 0.5")
    void serviceYearsRule() {
        assertEquals(0, new BigDecimal("0").compareTo(service.serviceYears(0)));
        assertEquals(0, new BigDecimal("0.5").compareTo(service.serviceYears(5)));
        assertEquals(0, new BigDecimal("1").compareTo(service.serviceYears(6)));
        assertEquals(0, new BigDecimal("1").compareTo(service.serviceYears(11)));
        assertEquals(0, new BigDecimal("1").compareTo(service.serviceYears(12)));
        assertEquals(0, new BigDecimal("1.5").compareTo(service.serviceYears(14)));
        assertEquals(0, new BigDecimal("2").compareTo(service.serviceYears(24)));
    }

    @Test
    @DisplayName("赔偿计算：违法辞退按 2N × 显式月薪（8000 元、24 个月 → 32000 元）")
    void compensationIllegalDismissal() {
        BigDecimal[] range = service.calcCompensation("违法辞退", new BigDecimal("8000"), 24);
        assertEquals(new BigDecimal("32000.00"), range[0]);
        assertEquals(new BigDecimal("32000.00"), range[1]);
    }

    @Test
    @DisplayName("赔偿计算：拖欠工资 = 欠薪本金（1 个月）~ 本金 + N 个月经济补偿")
    void compensationWageArrears() {
        // 14 个月 → N = 1.5；月薪 6000 → 本金 6000，上限 6000 + 9000 = 15000
        BigDecimal[] range = service.calcCompensation("拖欠工资", new BigDecimal("6000"), 14);
        assertEquals(new BigDecimal("6000.00"), range[0]);
        assertEquals(new BigDecimal("15000.00"), range[1]);
    }

    @Test
    @DisplayName("赔偿计算：社保类为 0；未填月薪/工龄也为 0（不再从描述猜数字或默认 6000）")
    void compensationZeroCases() {
        BigDecimal[] social = service.calcCompensation("社保", new BigDecimal("6000"), 12);
        assertEquals(0, BigDecimal.ZERO.compareTo(social[0]));
        assertEquals(0, BigDecimal.ZERO.compareTo(social[1]));

        BigDecimal[] none = service.calcCompensation("违法辞退", null, null);
        assertEquals(0, BigDecimal.ZERO.compareTo(none[0]));
        assertEquals(0, BigDecimal.ZERO.compareTo(none[1]));

        BigDecimal[] overtime = service.calcCompensation("加班费", new BigDecimal("7000"), 8);
        assertEquals(0, BigDecimal.ZERO.compareTo(overtime[0]), "加班费需补充时长，金额区间为 0");
        assertEquals(0, BigDecimal.ZERO.compareTo(overtime[1]));
    }

    @Test
    @DisplayName("赔偿计算明细：列月薪/工龄/N 折算与 2N 金额；未填参数时提示补充")
    void calcItemsBreakdown() {
        java.util.List<java.util.Map<String, Object>> items =
                service.buildCalcItems("违法辞退", new BigDecimal("8000"), 24);
        assertTrue(items.size() >= 2);
        assertTrue(items.stream().anyMatch(m -> "违法解除赔偿金（2N）".equals(m.get("label"))
                && new BigDecimal("32000").compareTo((BigDecimal) m.get("amount")) == 0));

        java.util.List<java.util.Map<String, Object>> overtime =
                service.buildCalcItems("加班费", new BigDecimal("7000"), 8);
        assertTrue(overtime.stream().anyMatch(m -> String.valueOf(m.get("formula")).contains("21.75")));

        java.util.List<java.util.Map<String, Object>> empty = service.buildCalcItems("违法辞退", null, null);
        assertEquals(1, empty.size());
        assertEquals(null, empty.get(0).get("amount"));
        assertTrue(String.valueOf(empty.get(0).get("formula")).contains("未填写"));
    }

    @Test
    @DisplayName("分布形状：峰值段位随案件类型变化（拖欠工资偏上沿、加班费偏下沿、违法辞退居中）")
    void amountShapePeakByType() {
        double[] wage = service.calcAmountShape("公司拖欠我两个月工资", "拖欠工资");
        double[] dismiss = service.calcAmountShape("公司无故把我辞退", "违法辞退");
        double[] overtime = service.calcAmountShape("公司天天让我加班不给加班费", "加班费");
        assertEquals(3.8, wage[0], 0.001);
        assertEquals(2.5, dismiss[0], 0.001);
        assertEquals(1.6, overtime[0], 0.001);
        assertTrue(wage[0] > dismiss[0] && dismiss[0] > overtime[0]);
    }

    @Test
    @DisplayName("分布形状：证据越充分离散度越小，不利因素放大离散度，且限定在 0.75~1.90")
    void amountShapeSpreadByEvidence() {
        double[] weak = service.calcAmountShape("公司口头把我辞退了，没有证据", "违法辞退");
        double[] plain = service.calcAmountShape("公司把我辞退了", "违法辞退");
        double[] strong = service.calcAmountShape(
                "有劳动合同、工资流水、微信聊天记录、录音和书面解除通知，公司无故把我辞退", "违法辞退");
        assertTrue(strong[1] < plain[1], "证据充分应更集中");
        assertTrue(plain[1] < weak[1], "不利因素应更分散");
        assertTrue(weak[1] <= 1.90 && strong[1] >= 0.75);
    }

    @Test
    @DisplayName("胜诉构成：完全胜诉占比随案件类型变化（社保/拖欠工资高、加班费低）")
    void fullSupportRatioByType() {
        double wage = service.calcFullSupportRatio("公司拖欠我两个月工资", "拖欠工资");
        double dismiss = service.calcFullSupportRatio("公司无故把我辞退", "违法辞退");
        double overtime = service.calcFullSupportRatio("公司天天让我加班不给加班费", "加班费");
        double social = service.calcFullSupportRatio("公司没给我交社保", "社保");
        assertEquals(0.72, wage, 0.001);
        assertEquals(0.62, dismiss, 0.001);
        assertEquals(0.35, overtime, 0.001);
        assertEquals(0.80, social, 0.001);
        assertTrue(social > wage && wage > dismiss && dismiss > overtime);
    }

    @Test
    @DisplayName("胜诉构成：证据提升完全胜诉占比，不利因素降低，且限定在 0.25~0.90")
    void fullSupportRatioByEvidence() {
        double weak = service.calcFullSupportRatio("公司口头把我辞退了，没有证据", "违法辞退");
        double plain = service.calcFullSupportRatio("公司把我辞退了", "违法辞退");
        double strong = service.calcFullSupportRatio(
                "有劳动合同、工资流水、微信聊天记录、录音和书面解除通知，公司无故把我辞退", "违法辞退");
        assertTrue(strong > plain && plain > weak);
        double low = service.calcFullSupportRatio(
                "口头说，没有证据，无证据，记不清，找不到，没有记录", "加班费");
        double high = service.calcFullSupportRatio(
                "书面、邮件、微信、聊天记录、录音、流水、考勤、打卡、截图、合同", "拖欠工资");
        assertEquals(0.25, low, 0.001);
        assertEquals(0.90, high, 0.001);
    }
}
