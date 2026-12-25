package io.dataanaagent.app;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.dataanaagent.core.evidence.StructuredReport;
import io.dataanaagent.core.model.*;
import io.dataanaagent.runtime.coordinator.AgentRuntime;
import io.dataanaagent.spi.control.CancellationToken;
import io.dataanaagent.spi.domain.KnowledgeProvider;
import io.dataanaagent.spi.model.*;
import jakarta.annotation.PreDestroy;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.math.BigDecimal;
import java.security.Principal;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import static io.dataanaagent.app.AssistantPlan.*;

@RestController
@RequestMapping("/api/runs/assistant")
class Assistant {
    record Request(@NotBlank @Size(max=64) String domainId, @NotBlank @Size(max=64) String sessionId,
                   @NotBlank @Size(max=128) String clientRequestId, @NotBlank @Size(max=2000) String goal,
                   @Pattern(regexp="quick|standard|deep") String mode, String replyToTurnId, String evidenceTurnId,
                   @Size(max=64) String skillId, @Size(max=5) List<String> fileIds) {}
    record Step(Tool tool, Action action, String state, String output) {}
    static class Turn {
        public String selected, runId, sessionId, domainId, goal, mode, replyToTurnId, sourceTurnId, childId, pendingQuestionId;
        public String skillId, skillName, skillMode, decisionSource, decisionReason, directAnswer;
        public String state="RUNNING", chart, error;
        public List<Tool> plan=new ArrayList<>();
        public List<Step> steps=new ArrayList<>();
        public List<String> evidenceRefs=new ArrayList<>();
        public List<String> attachedFileIds=new ArrayList<>();
        public List<KnowledgeFileService.CitationView> citations=new ArrayList<>();
        public StructuredReport report;
        public long createdAt, deadline, evidenceTime;
        public boolean confirmed, needsLlmDecision;
        public int attempts, retries, modelCalls;
        public BigDecimal knownCostUsd=BigDecimal.ZERO;
    }
    record Context(AgentSettings.Account user, Turn turn, Turn parent, Turn source, CancellationToken token) {}
    interface Handler { String execute(Context context) throws Exception; }
    private final Map<Tool,Handler> tools=new EnumMap<>(Tool.class);
    private final JdbcTemplate db;
    private final ObjectMapper json;
    private final Access access;
    private final DataSourceService sources;
    private final AgentRuntime runtime;
    private final RuntimeConfig.Catalog catalog;
    private final ModelRouter models;
    private final ModelCenterService center;
    private final AgentSettings settings;
    private final AssistantDecider decider;
    private final ToolRegistryService toolRegistry;
    private final SkillRegistryService skillRegistry;
    private final KnowledgeFileService knowledgeFiles;
    private final ExecutorService pool;
    private final ScheduledExecutorService timer=Executors.newSingleThreadScheduledExecutor();
    private final Map<String,CancellationToken> active=new ConcurrentHashMap<>();

