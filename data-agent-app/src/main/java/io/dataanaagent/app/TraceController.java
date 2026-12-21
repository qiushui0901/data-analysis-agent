package io.dataanaagent.app;

import io.dataanaagent.spi.storage.RunRecord;
import java.security.Principal;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.*;

@RestController
class TraceController {

    private final TraceAndFeedbackService service;
    private final Access access;

    TraceController(TraceAndFeedbackService service, Access access) {
        this.service = service;
        this.access = access;
    }

    @GetMapping("/api/traces")
    List<TraceAndFeedbackService.TraceOverview> list(Principal principal,
                                                     @RequestParam(value = "limit", defaultValue = "40") int limit) {
        return service.listTraces(access.account(principal.getName()), limit);
    }

    @GetMapping("/api/traces/{runId}")
    TraceAndFeedbackService.TraceDetailView detail(Principal principal, @PathVariable("runId") String runId) {
        return service.getTraceDetail(access.account(principal.getName()), runId);
    }

    @PostMapping(path = "/api/traces/{runId}/rerun", consumes = MediaType.APPLICATION_JSON_VALUE)
    @ResponseStatus(HttpStatus.ACCEPTED)
    Map<String, Object> rerun(Principal principal, @PathVariable("runId") String runId) {
        RunRecord next = service.rerun(access.account(principal.getName()), runId);
        return Map.of("runId", next.runId(), "domainId", next.domainId(),
                "sessionId", next.sessionId(), "goal", next.goal(), "state", next.state().name());
    }

    @PostMapping(path = "/api/runs/{runId}/feedback", consumes = MediaType.APPLICATION_JSON_VALUE)
    @ResponseStatus(HttpStatus.CREATED)
    TraceAndFeedbackService.FeedbackView submitFeedback(Principal principal,
                                                        @PathVariable("runId") String runId,
                                                        @RequestBody TraceAndFeedbackService.FeedbackRequest req) {
        return service.submitFeedback(access.account(principal.getName()), runId, req);
    }

    @GetMapping("/api/runs/{runId}/feedback")
    List<TraceAndFeedbackService.FeedbackView> listRunFeedback(Principal principal,
                                                               @PathVariable("runId") String runId) {
        return service.listFeedbackForRun(access.account(principal.getName()), runId);
    }

    @GetMapping("/api/feedback")
    List<TraceAndFeedbackService.FeedbackView> listAllFeedback(Principal principal) {
        return service.listAllFeedback(access.account(principal.getName()));
    }

    @ExceptionHandler(NoSuchElementException.class)
    @ResponseStatus(HttpStatus.NOT_FOUND)
    Map<String, String> notFound(NoSuchElementException ex) {
        return Map.of("error", ex.getMessage());
    }

    @ExceptionHandler(IllegalArgumentException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    Map<String, String> badRequest(IllegalArgumentException ex) {
        return Map.of("error", ex.getMessage());
    }
}
