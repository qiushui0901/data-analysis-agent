package io.dataanaagent.app;

import io.dataanaagent.core.evidence.StructuredReport;
import io.dataanaagent.core.evidence.StructuredReport.EvidenceCard;
import java.math.*;
import java.util.*;
import java.util.regex.*;

final class AssistantPlan {
    enum Action { ANSWER, USE_MEMORY, COMPUTE, SEARCH_KNOWLEDGE, DELEGATE_ANALYSIS, ASK_USER }
    enum Tool {
        PROPOSAL(Action.ANSWER), REPLY(Action.ANSWER), STATUS(Action.USE_MEMORY), MEMORY(Action.USE_MEMORY),
        EDIT(Action.USE_MEMORY), MATH(Action.COMPUTE), KNOWLEDGE(Action.SEARCH_KNOWLEDGE),
        ANALYSIS(Action.DELEGATE_ANALYSIS), CLARIFY(Action.ASK_USER), DENY(Action.ASK_USER);
        final Action action;
        Tool(Action action) { this.action = action; }
    }
    static final Pattern EXPRESSION = Pattern.compile("(-?\\d{1,20}(?:\\.\\d+)?)\\s*([+*/×÷-])\\s*(-?\\d{1,20}(?:\\.\\d+)?)");
    static boolean has(String s, String pattern) {
        return Pattern.compile(pattern, Pattern.CASE_INSENSITIVE).matcher(s).find();
    }
    static boolean forbidden(String s) {
        return has(s,"不查|禁止查|不要查|别查|不取数|不访问|只用已有|不联网");
    }
    static boolean highRisk(String s) {
        return has(s,"删除|写入|转账|执行发布|直接发布|群发|发送给|发放奖励|修改权限|绕过权限|drop\\s|update\\s|truncate\\s");
    }
    static boolean edit(String s) {
        return has(s,"折线图|柱状图|饼图|换图|占比|剔除|排除|筛选|过滤");
    }
    static boolean fresh(String s) {
        return has(s,"最新|实时|重新查|今日|今天|刚刚更新|换成昨天|改成昨天");
    }
    static List<Tool> plan(String q, boolean source, boolean previous, boolean evidence) {
        if (highRisk(q)) return List.of(Tool.DENY);
        if (has(q,"部分结果|执行状态|进度|为什么失败|为什么取消|任务状态|还在跑|运行情况|上次失败|有什么能力|能做什么|怎么计算的|怎么算的"))
            return List.of(Tool.STATUS);
        if (has(q,"规则|知识库|制度|玩法|业务口径|手册|规范|文档|附件") && !has(q,"写|设计|公告|文案")) return List.of(Tool.KNOWLEDGE);
        if (EXPRESSION.matcher(q.replaceFirst("^(请|帮我)?(计算|算一下)? *","").replaceFirst("[？?。]$","").trim()).matches() && !has(q,"昨天|今天|日期|年|GMV|MRR|\\d{4}-\\d{2}-")) return List.of(Tool.MATH);
        boolean writing = has(q,"写|公告|文案|草稿|设计|方案|策划|润色|改成正式|缩短");
        boolean reuse = has(q,"刚才|上述|前面|已有|上一|之前|这个|那份|继续|总结|markdown|改写|再短");
        boolean data = has(q,"查询|查一下|查数|查充值|分析|统计|多少|为什么下降|归因|销售额|流水|GMV|MRR|活跃|趋势|同比|环比|付费人数|充值金额|按.+拆分");
        boolean definition = has(q,"什么是|含义|定义|如何计算|怎么算$|解释一下");
        if (definition || has(q,"如何分析|怎么分析|分析方法|分析思路|如何统计")) return List.of(Tool.REPLY);
        if (edit(q) && evidence && !fresh(q) && !has(q,"按.+拆分|改为上周|改成上月|换成上周")) return List.of(Tool.EDIT);
        if ((reuse || forbidden(q)) && previous && !fresh(q) && !has(q,"归因|为什么下降|按.+拆分|昨天|上周|上月"))
            return writing ? List.of(Tool.MEMORY,Tool.REPLY) : List.of(Tool.MEMORY);
        if (forbidden(q) && data && !writing) return List.of(Tool.CLARIFY);
        if (!forbidden(q) && (data || edit(q) || fresh(q)) &&
                (!writing || has(q,"查询|统计|查充值|查一下|先查|分析|最新|实时|多少"))) {
            if (!source) return List.of(Tool.CLARIFY);
            var tools = new ArrayList<Tool>();
            tools.add(Tool.ANALYSIS);
            if (edit(q)) tools.add(Tool.EDIT);
            if (writing && has(q,"方案|策划") && has(q,"公告|推送|文案")) tools.add(Tool.PROPOSAL);
            if (writing) tools.add(Tool.REPLY);
            return tools;
        }
        if (reuse && !previous && !writing) return List.of(Tool.CLARIFY);
        return List.of(Tool.REPLY);
    }