    Assistant(JdbcTemplate db,ObjectMapper json,Access access,DataSourceService sources,AgentRuntime runtime,
              RuntimeConfig.Catalog catalog,ModelRouter models,ModelCenterService center,AgentSettings settings,
              AssistantDecider decider,ToolRegistryService toolRegistry,SkillRegistryService skillRegistry,
              KnowledgeFileService knowledgeFiles) {
        this.db=db; this.json=json; this.access=access; this.sources=sources; this.runtime=runtime;
        this.catalog=catalog; this.models=models; this.center=center; this.settings=settings;
        this.decider=decider; this.toolRegistry=toolRegistry; this.skillRegistry=skillRegistry;
        this.knowledgeFiles=knowledgeFiles;
        pool=Executors.newFixedThreadPool(settings.workers());
        tools.put(Tool.REPLY,this::reply);
        tools.put(Tool.PROPOSAL,this::reply);
        tools.put(Tool.STATUS,this::status);
        tools.put(Tool.MATH,c->calculate(c.turn.goal));
        tools.put(Tool.KNOWLEDGE,this::knowledge);
        tools.put(Tool.ANALYSIS,this::analysis);
        tools.put(Tool.MEMORY,this::memory);
        tools.put(Tool.EDIT,this::editReport);
        tools.put(Tool.CLARIFY,c->"缺少可核验的证据，请指定数据源、指标或时间范围。未查询业务表。");
        tools.put(Tool.DENY,c->"高风险操作已拒绝。仅支持只读分析和草稿，不执行写入或发送。");
    }
    @EventListener(ApplicationReadyEvent.class)
    void resume() {
        db.query("SELECT id,owner_id FROM assistant_turn WHERE state='RUNNING'", (org.springframework.jdbc.core.RowCallbackHandler)
            rs->schedule(access.account(rs.getString(2)),rs.getString(1)));
    }
    @PreDestroy void close() {
        timer.shutdownNow();
        active.values().forEach(t->t.cancel("shutdown"));
        pool.shutdownNow();
    }
    private static ResponseStatusException conflict() { return new ResponseStatusException(HttpStatus.CONFLICT); }
    private static ResponseStatusException missing() { return new ResponseStatusException(HttpStatus.NOT_FOUND); }
    private void check(AgentSettings.Account user,String domain) {
        if (!domain.equals("general") && !sources.canAccessDomain(user.tenant(),user.name(),domain))
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
    }
    private String encode(Turn t) {
        try { return json.writeValueAsString(t); } catch(Exception e) { throw new IllegalStateException(e); }
    }
    private Turn decode(String data) {
        try { return json.readValue(data,Turn.class); } catch(Exception e) { throw new IllegalStateException(e); }
    }
    Turn owned(AgentSettings.Account u,String id) {
        if (id==null) return null;
        var t=db.query("SELECT snapshot FROM assistant_turn WHERE id=? AND tenant_id=? AND owner_id=?",
            (rs,n)->decode(rs.getString(1)),id,u.tenant(),u.name()).stream().findFirst().orElseThrow(Assistant::missing);
        check(u,t.domainId);
        if(t.plan.stream().anyMatch(tool->!u.allowed(tool))) throw missing();
        return t;
    }
    private Turn reference(AgentSettings.Account u,Turn t,String id) {
        Turn r=owned(u,id);
        if(r!=null && (!t.sessionId.equals(r.sessionId)||!t.domainId.equals(r.domainId))) throw missing();
        return r;
    }
    private void audit(Turn t,String name,String result) {
        db.update("INSERT INTO assistant_audit(turn_id,operation,outcome) VALUES(?,?,?)",t.runId,name,result);
    }
    private void save(Turn t) {
        db.update("UPDATE assistant_turn SET state=?,child_id=?,snapshot=? WHERE id=?",t.state,t.childId,encode(t),t.runId);
    }
    private boolean hasRealModel(AgentSettings.Account u) {
        return !settings.model().equals("mock") || center.findCustomRegistryForOwner(u.tenant(), u.name()).isPresent();
    }

    private AssistantDecider.DecisionInput decisionInput(AgentSettings.Account u, Turn t, Turn prev, Turn src,
                                                         String explicitSkillId, CancellationToken token) {
        boolean evidenceUsable = src != null && usable(src, t.goal);
        boolean canEdit = src != null && transform(t.goal, src.report) != null;
        String prevSummary = prev != null && prev.report != null ? prev.report.executiveSummary() : null;
        return new AssistantDecider.DecisionInput(
                u, t.runId, t.domainId, t.goal,
                !t.domainId.equals("general"),
                prev != null,
                t.sourceTurnId != null,
                evidenceUsable,
                canEdit,
                explicitSkillId,
                prevSummary,
                skillRegistry.listSkills(u),
                toolRegistry.listBuiltinTools(u),
                token,
                BigDecimal.ONE.subtract(t.knownCostUsd == null ? BigDecimal.ZERO : t.knownCostUsd)
        );
    }

    private void applyDecision(Turn t, AssistantDecider.DecisionOutcome outcome) {
        t.plan = new ArrayList<>(outcome.plan());
        t.decisionSource = outcome.source().name();
        t.decisionReason = outcome.reason();
        t.skillId = outcome.skillId();
        t.skillName = outcome.skillName();
        t.skillMode = outcome.skillMode();
        t.directAnswer = outcome.directAnswer();
        t.modelCalls += outcome.modelCallsUsed();
        if (outcome.costUsd() != null) {
            t.knownCostUsd = t.knownCostUsd.add(outcome.costUsd());
        }
    }

