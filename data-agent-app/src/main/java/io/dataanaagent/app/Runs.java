package io.dataanaagent.app;

import io.dataanaagent.runtime.coordinator.AgentRuntime;
import io.dataanaagent.runtime.stream.EventStreamService;
import io.dataanaagent.spi.event.*;
import io.dataanaagent.spi.storage.*;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.io.*;
import java.security.Principal;
import java.util.Map;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@RestController
@RequestMapping("/api/runs")
class Runs {
    private final AgentRuntime runtime;
    private final Access access;
    private final Assistant assistant;
    private final EventStreamService events;

    private final JdbcContext context;
    private final DataSourceService dataSources;

    Runs(Assistant assistant, AgentRuntime runtime, Access access, EventStreamService events, JdbcContext context, DataSourceService dataSources) {
        this.assistant=assistant;
        this.context = context;
        this.dataSources = dataSources;
        this.runtime = runtime;
        this.access = access;
        this.events = events;
    }

    record Create(@NotBlank @Size(max=64) String domainId,
                  @NotBlank @Size(max=64) String sessionId,
                  @NotBlank @Size(max=128) String clientRequestId,
                  @NotBlank @Size(max=2000) String goal,
                  @Pattern(regexp="quick|standard|deep") String mode) {}
    record Answer(@NotBlank @Size(max=128) String questionId, @NotBlank @Size(max=2000) String answer) {}
    record View(String runId, String domainId, String sessionId, String state, String pendingQuestionId,
                io.dataanaagent.core.evidence.StructuredReport report) {}

    private View view(RunRecord r) {
        return new View(r.runId(), r.domainId(), r.sessionId(), r.state().name(),
                r.state().isTerminal() ? null : r.pendingQuestionId(), runtime.extractReport(r));
    }

    private RunRecord owned(String id, AgentSettings.Account a) {
        return runtime.findRun(id).filter(r -> a.allowed(AssistantPlan.Tool.ANALYSIS) && dataSources.canAccessDomain(a.tenant(),a.name(),r.domainId())).filter(r -> a.tenant().equals(r.tenantId()) && a.name().equals(r.ownerId()))
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
    }

