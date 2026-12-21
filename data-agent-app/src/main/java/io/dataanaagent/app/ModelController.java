package io.dataanaagent.app;

import java.security.Principal;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/models")
class ModelController {

    private final ModelCenterService service;
    private final Access access;

    ModelController(ModelCenterService service, Access access) {
        this.service = service;
        this.access = access;
    }

    record ToggleRequest(boolean enabled) {}
    record RolesUpdateRequest(List<ModelCenterService.RoleUpdateItem> roles) {}
    record OverviewResponse(List<ModelCenterService.ModelConfigView> models,
                            List<ModelCenterService.RoleBindingView> roles) {}

    @GetMapping
    OverviewResponse list(Principal principal) {
        var account = access.account(principal.getName());
        return new OverviewResponse(service.listModels(account), service.listRoles(account));
    }

    @PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE)
    @ResponseStatus(HttpStatus.CREATED)
    ModelCenterService.ModelConfigView create(Principal principal,
                                              @RequestBody ModelCenterService.UpsertModelRequest req) {
        return service.createModel(access.account(principal.getName()), req);
    }

    @PutMapping(path = "/{id}", consumes = MediaType.APPLICATION_JSON_VALUE)
    ModelCenterService.ModelConfigView update(Principal principal,
                                              @PathVariable("id") String id,
                                              @RequestBody ModelCenterService.UpsertModelRequest req) {
        return service.updateModel(access.account(principal.getName()), id, req);
    }

    @PostMapping(path = "/{id}/toggle", consumes = MediaType.APPLICATION_JSON_VALUE)
    ModelCenterService.ModelConfigView toggle(Principal principal,
                                              @PathVariable("id") String id,
                                              @RequestBody ToggleRequest req) {
        return service.toggleModel(access.account(principal.getName()), id, req.enabled());
    }

    @DeleteMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void delete(Principal principal, @PathVariable("id") String id) {
        service.deleteModel(access.account(principal.getName()), id);
    }

    @PostMapping(path = "/{id}/test", consumes = MediaType.APPLICATION_JSON_VALUE)
    ModelCenterService.TestResultView test(Principal principal, @PathVariable("id") String id) {
        return service.testModel(access.account(principal.getName()), id);
    }

    @PutMapping(path = "/roles", consumes = MediaType.APPLICATION_JSON_VALUE)
    List<ModelCenterService.RoleBindingView> updateRoles(Principal principal,
                                                         @RequestBody RolesUpdateRequest req) {
        return service.updateRoles(access.account(principal.getName()),
                req == null || req.roles() == null ? List.of() : req.roles());
    }

    @GetMapping("/usage")
    ModelCenterService.UsageReportView usage(Principal principal) {
        return service.usageReport(access.account(principal.getName()));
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