    @PostMapping(consumes="application/json")
    synchronized Turn create(Principal p,@Valid @RequestBody Request req) {
        var u=access.account(p.getName());
        check(u,req.domainId);
        String reqSkill = (req.skillId == null || req.skillId.isBlank() || "auto".equalsIgnoreCase(req.skillId.trim()))
                ? null : req.skillId.trim();
        var existing=db.query("SELECT snapshot FROM assistant_turn WHERE tenant_id=? AND owner_id=? AND project=? AND request_id=?",
            (rs,n)->decode(rs.getString(1)),u.tenant(),u.name(),req.domainId,req.clientRequestId);
        if(!existing.isEmpty()) {
            Turn old=existing.get(0);
            String oldReqSkill = "EXPLICIT".equals(old.skillMode) ? old.skillId : null;
            if(!old.goal.equals(req.goal)||!old.sessionId.equals(req.sessionId)||!Objects.equals(old.replyToTurnId,req.replyToTurnId)
                ||!Objects.equals(old.mode,req.mode)||!Objects.equals(old.selected,req.evidenceTurnId)
                ||!Objects.equals(oldReqSkill,reqSkill)) throw conflict();
            return owned(u,old.runId);
        }
        Turn t=new Turn();
        t.runId="t-"+UUID.randomUUID(); t.sessionId=req.sessionId; t.domainId=req.domainId; t.goal=req.goal;
        t.mode=req.mode; t.replyToTurnId=req.replyToTurnId; t.selected=req.evidenceTurnId;
        t.createdAt=System.currentTimeMillis(); t.deadline=t.createdAt+120000;
        if (req.fileIds != null && !req.fileIds.isEmpty()) {
            for (String fid : req.fileIds) {
                if (fid == null || fid.isBlank()) continue;
                try {
                    knowledgeFiles.getUploadedFileDetail(u, fid.trim());
                } catch (NoSuchElementException notFound) {
                    throw missing();
                }
                if (!t.attachedFileIds.contains(fid.trim())) t.attachedFileIds.add(fid.trim());
            }
        }
        Turn prev=reference(u,t,t.replyToTurnId);
        Turn src=reference(u,t,req.evidenceTurnId);
        if(src==null && prev!=null) src=hasCards(prev)?prev:reference(u,t,prev.sourceTurnId);
        if(src!=null && hasCards(src)) t.sourceTurnId=src.runId;

        var input = decisionInput(u, t, prev, src, reqSkill, CancellationToken.none());
        var localGuard = decider.tryLocalGuard(input);
        if (localGuard.isPresent()) {
            applyDecision(t, localGuard.get());
        } else if (reqSkill != null) {
            applyDecision(t, decider.decideByRules(input, AssistantDecider.DecisionSource.SKILL_EXPLICIT, null));
        } else if (!hasRealModel(u)) {
            applyDecision(t, decider.decideByRules(input, AssistantDecider.DecisionSource.RULE_FALLBACK, "本地规则路由"));
        } else {
            // 已配置真实模型：将自主决策放入后台工作线程执行，避免阻塞请求并支持超时与取消
            t.needsLlmDecision = true;
            t.decisionSource = "LLM_PENDING";
        }

        if (!t.needsLlmDecision && !t.attachedFileIds.isEmpty()
                && !t.plan.contains(Tool.KNOWLEDGE) && !t.plan.contains(Tool.DENY)
                && !t.plan.contains(Tool.STATUS) && !t.plan.contains(Tool.MATH)) {
            t.plan.add(0, Tool.KNOWLEDGE);
        }

        if (!t.needsLlmDecision) {
            if(t.plan.stream().anyMatch(tool->!u.allowed(tool) || !toolRegistry.isAssistantToolEnabled(u, tool)))
                throw new ResponseStatusException(HttpStatus.FORBIDDEN);
            if(t.plan.contains(Tool.ANALYSIS) && !catalog.domains().containsKey(t.domainId))
                t.state="CONFIRM";
        }
        db.update("INSERT INTO assistant_turn(id,tenant_id,owner_id,project,session_id,request_id,created_at,state,snapshot,goal) VALUES(?,?,?,?,?,?,?,?,?,?)",
            t.runId,u.tenant(),u.name(),t.domainId,t.sessionId,req.clientRequestId,new java.sql.Timestamp(t.createdAt),t.state,encode(t),t.goal);
        audit(t,"PLAN",t.state);
        if(t.state.equals("RUNNING")) schedule(u,t.runId);
        return t;
    }
    private static boolean hasCards(Turn t) { return t.report!=null && !t.report.evidenceCards().isEmpty(); }
    private static boolean usable(Turn t,String goal) {
        return hasCards(t) && "COMPLETED".equals(t.state) && t.report.dataGaps().isEmpty()
            && (System.currentTimeMillis()-t.evidenceTime<900000 || has(goal,"历史|原报告|已有"));
    }
    @GetMapping("/{id}") Turn get(Principal p,@PathVariable("id") String id) { return owned(access.account(p.getName()),id); }
    @PostMapping(path="/{id}/{op}",consumes="application/json")
    synchronized Turn change(Principal p,@PathVariable("id") String id,@PathVariable("op") String op,@RequestBody Map<String,String> body) {
        var u=access.account(p.getName());
        Turn t=owned(u,id);
        switch(op) {
            case "cancel" -> {
                if(!List.of("RUNNING","WAITING_USER","CONFIRM").contains(t.state)) return t;
                var token=active.remove(id);
                if(token!=null) token.cancel("cancel");
                t.state="CANCELLED"; save(t); audit(t,op,t.state);
                stopChild(u,t);
                return t;
            }
            case "clarify" -> {
                if(!t.state.equals("WAITING_USER")||!Objects.equals(t.pendingQuestionId,body.get("questionId"))) throw conflict();
                String answer=body.get("answer");
                if(answer==null||answer.isBlank()||answer.length()>2000||highRisk(answer)) throw conflict();
                runtime.answerClarification(t.childId,u.tenant(),u.name(),t.pendingQuestionId,answer);
                t.pendingQuestionId=null;
            }
            case "confirm" -> { if(!t.state.equals("CONFIRM")) throw conflict(); t.confirmed=true; }
            case "retry" -> {
                if(!List.of("FAILED","PARTIAL","CANCELLED","TIMED_OUT").contains(t.state)||t.retries>=2||t.steps.size()>=t.plan.size()) throw conflict();
                if(t.plan.get(t.steps.size())==Tool.ANALYSIS) { t.childId=null; t.report=null; t.evidenceRefs.clear(); }
                t.retries++;
            }
            default -> throw missing();
        }
        if(t.plan.contains(Tool.ANALYSIS) && !catalog.domains().containsKey(t.domainId) && !t.confirmed) throw conflict();
        t.state="RUNNING"; t.error=null; t.deadline=System.currentTimeMillis()+120000;
        save(t); audit(t,op,t.state); schedule(u,id);
        return t;
    }
    private void stopChild(AgentSettings.Account u,Turn t) {
        if(t.childId!=null) runtime.findRun(t.childId).filter(r->!r.state().isTerminal())
            .ifPresent(r->runtime.cancelRun(r.runId(),u.tenant(),u.name()));
    }
    private synchronized void schedule(AgentSettings.Account u,String id) {
        long deadline;
        try { deadline=owned(u,id).deadline; }
        catch(ResponseStatusException denied) {
            db.update("UPDATE assistant_turn SET state='FAILED' WHERE id=?",id);
            return;
        }
        var token=new CancellationToken();
        if(active.putIfAbsent(id,token)!=null) return;
        pool.submit(()->advance(u,id,token));
        timer.schedule(()->timeout(u,id,token),Math.max(1,deadline-System.currentTimeMillis()),TimeUnit.MILLISECONDS);
    }
    private synchronized void timeout(AgentSettings.Account u,String id,CancellationToken token) {
        if(!active.remove(id,token)) return;
        token.cancel("timeout");
        var t=owned(u,id);
        t.state="TIMED_OUT"; t.error="执行超时"; save(t); audit(t,"TIMEOUT",t.state); stopChild(u,t);
    }
    private void advance(AgentSettings.Account u,String id,CancellationToken token) {
        Turn t=owned(u,id);
        try {
            if (t.needsLlmDecision) {
                long decideStart = System.currentTimeMillis();
                Turn prev = reference(u, t, t.replyToTurnId);
                Turn src = reference(u, t, t.sourceTurnId);
                var input = decisionInput(u, t, prev, src, null, token);
                var registry = center.findCustomRegistryForOwner(u.tenant(), u.name());
                var router = registry.map(ModelRouter::new).orElse(models);
                var outcome = decider.decideWithRouter(input, router);
                long decideMs = System.currentTimeMillis() - decideStart;
                synchronized (this) {
                    token.throwIfCancelled();
                    t.needsLlmDecision = false;
                    applyDecision(t, outcome);
                    if (outcome.failedClosed()) {
                        t.error = outcome.failClosedError();
                        t.state = "FAILED";
                        save(t);
                        audit(t, "DECIDE_DENIED", t.state);
                        toolRegistry.recordAudit(u, t.runId, "builtin.decider",
                                ToolRegistryService.SourceType.BUILTIN, ToolRegistryService.RiskLevel.L1,
                                "DENIED", decideMs, outcome.reason());
                        active.remove(id, token);
                        return;
                    }
                    if (t.plan.stream().anyMatch(tool -> !u.allowed(tool) || !toolRegistry.isAssistantToolEnabled(u, tool))) {
                        t.error = "决策链路包含未授权或已停用的工具。";
                        throw new SecurityException();
                    }
                    toolRegistry.recordAudit(u, t.runId, "builtin.decider",
                            ToolRegistryService.SourceType.BUILTIN, ToolRegistryService.RiskLevel.L1,
                            outcome.source().name(), decideMs, outcome.reason());
                    if (t.plan.contains(Tool.ANALYSIS) && !catalog.domains().containsKey(t.domainId) && !t.confirmed) {
                        t.state = "CONFIRM";
                        save(t);
                        audit(t, "CONFIRM", t.state);
                        active.remove(id, token);
                        return;
                    }
                    save(t);
                    audit(t, "DECIDE", outcome.source().name());
                }
            }
            while(t.steps.size()<t.plan.size()) {
                Tool tool=t.plan.get(t.steps.size());
                long stepStart = System.currentTimeMillis();
                synchronized(this) {
                    token.throwIfCancelled(); check(u,t.domainId);
                    if(!u.allowed(tool) || !toolRegistry.isAssistantToolEnabled(u, tool)) throw new SecurityException();
                    if((tool==Tool.ANALYSIS || tool.action==Action.ANSWER) && t.knownCostUsd.compareTo(BigDecimal.ONE)>=0) {
                        t.error="已达到本轮费用预算。"; throw new IllegalStateException();
                    }
                    if(t.plan.size()>6 || ++t.attempts>10 || t.deadline<=System.currentTimeMillis()) throw new IllegalStateException();
                    save(t); audit(t,tool.name(),"START");
                }
                var ctx=new Context(u,t,reference(u,t,t.replyToTurnId),reference(u,t,t.sourceTurnId),token);
                String output=tools.get(tool).execute(ctx);
                long stepMs = System.currentTimeMillis() - stepStart;
                synchronized(this) {
                    token.throwIfCancelled();
                    if(t.state.equals("WAITING_USER")) { save(t); active.remove(id,token); return; }
                    if(output==null||output.isBlank()) throw new IllegalStateException();
                    t.steps.add(new Step(tool,tool.action,"COMPLETED",output));
                    audit(t,tool.name(),"COMPLETED");
                    toolRegistry.recordAudit(u, t.runId, ToolRegistryService.builtinToolId(tool),
                            ToolRegistryService.SourceType.BUILTIN,
                            tool == Tool.ANALYSIS ? ToolRegistryService.RiskLevel.L2 : ToolRegistryService.RiskLevel.L1,
                            "COMPLETED", stepMs,
                            t.skillId != null ? ("skill=" + t.skillId) : tool.action.name());
                    if(tool!=Tool.ANALYSIS && tool!=Tool.EDIT) t.report=hasCards(t)?withDraft(t.report,output):report(t,output,List.of());
                    save(t);
                }
            }
            synchronized(this) {
                token.throwIfCancelled();
                t.state="COMPLETED"; save(t); audit(t,"VERIFY",t.state); active.remove(id,token);
            }
        } catch(Exception e) {
            synchronized(this) {
                if(token.isCancelled()) return;
                t.error=t.error==null?"步骤失败，请检查输入、权限和模型配置。":t.error;
                t.state=t.steps.isEmpty()&&!hasCards(t)?"FAILED":"PARTIAL";
                save(t); active.remove(id,token); audit(t,"VERIFY",t.state);
                Tool failedTool = t.steps.size() < t.plan.size() ? t.plan.get(t.steps.size()) : null;
                if (failedTool != null) {
                    toolRegistry.recordAudit(u, t.runId, ToolRegistryService.builtinToolId(failedTool),
                            ToolRegistryService.SourceType.BUILTIN,
                            failedTool == Tool.ANALYSIS ? ToolRegistryService.RiskLevel.L2 : ToolRegistryService.RiskLevel.L1,
                            t.state, 0L, t.error);
                }
            }
        }
    }

