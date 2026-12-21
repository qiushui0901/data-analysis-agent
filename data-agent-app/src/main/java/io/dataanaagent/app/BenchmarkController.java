package io.dataanaagent.app;

import java.security.Principal;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/benchmarks")
class BenchmarkController {

    private final BenchmarkSuiteService service;
    private final Access access;

    BenchmarkController(BenchmarkSuiteService service, Access access) {
        this.service = service;
        this.access = access;
    }

    record RunRequest(String suiteName) {}

    @GetMapping("/cases")
    List<BenchmarkSuiteService.BenchmarkCaseDef> cases(Principal principal) {
        access.account(principal.getName());
        return BenchmarkSuiteService.standard100Cases();
    }

    @PostMapping(path = "/run", consumes = MediaType.APPLICATION_JSON_VALUE)
    @ResponseStatus(HttpStatus.CREATED)
    BenchmarkSuiteService.BenchmarkRunView run(Principal principal,
                                               @RequestBody(required = false) RunRequest req) {
        return service.executeAndPersist(access.account(principal.getName()),
                req == null ? null : req.suiteName());
    }

    @GetMapping("/runs")
    List<BenchmarkSuiteService.BenchmarkRunView> listRuns(Principal principal) {
        return service.listRuns(access.account(principal.getName()));
    }

    @GetMapping("/runs/{benchId}")
    BenchmarkSuiteService.BenchmarkRunView detail(Principal principal, @PathVariable("benchId") String benchId) {
        return service.getRunDetail(access.account(principal.getName()), benchId);
    }

    @ExceptionHandler(NoSuchElementException.class)
    @ResponseStatus(HttpStatus.NOT_FOUND)
    Map<String, String> notFound(NoSuchElementException ex) {
        return Map.of("error", ex.getMessage());
    }
}
