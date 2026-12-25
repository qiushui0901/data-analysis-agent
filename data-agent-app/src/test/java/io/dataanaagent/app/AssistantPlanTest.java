package io.dataanaagent.app;

import io.dataanaagent.core.evidence.StructuredReport;
import io.dataanaagent.core.evidence.StructuredReport.EvidenceCard;
import java.math.BigDecimal;
import java.util.List;
import org.junit.jupiter.api.Test;
import static io.dataanaagent.app.AssistantPlan.*;
import static org.assertj.core.api.Assertions.assertThat;

class AssistantPlanTest {
    @Test void routesBeforeAnalysis() {
        assertThat(plan("什么是 GMV",true,false,false)).containsExactly(Tool.REPLY);
        assertThat(plan("设计方案，先不查数据",true,false,false)).containsExactly(Tool.REPLY);
        assertThat(plan("目前真实流水，禁止查库",true,false,false)).containsExactly(Tool.CLARIFY);
        assertThat(plan("为什么只有部分结果？",true,true,true)).containsExactly(Tool.STATUS);
        assertThat(plan("查充值，提出活动方案并写推送文案",true,false,false)).containsExactly(Tool.ANALYSIS, Tool.PROPOSAL, Tool.REPLY);
        assertThat(plan("删除订单并统计流水",true,true,true)).containsExactly(Tool.DENY);
        assertThat(plan("最新销售额占比",true,true,true)).containsExactly(Tool.ANALYSIS,Tool.EDIT);
    }

    @Test void filtersRecomputeDenominatorAndPreserveInput() {
        var card=new EvidenceCard("id","道具","query",5,false,List.of("分类","数量"),
            List.of(List.of("测试",50),List.of("后台发放",30),List.of("A",9288),List.of("B",712),List.of("合计",10080)),"");
        var report=new StructuredReport("r","d","q","COMPLETED",null,"",List.of(),List.of(),List.of(),List.of(),
            List.of(),List.of(),List.of(card),"","");
        var edited=transform("剔除测试和后台发放后再算占比",report);
        assertThat(edited.rows()).hasSize(2);
        assertThat(edited.rows().get(0)).containsExactly("A",9288,new BigDecimal("92.88"));
        assertThat(card.rows()).hasSize(5);
        assertThat(transform("剔除不存在的渠道后再算占比",report)).isNull();
        assertThat(complete(new EvidenceCard("id","x","q",6,false,card.columns(),card.rows(),""))).isFalse();
        assertThat(complete(new EvidenceCard("id","x","q",5,true,card.columns(),card.rows(),""))).isFalse();
    }
}