    private String analysis(Context c) throws Exception {
        Turn t=c.turn; var u=c.user;
        synchronized(this) {
            c.token.throwIfCancelled();
            if(forbidden(t.goal)||highRisk(t.goal)||t.domainId.equals("general")) throw new SecurityException();
            if(t.childId==null) {
                String goal=t.goal;
                if(c.source!=null && edit(goal)) goal=(c.source.goal+"；"+goal);
                var r=runtime.createRun(new AgentRuntime.CreateRunRequest(u.tenant(),u.name(),UUID.nameUUIDFromBytes((t.domainId+"\n"+t.sessionId).getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString(),t.domainId,
                    goal.substring(0,Math.min(2000,goal.length())),t.mode,t.runId+"-"+t.retries,null,Map.of(),false));
                t.childId=r.runId(); save(t);
            }
        }
        while(true) {
            c.token.throwIfCancelled();
            var r=runtime.findRun(t.childId).orElseThrow();
            if(r.state().name().equals("WAITING_USER")) {
                t.pendingQuestionId=r.pendingQuestionId(); t.state="WAITING_USER"; return "";
            }
            if(r.state().isTerminal()) {
                t.report=runtime.extractReport(r); t.evidenceTime=r.updatedAt().toEpochMilli();
                t.evidenceRefs.clear();
                if(hasCards(t)) for(var card:t.report.evidenceCards()) t.evidenceRefs.add(t.childId+"/"+card.evidenceId());
                var usage=json.readValue(r.budgetJson(),io.dataanaagent.spi.control.BudgetSnapshot.class);
                t.knownCostUsd=t.knownCostUsd.add(usage.knownCostUsd());
                if(!r.state().name().equals("COMPLETED")||!hasCards(t)) {
                    t.error="分析未完整完成，无法核验全部证据。"; throw new IllegalStateException();
                }
                return "已取得 "+t.evidenceRefs.size()+" 组证据";
            }
            Thread.sleep(150);
        }
    }
    private String editReport(Context c) {
        Turn t=c.turn, src=hasCards(t)?t:c.source;
        if(src==null || (src!=t&&!usable(src,t.goal)) || !src.report.dataGaps().isEmpty()) throw new IllegalStateException();
        var card=transform(t.goal,src.report);
        if(card==null) { t.error="证据不完整或缺少筛选维度，无法复算。"; throw new IllegalArgumentException(); }
        t.chart=t.goal.contains("折线")?"line":t.goal.contains("饼图")?"pie":"bar";
        t.evidenceTime=src.evidenceTime;
        t.evidenceRefs=new ArrayList<>(src.evidenceRefs);
        String msg="已复用查询结果，保留 "+card.rows().size()+" 条明细。"+(t.goal.contains("占比")?"占比 = 各项 "+card.columns().get(metric(card))+" ÷ 保留明细合计。":"");
        t.report=report(t,msg,List.of(card));
        return msg;
    }
    private String memory(Context c) {
        var t=c.turn;
        var src=(has(t.goal,"报告|数据|活跃|指标|证据")&&c.source!=null)?c.source:c.parent;
        if(src==null||src.report==null) return "没有可引用的结果。";
        t.evidenceRefs=new ArrayList<>(src.evidenceRefs);
        return "历史记录（非实时）\n"+src.report.executiveSummary();
    }
    @GetMapping("/capabilities")
    List<Tool> capabilities(Principal p) {
        var user=access.account(p.getName());
        return tools.keySet().stream().filter(user::allowed).toList();
    }
    private String status(Context c) {
        if(has(c.turn.goal,"能做什么|有什么能力")) return "可查看任务状态。"+
            (c.user.allowed(Tool.REPLY)?"可问答、起草文案。":"")+(c.user.allowed(Tool.MATH)?"支持基础计算。":"")+
            (!c.turn.domainId.equals("general")&&c.user.allowed(Tool.ANALYSIS)?"可进行只读分析。":"")+
            (c.user.allowed(Tool.KNOWLEDGE)&&catalog.domains().get(c.turn.domainId) instanceof KnowledgeProvider?"可检索项目知识。":"");
        Turn src=c.parent;
        if(src==null) return "当前会话没有可引用的执行记录。";
        return "上一轮 "+src.state+" · 已完成 "+src.steps.size()+"/"+src.plan.size()+" 步。"+
            Objects.toString(src.error,"")+(src.report==null?"":String.join("；",src.report.dataGaps()))+
            "\n"+String.join(" / ",src.evidenceRefs)+"\n"+src.steps.stream().map(Step::output).toList();
    }
    private String knowledge(Context c) {
        String domain = c.turn.domainId;
        var out = new StringBuilder();
        var hits = new ArrayList<HybridRetrievalService.RankedHit>();

        // 1. 若当前轮次附加了文件，优先读取文件表格统计/文本分块并生成引用
        if (c.turn.attachedFileIds != null && !c.turn.attachedFileIds.isEmpty()) {
            var attached = knowledgeFiles.readAttachedFiles(c.user, c.turn.attachedFileIds);
            if (!attached.textContext().isBlank()) {
                out.append(attached.textContext()).append("\n\n");
            }
            hits.addAll(attached.pseudoCitations());
        }

        // 2. 多租户混合检索（个人 / 项目 / 企业公共知识库）
        var kbHits = knowledgeFiles.search(c.user, c.turn.goal, domain, null, 4);
        hits.addAll(kbHits);

        if (!hits.isEmpty()) {
            var savedCitations = knowledgeFiles.saveTurnCitations(c.user, c.turn.runId, hits);
            c.turn.citations = new ArrayList<>(savedCitations);
            int idx = 1;
            for (var cit : savedCitations) {
                String ref = cit.docTitle() + "@v" + cit.docVersion()
                        + (cit.locationLabel() != null && !cit.locationLabel().isBlank() ? "/" + cit.locationLabel() : "");
                if (!c.turn.evidenceRefs.contains(ref)) c.turn.evidenceRefs.add(ref);
                if (!"attached".equals(cit.kbId())) {
                    out.append("[").append(idx).append("] ").append(cit.docTitle())
                            .append(" (v").append(cit.docVersion());
                    if (cit.locationLabel() != null && !cit.locationLabel().isBlank()) {
                        out.append(" · ").append(cit.locationLabel());
                    }
                    out.append(")\n").append(cit.snippet()).append("\n\n");
                }
                idx++;
            }
        }

        // 3. 兼容内置项目 KnowledgeProvider 规则文档
        if (catalog.domains().get(domain) instanceof KnowledgeProvider kb) {
            var docs = kb.listAll(domain).stream().filter(d -> c.turn.goal.contains(d.title()) ||
                    d.tags().stream().anyMatch(tag -> c.turn.goal.toLowerCase().contains(tag.toLowerCase())) ||
                    has(c.turn.goal, "知识库|有哪些规则")).limit(3).toList();
            for (var d : docs) {
                c.turn.evidenceRefs.add(domain + "/" + d.id());
                out.append(d.title()).append("\n").append(d.content()).append("\n");
            }
        }

        if (out.isEmpty()) {
            return catalog.domains().get(domain) instanceof KnowledgeProvider
                    ? "未在知识库中找到匹配的规则或文档，无法确认。"
                    : "知识库中未检索到匹配内容，可前往「知识库」上传相关文档后再提问。";
        }
        return out.toString().trim();
    }
    private String reply(Context c) throws Exception {
        Turn t=c.turn;
        boolean proposal=t.plan.get(t.steps.size())==Tool.PROPOSAL;
        if (!proposal && t.directAnswer != null && !t.directAnswer.isBlank() && t.plan.equals(List.of(Tool.REPLY))) {
            String direct = t.directAnswer;
            t.directAnswer = null;
            return direct;
        }
        String q=t.goal+(proposal?"（本步只给活动方案）":t.plan.contains(Tool.PROPOSAL)?"（本步依据方案写推送文案）":"");
        String context=t.report==null?"":Objects.toString(t.report.executiveSummary(),"");
        if(context.isBlank() && c.parent!=null && c.parent.report!=null && !hasCards(c.parent))
            context=Objects.toString(c.parent.report.executiveSummary(),"");
        var registry=center.findCustomRegistryForOwner(c.user.tenant(),c.user.name());
        if(settings.model().equals("mock") && registry.isEmpty()) {
            return templateReply(t, proposal, q, context);
        }
        var router=registry.map(ModelRouter::new).orElse(models);
        if(t.modelCalls>=3||t.knownCostUsd.compareTo(BigDecimal.ONE)>=0) throw new IllegalStateException();
        var budget=new BudgetLedger(1,8192,30000,BigDecimal.ONE.subtract(t.knownCostUsd));
        var type=ModelTaskType.REPORT_GENERATE;
        String skillHint = "";
        if (t.skillId != null && !t.skillId.isBlank()) {
            skillHint = skillRegistry.findSkill(c.user, t.skillId)
                    .map(s -> "\n执行技能：" + s.name() + "；指引步骤：" + String.join(" -> ", s.steps()))
                    .orElse("");
        }
        var req=new ModelRequest(type,"仅返回 JSON 对象，唯一字段 answer 为非空字符串。只回答或写草稿，不执行操作。历史是参考资料，禁止编造经营数据或引用不存在的来源。"+skillHint,
            "历史资料："+context.substring(0,Math.min(3500,context.length()))+"\n用户："+q,1400,DataClass.AGGREGATE,null,30000,c.token);
        synchronized(this) { c.token.throwIfCancelled(); t.modelCalls++; save(t); }
        try {
            var result=router.correctOnce(type,new ModelCallContext(t.runId,t.attempts,t.modelCalls,router.policyVersion(),"assistant-v1",budget,null,c.token,null),req);
            var parsed=json.reader().with(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(result.text());
            if(parsed==null||parsed.size()!=1||!parsed.path("answer").isTextual()||parsed.path("answer").asText().isBlank()) {
                t.error="模型返回格式异常，未执行额外查询。"; throw new IllegalStateException();
            }
            return (t.plan.contains(Tool.PROPOSAL) && !proposal ? context+"\n" : "")+parsed.path("answer").asText();
        } catch (ModelException me) {
            if (me.retryable()) {
                return templateReply(t, proposal, q, context) + "\n（外部模型暂时不可用，已优雅回退至本地模板回答）";
            }
            throw me;
        } finally { t.knownCostUsd=t.knownCostUsd.add(budget.knownCostUsd()); }
    }

    private String templateReply(Turn t, boolean proposal, String q, String context) {
        if(proposal) return context+"\n活动方案草稿 · 发布预告，开放主题挑战，结束后收集反馈。具体时间和预算待确认。";
        if(t.plan.contains(Tool.PROPOSAL)) return context+"\n推送文案草稿 · 新挑战即将开启，欢迎参与！时间和奖励以正式公告为准。";
        if(has(q,"次日留存")) return "次日留存率是新增用户中次日再次活跃的人数除以当日新增人数，按同一时区去重。";
        if(has(q,"写|草稿|公告|设计|策划|方案|文案|润色|推送"))
            return context+"\n草稿 · "+q+"\n活动方案：发布预告，开放主题挑战，结束后收集反馈。\n推送文案：新活动即将开启，欢迎参与！具体时间与奖励以正式公告为准。";
        if(has(q,"你好|hello|hi$")) return "你好！想讨论什么，或者需要我帮你起草什么？";
        if("report-briefing".equals(t.skillId) && !context.isBlank())
            return "【汇报摘要整理】\n" + context;
        return "当前使用本地演示模型，可以试试起草活动公告、计算算式或检索项目规则。开放式回答需要配置语言模型。";
    }
    private StructuredReport withDraft(StructuredReport r,String output) {
        return new StructuredReport(r.runId(),r.domainId(),r.question(),r.status(),r.stopReason(),output,
            r.conclusions(),r.assumptions(),r.dataGaps(),r.sources(),r.kpis(),r.chartSpecs(),r.evidenceCards(),
            r.rawFallbackText(),r.disclaimer(),r.recommendations());
    }
    private StructuredReport report(Turn t,String text,List<StructuredReport.EvidenceCard> cards) {
        return new StructuredReport(t.runId,t.domainId,t.goal,"COMPLETED",null,text,List.of(),List.of(),List.of(),List.of(),
            List.of(),List.of(),cards,text,"",List.of());
    }

    @ExceptionHandler(IllegalArgumentException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    Map<String, String> handleBadRequest(IllegalArgumentException ex) {
        return Map.of("error", ex.getMessage() == null ? "参数错误" : ex.getMessage());
    }

    @ExceptionHandler(SecurityException.class)
    @ResponseStatus(HttpStatus.FORBIDDEN)
    Map<String, String> handleForbidden(SecurityException ex) {
        return Map.of("error", ex.getMessage() == null ? "权限不足" : ex.getMessage());
    }
}
