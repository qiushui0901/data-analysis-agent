package io.dataanaagent.app;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.Principal;
import java.util.*;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

@RestController
@RequestMapping("/api/datasources")
class DataSourceController {

    private final DataSourceService service;
    private final Access access;

    DataSourceController(DataSourceService service, Access access) {
        this.service = service;
        this.access = access;
    }

    record ConfirmRequest(List<String> itemIds) {}

    @GetMapping
    List<DataSourceService.DataSourceView> list(Principal principal) {
        return service.listForUser(access.account(principal.getName()));
    }

    @PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE)
    @ResponseStatus(HttpStatus.CREATED)
    DataSourceService.SemanticCenterView createJdbc(Principal principal,
                                                    @RequestBody DataSourceService.CreateJdbcRequest req) {
        return service.createJdbcDataSource(access.account(principal.getName()), req);
    }

    @PostMapping(path = "/test", consumes = MediaType.APPLICATION_JSON_VALUE)
    DataSourceService.ConnectionTestView testAdHoc(Principal principal,
                                                   @RequestBody DataSourceService.CreateJdbcRequest req) {
        access.account(principal.getName());
        return service.testJdbcConnection(req);
    }

    @PostMapping(path = "/{id}/test", consumes = MediaType.APPLICATION_JSON_VALUE)
    DataSourceService.ConnectionTestView testExisting(Principal principal, @PathVariable("id") String id) {
        return service.testExisting(access.account(principal.getName()), id);
    }

    @PostMapping(path = "/csv", consumes = MediaType.APPLICATION_JSON_VALUE)
    @ResponseStatus(HttpStatus.CREATED)
    DataSourceService.SemanticCenterView createCsvJson(Principal principal,
                                                       @RequestBody DataSourceService.CreateCsvJsonRequest req) throws IOException {
        Map<String, String> files = new LinkedHashMap<>();
        if (req != null && req.files() != null) {
            for (var f : req.files()) {
                if (f != null && f.fileName() != null && !f.fileName().isBlank()) {
                    files.put(f.fileName(), f.content() == null ? "" : f.content());
                }
            }
        }
        return service.createCsvDataSource(access.account(principal.getName()),
                req == null ? null : req.name(), files);
    }

    @PostMapping(path = "/csv/upload", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @ResponseStatus(HttpStatus.CREATED)
    DataSourceService.SemanticCenterView createCsvMultipart(Principal principal,
                                                            @RequestParam("name") String name,
                                                            @RequestParam("files") MultipartFile[] files) throws IOException {
        Map<String, String> map = new LinkedHashMap<>();
        if (files != null) {
            for (MultipartFile f : files) {
                if (f != null && !f.isEmpty()) {
                    String fname = f.getOriginalFilename() == null ? "table.csv" : f.getOriginalFilename();
                    map.put(fname, new String(f.getBytes(), StandardCharsets.UTF_8));
                }
            }
        }
        return service.createCsvDataSource(access.account(principal.getName()), name, map);
    }

    @PostMapping(path = "/{id}/refresh", consumes = MediaType.APPLICATION_JSON_VALUE)
    DataSourceService.SemanticCenterView refresh(Principal principal, @PathVariable("id") String id) throws IOException {
        return service.refreshMetadata(access.account(principal.getName()), id);
    }

    @DeleteMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void delete(Principal principal, @PathVariable("id") String id) {
        service.deleteDataSource(access.account(principal.getName()), id);
    }

    @GetMapping("/{id}/semantic")
    DataSourceService.SemanticCenterView semantic(Principal principal, @PathVariable("id") String id) {
        return service.getSemanticCenter(access.account(principal.getName()), id);
    }

    @PostMapping(path = "/{id}/semantic", consumes = MediaType.APPLICATION_JSON_VALUE)
    @ResponseStatus(HttpStatus.CREATED)
    DatabaseUnderstandingService.SemanticItemView addSemantic(Principal principal,
                                                              @PathVariable("id") String id,
                                                              @RequestBody DatabaseUnderstandingService.SemanticUpsertRequest req) {
        return service.addSemanticItem(access.account(principal.getName()), id, req);
    }

    @PutMapping(path = "/{id}/semantic/{itemId}", consumes = MediaType.APPLICATION_JSON_VALUE)
    DatabaseUnderstandingService.SemanticItemView updateSemantic(Principal principal,
                                                                 @PathVariable("id") String id,
                                                                 @PathVariable("itemId") String itemId,
                                                                 @RequestBody DatabaseUnderstandingService.SemanticUpsertRequest req) {
        return service.updateSemanticItem(access.account(principal.getName()), id, itemId, req);
    }

    @PostMapping(path = "/{id}/semantic/confirm-all", consumes = MediaType.APPLICATION_JSON_VALUE)
    Map<String, Object> confirmAll(Principal principal,
                                   @PathVariable("id") String id,
                                   @RequestBody(required = false) ConfirmRequest req) {
        int count = service.confirmSemanticItems(access.account(principal.getName()), id,
                req == null ? List.of() : req.itemIds());
        return Map.of("confirmed", count);
    }

    @ExceptionHandler(NoSuchElementException.class)
    @ResponseStatus(HttpStatus.NOT_FOUND)
    Map<String, String> notFound(NoSuchElementException ex) {
        return Map.of("error", ex.getMessage());
    }

    @ExceptionHandler({IllegalArgumentException.class, IllegalStateException.class})
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    Map<String, String> badRequest(RuntimeException ex) {
        return Map.of("error", ex.getMessage());
    }
}