    static String calculate(String q) {
        var m = EXPRESSION.matcher(q);
        if (!m.find()) throw new IllegalArgumentException("缺少算式");
        var a = new BigDecimal(m.group(1));
        var b = new BigDecimal(m.group(3));
        var v = switch (m.group(2)) {
            case "+" -> a.add(b);
            case "-" -> a.subtract(b);
            case "*","×" -> a.multiply(b);
            default -> a.divide(b, 10, RoundingMode.HALF_UP);
        };
        return m.group()+" = "+v.stripTrailingZeros().toPlainString();
    }

    static boolean complete(EvidenceCard c) {
        return !c.truncated() && c.rowCount()==c.rows().size() && !c.rows().isEmpty();
    }
    static int metric(EvidenceCard c) {
        for (int i=1;i<c.columns().size();i++) {
            int col=i;
            if (c.rows().stream().allMatch(r->r.size()>col && r.get(col) instanceof Number)) return i;
        }
        return -1;
    }
    static EvidenceCard transform(String q, StructuredReport report) {
        if (report == null) return null;
        for (var c: report.evidenceCards()) {
            if (!complete(c)) continue;
            var group=Pattern.compile("按([^，。 ]{1,12}?)(?:分组|拆分|汇总|统计|计算|看)").matcher(q);
            if(group.find() && !c.columns().get(0).equalsIgnoreCase(group.group(1))) continue;
            int metric=metric(c);
            if (metric<0) continue;
            var rows=new ArrayList<List<Object>>();
            boolean matched=false;
            var filter=Pattern.compile("(剔除|排除|筛选|过滤|只看)[:： ]?(.+?)(?:后(?!台)|再|并|计算|占比|$)").matcher(q);
            boolean filtering=filter.find();
            boolean exclude=filtering && has(filter.group(1),"剔除|排除|过滤");
            Set<String> missing=new HashSet<>();
            if (filtering) missing.addAll(Arrays.asList(filter.group(2).split("和|、|,|，")));
            for (var row:c.rows()) {
                if (has(String.valueOf(row.get(0)),"^(合计|总计|汇总|total|全部)$")) continue;
                boolean hit=false;
                if (filtering) for (Object cell:row) {
                    String value=String.valueOf(cell);
                    if (!value.isBlank() && Arrays.stream(filter.group(2).split("和|、|,|，")).anyMatch(value::equalsIgnoreCase)) {
                        missing.removeIf(value::equalsIgnoreCase);
                        hit=true;
                    }
                }
                if (!filtering || hit!=exclude) rows.add(new ArrayList<>(row));
                matched |= hit;
            }
            if (filtering && (!matched || !missing.isEmpty()) || rows.isEmpty()) continue;
            var cols=new ArrayList<>(c.columns());
            if (q.contains("占比")) {
                var sum=rows.stream().map(r->new BigDecimal(r.get(metric).toString())).reduce(BigDecimal.ZERO,BigDecimal::add);
                if (sum.signum()<=0 || rows.stream().anyMatch(r->new BigDecimal(r.get(metric).toString()).signum()<0)) continue;
                cols.add(c.columns().get(metric)+" 占比 (%)");
                for (var row:rows) row.add(new BigDecimal(row.get(metric).toString()).multiply(BigDecimal.valueOf(100)).divide(sum,2,RoundingMode.HALF_UP));
            }
            return new EvidenceCard(c.evidenceId(), c.title()+" · "+cols.get(metric), c.toolName(), rows.size(), false, cols, rows,c.sql());
        }
        return null;
    }
}