    @PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE)
    @ResponseStatus(HttpStatus.ACCEPTED)
    View create(Principal principal, @Valid @RequestBody Create request) {
        var a = access.account(principal.getName());
        if (!a.allowed(AssistantPlan.Tool.ANALYSIS) || !dataSources.canAccessDomain(a.tenant(), a.name(), request.domainId())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "No access to datasource: " + request.domainId());
        }
        var r = runtime.createRun(new AgentRuntime.CreateRunRequest(a.tenant(), a.name(), request.sessionId(),
                request.domainId(), request.goal(), request.mode(), request.clientRequestId(), null, Map.of(), false));
        if (!r.sessionId().equals(request.sessionId())) throw new ResponseStatusException(HttpStatus.CONFLICT);
        return view(r);
    }

    @GetMapping
    java.util.List<JdbcContext.Item> history(Principal principal, @RequestParam(value="offset", defaultValue="0") int offset) {
        if (offset < 0) throw new IllegalArgumentException();
        return context.history(access.account(principal.getName()), offset);
    }

    record Organization(@Size(max=120) String title, boolean pinned, boolean archived, boolean removed) {}
    record ChartEdit(@NotBlank @Size(max=2000) String prompt,
                     @NotNull @Pattern(regexp="bar|line|pie") String kind, @Min(0) int index) {}

    @PostMapping("/{id}/organization")
    Organization organize(Principal principal, @PathVariable("id") String id, @Valid @RequestBody Organization change) {
        var account = access.account(principal.getName());
        if(id.startsWith("t-")) {
            var t=assistant.owned(account,id);
            context.organize(account,t.domainId,t.sessionId,change);
        } else {
            var r=owned(id,account);
            context.organize(account,r.domainId(),r.sessionId(),change);
        }
        return change;
    }

    @PostMapping("/{id}/charts")
    ChartEdit append(Principal principal, @PathVariable("id") String id, @Valid @RequestBody ChartEdit edit) {
        var user=access.account(principal.getName());
        if(!user.allowed(AssistantPlan.Tool.EDIT)) throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        var report = id.startsWith("t-") ? assistant.owned(user,id).report : runtime.extractReport(owned(id, user));
        if (report == null || edit.index() >= report.evidenceCards().size())
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        context.appendChart(id, edit);
        return edit;
    }

    @GetMapping("/{id}/charts")
    java.util.List<ChartEdit> charts(Principal principal, @PathVariable("id") String id) {
        if(id.startsWith("t-")) assistant.owned(access.account(principal.getName()),id);
        else owned(id, access.account(principal.getName()));
        return context.charts(id);
    }

    @GetMapping("/{id}")
    View get(Principal principal, @PathVariable("id") String id) {
        return view(owned(id, access.account(principal.getName())));
    }

    @PostMapping(path="/{id}/cancel", consumes=MediaType.APPLICATION_JSON_VALUE)
    View cancel(Principal principal, @PathVariable("id") String id) {
        var a = access.account(principal.getName());
        owned(id, a);
        return view(runtime.cancelRun(id, a.tenant(), a.name()));
    }

    @PostMapping(path="/{id}/clarify", consumes=MediaType.APPLICATION_JSON_VALUE)
    View clarify(Principal principal, @PathVariable("id") String id, @Valid @RequestBody Answer body) {
        var a = access.account(principal.getName());
        var r = owned(id, a);
        if (!"WAITING_USER".equals(r.state().name()) || !body.questionId().equals(r.pendingQuestionId())) throw new ResponseStatusException(HttpStatus.CONFLICT);
        try {
            return view(runtime.answerClarification(id, a.tenant(), a.name(), body.questionId(), body.answer()));
        } catch (IllegalArgumentException stale) {
            throw new ResponseStatusException(HttpStatus.CONFLICT);
        }
    }

    @GetMapping(path="/{id}/events", produces=MediaType.TEXT_EVENT_STREAM_VALUE)
    SseEmitter stream(Principal principal, @PathVariable("id") String id,
                      @RequestHeader(value="Last-Event-ID", required=false) Long last,
                      @RequestParam(value="afterSeq", defaultValue="0") long after) {
        var a = access.account(principal.getName());
        owned(id, a);
        long cursor = last == null ? after : last;
        if (cursor < 0) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        var emitter = new SseEmitter(120000L);
        var sub = events.registerPending(id, cursor, new EventSubscriber() {
            public void onEvent(EventEnvelope e) {
                send(SseEmitter.event().id(Long.toString(e.seq())).name(e.eventType()).data(e.payload()));
            }
            public void onComplete() { emitter.complete(); }
            public void onHeartbeat(long timestamp) { send(SseEmitter.event().comment("heartbeat")); }
            private void send(SseEmitter.SseEventBuilder event) {
                try {
                    emitter.send(event);
                } catch (IOException failure) {
                    throw new UncheckedIOException(failure);
                }
            }
        }, () -> runtime.findRun(id).filter(r -> a.tenant().equals(r.tenantId()) && a.name().equals(r.ownerId())).isPresent());
        emitter.onCompletion(sub::unsubscribe);
        emitter.onTimeout(sub::unsubscribe);
        emitter.onError(error -> sub.unsubscribe());
        try {
            sub.activate(1000);
        } catch (RuntimeException failure) {
            sub.unsubscribe();
            throw failure;
        }
        return emitter;
    }

    @ExceptionHandler(RunRepository.IdempotencyConflictException.class)
    @ResponseStatus(HttpStatus.CONFLICT)
    void conflict() {}

    @ExceptionHandler(SecurityException.class)
    @ResponseStatus(HttpStatus.FORBIDDEN)
    void denied() {}

    @ExceptionHandler(IllegalArgumentException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    void invalid() {}
}
