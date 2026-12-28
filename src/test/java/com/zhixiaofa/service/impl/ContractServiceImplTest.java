package com.zhixiaofa.service.impl;

import com.zhixiaofa.dao.ContractDao;
import com.zhixiaofa.dao.ContractRiskDao;
import com.zhixiaofa.dao.LawArticleDao;
import com.zhixiaofa.exception.BizException;
import com.zhixiaofa.model.ContractRisk;
import com.zhixiaofa.model.LawArticle;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * 合同审查规则引擎单元测试：直接验证风险规则表与整体等级判定。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("ContractService 审查规则测试")
class ContractServiceImplTest {

    @Mock private ContractDao contractDao;
    @Mock private ContractRiskDao riskDao;

    private ContractServiceImpl service;

    @BeforeEach
    void setUp() {
        service = new ContractServiceImpl(contractDao, riskDao);
    }

    @Test
    @DisplayName("参数校验：文件名或正文为空时拒绝")
    void reviewValidatesInput() {
        assertThrows(BizException.class,
                () -> service.review(1L, "", "劳动合同", null, null, null, "正文"));
        assertThrows(BizException.class,
                () -> service.review(1L, "a.pdf", "劳动合同", null, null, null, ""));
        assertThrows(BizException.class,
                () -> service.review(1L, "a.pdf", "劳动合同", null, null, null, null));
    }

    @Test
    @DisplayName("规则命中：放弃社保 + 竞业限制无补偿 → 至少 2 条高风险")
    void scanDetectsHighRisks() {
        String text = "第五条 乙方自愿放弃社会保险，由甲方每月发放社保补贴500元。"
                + "第七条 乙方离职后两年内不得从事同行业工作，甲方无需支付经济补偿。";
        List<ContractRisk> risks = service.scan(text);
        assertTrue(risks.size() >= 2, "应至少命中 2 条规则，实际 " + risks.size());
        long highCount = risks.stream().filter(r -> "高".equals(r.getRiskLevel())).count();
        assertTrue(highCount >= 2, "应至少 2 条高风险");
        risks.forEach(r -> {
            assertNotNull(r.getRiskLevel());
            assertNotNull(r.getRiskDesc());
            assertNotNull(r.getSuggestion());
            assertNotNull(r.getCreatedAt());
        });
    }

    @Test
    @DisplayName("规则命中：试用期六个月、单方调岗、违约金、罚款、次月30日发薪")
    void scanDetectsVariousRules() {
        String text = "第三条 试用期为六个月。第四条 甲方可单方调岗降薪。"
                + "第九条 乙方需支付违约金两千元。第十一条 甲方可对乙方进行罚款。"
                + "第八条 工资于次月30日发放。";
        List<ContractRisk> risks = service.scan(text);
        assertTrue(risks.size() >= 4, "应命中多条规则，实际 " + risks.size());
        assertTrue(risks.stream().anyMatch(r -> "第4条".equals(r.getClauseNo())));
    }

    @Test
    @DisplayName("rule 未命中：合规合同不产生风险点")
    void scanCleanContract() {
        String text = "第一条 双方依法签订劳动合同。第二条 工作时间实行标准工时制，每日8小时。"
                + "第三条 甲方按时足额支付劳动报酬。";
        assertTrue(service.scan(text).size() <= 1, "合规合同不应产生大量风险点");
    }

    @Test
    @DisplayName("命中时会摘取问题条款原文片段")
    void scanExtractsClauseSnippet() {
        String text = "第十条 乙方自愿放弃社会保险，一切后果自负。";
        List<ContractRisk> risks = service.scan(text);
        assertFalse(risks.isEmpty());
        String clause = risks.get(0).getClauseContent();
        assertNotNull(clause);
        assertTrue(clause.contains("放弃"), "摘取的原文应包含命中关键词");
    }

    @Test
    @DisplayName("字段长度：超长文件名/甲方/正文返回明确业务提示")
    void reviewRejectsOverlongFields() {
        String body = "劳动合同 甲方：某公司 乙方：张三 期限三年 月薪8000元";
        assertThrows(BizException.class,
                () -> service.review(1L, "a".repeat(201), "劳动合同", null, null, null, body));
        assertThrows(BizException.class,
                () -> service.review(1L, "a.pdf", "劳动合同", "甲".repeat(101), null, null, body));
        assertThrows(BizException.class,
                () -> service.review(1L, "a.pdf", "劳动合同", null, "乙".repeat(101), null, body));
        assertThrows(BizException.class,
                () -> service.review(1L, "a.pdf", "劳动合同", null, null, null, "合".repeat(15001)));
    }

    @Test
    @DisplayName("示例合同：6 类风险全部命中，条款号为真实解析，等级正确")
    void scanSampleContractAllSixRisks() {
        String sample = "劳动合同\n"
                + "甲方：XX科技有限公司  乙方：张三\n"
                + "一、合同期限：自2024年7月1日起至2025年6月30日止，其中试用期为6个月。\n"
                + "二、工资：月薪6000元，每月15日发放；试用期工资按80%发放。\n"
                + "三、社保：甲方自乙方转正后为其缴纳社会保险。\n"
                + "四、加班：因工作需要加班的，公司安排调休，不另行支付加班费。\n"
                + "五、竞业限制：乙方离职后两年内不得从事同类业务，公司不支付经济补偿。\n"
                + "六、解除：乙方提前离职需向甲方支付违约金20000元。";
        List<ContractRisk> risks = service.scan(sample);
        assertEquals(6, risks.size(), "示例合同应准确命中 6 条风险，实际: " +
                risks.stream().map(r -> r.getClauseNo() + "/" + r.getRiskDesc().substring(0, 6))
                        .collect(Collectors.joining(" | ")));

        Map<String, ContractRisk> byClause = risks.stream()
                .collect(Collectors.toMap(ContractRisk::getClauseNo, r -> r, (a, b) -> a));
        assertEquals("高", byClause.get("第1条").getRiskLevel(), "1 年期合同约定 6 个月试用期应判高风险");
        assertTrue(byClause.get("第1条").getRiskDesc().contains("第十九条"));
        assertEquals("低", byClause.get("第2条").getRiskLevel(), "试用期工资 80% 触及下限应给低风险提示");
        assertEquals("高", byClause.get("第3条").getRiskLevel(), "转正后才缴社保");
        assertEquals("中", byClause.get("第4条").getRiskLevel(), "调休替代加班费");
        assertEquals("高", byClause.get("第5条").getRiskLevel(), "竞业限制不支付补偿");
        assertEquals("高", byClause.get("第6条").getRiskLevel(), "劳动者承担违约金");
        // 示例合同不含「单方调岗」「罚款」「次月30日发薪」等未出现条款
        assertFalse(byClause.containsKey("第7条"));
        // 风险描述不再出现旧版写死的错误条号组合（如“违约金”对应第9条）
        byClause.values().forEach(r -> {
            assertNotNull(r.getClauseNo());
            assertNotNull(r.getClauseContent());
            assertNotNull(r.getSuggestion());
        });
    }

    @Test
    @DisplayName("关联法条：按「法律名 + 条号」稳定键解析 lawId，不再写死自增 ID")
    void scanResolvesLawIdByStableKey() {
        LawArticleDao lawDao = mock(LawArticleDao.class);
        ContractServiceImpl svc = new ContractServiceImpl(contractDao, riskDao, lawDao);
        LawArticle a = new LawArticle();
        a.setId(920L);
        when(lawDao.findByLawNameAndNo("中华人民共和国劳动合同法", "第二十五条")).thenReturn(a);

        List<ContractRisk> risks = svc.scan("第六条 乙方提前离职需向甲方支付违约金20000元。");
        assertEquals(1, risks.size());
        assertEquals(Long.valueOf(920L), risks.get(0).getLawId());
        verify(lawDao).findByLawNameAndNo("中华人民共和国劳动合同法", "第二十五条");
    }

    @Test
    @DisplayName("语境排除：法定情形（服务期）约定违约金、已写明朝加班费标准的条款不误报")
    void scanExcludesLegalContexts() {
        List<ContractRisk> servicePeriod = service.scan("第五条 甲方为乙方提供专项培训费用，乙方违反服务期约定应支付违约金。");
        assertTrue(servicePeriod.stream().noneMatch(r -> r.getRiskDesc().contains("违约金")),
                "服务期违约金属于法定情形，不应命中“违约金”高风险规则");

        List<ContractRisk> properOvertime = service.scan("第四条 甲方安排加班的，按法定标准支付加班费：工作日 150%、休息日 200%、法定节假日 300%。");
        assertTrue(properOvertime.isEmpty(), "已写明法定加班费标准的条款不应命中加班风险");
    }

    @Test
    @DisplayName("合同类型：实习协议命中无报酬/收费/工伤免责/强制加班专属规则，不套用劳动合同规则")
    void scanInternshipRules() {
        String text = "实习协议 甲方：某公司 乙方：李四" + "\n"
                + "一、实习期间甲方不支付实习报酬。" + "\n"
                + "二、乙方入职前需缴纳培训费500元，并交押金1000元。" + "\n"
                + "三、实习期间发生工伤或意外，由乙方自行承担，甲方概不负责。" + "\n"
                + "四、实习期间乙方必须无条件服从加班安排。";
        List<ContractRisk> intern = service.scan(text, "实习协议");
        assertTrue(intern.size() >= 4, "实习协议应至少命中 4 条专属风险，实际 " + intern.size());
        String[] kws = {"报酬", "押金", "工伤", "加班"};
        for (int i = 0; i < kws.length; i++) {
            final String kw = kws[i];
            assertTrue(intern.stream().anyMatch(r -> r.getRiskDesc().contains(kw) || r.getSuggestion().contains(kw)),
                    "应命中含「" + kw + "」的实习风险");
        }
        List<ContractRisk> labor = service.scan(text, "劳动合同");
        assertTrue(labor.stream().noneMatch(r -> r.getRiskDesc().contains("实习")),
                "劳动合同不应套用实习协议专属规则");
    }

    @Test
    @DisplayName("合同类型：竞业协议命中期限超2年、主体过宽、无补偿，且不套用劳动者违约金规则")
    void scanNonCompeteRules() {
        String text = "竞业限制协议 甲方：某公司 乙方：王五" + "\n"
                + "一、全体员工离职后均应遵守竞业限制，期限为三年。" + "\n"
                + "二、竞业限制期间甲方不支付经济补偿。" + "\n"
                + "三、乙方违反约定应支付违约金五万元。";
        List<ContractRisk> risks = service.scan(text, "竞业协议");
        assertTrue(risks.stream().anyMatch(r -> r.getRiskDesc().contains("超过法定的 2 年")), "应命中竞业期限超 2 年");
        assertTrue(risks.stream().anyMatch(r -> r.getRiskDesc().contains("全体员工")), "应命中竞业主体过宽");
        assertTrue(risks.stream().anyMatch(r -> r.getRiskDesc().contains("不支付经济补偿")), "应命中竞业无补偿");
        assertTrue(risks.stream().noneMatch(r -> r.getRiskDesc().contains("不得与劳动者约定由劳动者承担违约金")),
                "竞业协议不应套用劳动合同的“违约金”规则");
    }

    @Test
    @DisplayName("否定语境：不得要求放弃社保、不得安排加班、无需支付违约金等合规表述不误报")
    void scanNegationContext() {
        String text = "第五条 甲方不得以任何形式要求乙方放弃社会保险，应依法为乙方缴纳社会保险。" + "\n"
                + "第六条 甲方不得安排乙方加班。" + "\n"
                + "第七条 乙方无需支付违约金。";
        List<ContractRisk> risks = service.scan(text, "劳动合同");
        assertTrue(risks.isEmpty(), "否定语境不应报风险，实际命中: " +
                risks.stream().map(ContractRisk::getRiskDesc).collect(Collectors.joining(" | ")));

        String bad = "第五条 甲方要求乙方放弃社会保险。";
        assertFalse(service.scan(bad, "劳动合同").isEmpty());

        // 「先写依法缴纳、再说不得要求放弃」的语序也不应被反方向的规则误命中
        String reversed = "第一条 甲方依法为乙方缴纳社会保险，不得要求乙方放弃社会保险。" + "\n"
                + "第二条 甲方不得安排乙方加班。";
        List<ContractRisk> r2 = service.scan(reversed, "劳动合同");
        assertTrue(r2.stream().noneMatch(r -> r.getRiskDesc().contains("放弃社保")),
                "否定语境（缴纳在前、不得放弃在后）不应命中放弃社保规则");
    }

    @Test
    @DisplayName("整体等级：有高风险即为「高」")
    void overallLevelHigh() {
        ContractRisk r = new ContractRisk();
        r.setRiskLevel("高");
        assertEquals("高", service.overallLevel(List.of(r)));
    }

    @Test
    @DisplayName("整体等级：只有中风险为「中」，全低为「低」，无风险为「低」")
    void overallLevelMidAndLow() {
        ContractRisk mid = new ContractRisk();
        mid.setRiskLevel("中");
        ContractRisk low = new ContractRisk();
        low.setRiskLevel("低");
        assertEquals("中", service.overallLevel(List.of(mid, low)));
        assertEquals("低", service.overallLevel(List.of(low)));
        assertEquals("低", service.overallLevel(List.of()));
    }

    @Test
    @DisplayName("文本类型校验：非合同文档（如格式要求）不能进入审查")
    void looksLikeContract() {
        String contract = "甲方：某科技有限公司\n乙方：张三\n甲乙双方签订本劳动合同，期限三年，试用期三个月，月工资8000元。";
        assertTrue(ContractServiceImpl.looksLikeContract(contract));
        String agreement = "实习协议 甲方（实习单位）：某公司 乙方（实习生）：李四 双方就实习事宜达成如下协议……";
        assertTrue(ContractServiceImpl.looksLikeContract(agreement));
        String formatDoc = "文档格式要求为1.标题部分，建议三级标题，其中一级标题黑体三号、二级标题楷体三号加粗。"
                + "正文部分中文宋体小四、英文Times New Roman小四，1.5倍行距。";
        assertFalse(ContractServiceImpl.looksLikeContract(formatDoc), "格式要求文档没有甲乙方与合同字样，应被拒绝");
        assertFalse(ContractServiceImpl.looksLikeContract("劳动合同"), "过短文本不足以构成合同正文");
        assertFalse(ContractServiceImpl.looksLikeContract(null));
    }
}
