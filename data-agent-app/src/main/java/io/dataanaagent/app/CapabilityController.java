package io.dataanaagent.app;

import java.security.Principal;
import java.util.*;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.*;

/**
 * v0.7 能力扩展体系统一管理接口（Tools / Skills / MCP / 审计），
 * 严格遵循服务端 Basic 鉴权与租户/所有者隔离。
 */
@RestController
@RequestMapping("/api/capabilities")
class CapabilityController {

    private final Access access;
    private final ToolRegistryService tools;
    private final SkillRegistryService skills;
    private final McpConnectorService mcp;
    private final ModelCenterService modelCenter;
    private final AgentSettings settings;

    CapabilityController(Access access, ToolRegistryService tools, SkillRegistryService skills,
                         McpConnectorService mcp, ModelCenterService modelCenter, AgentSettings settings) {
        this.access = access;
        this.tools = tools;
        this.skills = skills;
        this.mcp = mcp;
        this.modelCenter = modelCenter;
        this.settings = settings;
    }

    record ToggleRequest(boolean enabled) {}
    record ValidateToolRequest(String toolId, Map<String, Object> arguments) {}
    record InvokeMcpRequest(String toolName, Map<String, Object> arguments) {}
    record LlmStatus(boolean realModelConfigured, String activeSource, String summary) {}
    record OverviewResponse(
            List<ToolRegistryService.ToolMetadata> tools,
            List<SkillRegistryService.SkillDefinition> skills,
            List<McpConnectorService.ConnectorView> connectors,
            List<ToolRegistryService.ToolAuditEntry> audits,
            LlmStatus llmStatus
    ) {}

    @GetMapping("/overview")
    OverviewResponse overview(Principal principal) {
        var account = access.account(principal.getName());
        var skillTools = skills.asToolMetadata(account);
        var mcpTools = mcp.asToolMetadata(account);
        boolean hasOwnerModel = modelCenter.findCustomRegistryForOwner(account.tenant(), account.name()).isPresent();
        boolean hasBootModel = "openai".equalsIgnoreCase(settings.model());
        boolean configured = hasOwnerModel || hasBootModel;
        String source = hasOwnerModel ? "MODEL_CENTER" : (hasBootModel ? "ENV_CONFIG" : "MOCK_FALLBACK");
        String summary = hasOwnerModel
                ? "已接入模型中心自定义 OpenAI 兼容模型（支持自主决策与回答，失败优雅回退）"
                : hasBootModel
                ? "已通过启动配置/环境变量接入 OpenAI 兼容模型（支持自主决策与回答，失败优雅回退）"
                : "未配置外部模型密钥，当前使用本地规则决策与演示模板（可在模型中心或环境变量配置）";
        return new OverviewResponse(
                tools.listAllTools(account, skillTools, mcpTools),
                skills.listSkills(account),
                mcp.listConnectors(account),
                tools.listRecentAudits(account, 40),
                new LlmStatus(configured, source, summary)
        );
    }

    @GetMapping("/tools")
    List<ToolRegistryService.ToolMetadata> listTools(Principal principal) {
        var account = access.account(principal.getName());
        return tools.listAllTools(account, skills.asToolMetadata(account), mcp.asToolMetadata(account));
    }

    @PostMapping(path = "/tools/{toolId}/toggle", consumes = MediaType.APPLICATION_JSON_VALUE)
    ToolRegistryService.ToolMetadata toggleTool(Principal principal,
                                                @PathVariable("toolId") String toolId,
                                                @RequestBody ToggleRequest req) {
        var account = access.account(principal.getName());
        List<ToolRegistryService.ToolMetadata> extra = new ArrayList<>();
        extra.addAll(skills.asToolMetadata(account));
        extra.addAll(mcp.asToolMetadata(account));
        return tools.toggleTool(account, toolId, req.enabled(), extra);
    }

    @PostMapping(path = "/tools/validate", consumes = MediaType.APPLICATION_JSON_VALUE)
    ToolRegistryService.ValidationResult validateTool(Principal principal,
                                                      @RequestBody ValidateToolRequest req) {
        var account = access.account(principal.getName());
        List<ToolRegistryService.ToolMetadata> extra = new ArrayList<>();
        extra.addAll(skills.asToolMetadata(account));
        extra.addAll(mcp.asToolMetadata(account));
        return tools.validateInvocation(account, req == null ? null : req.toolId(),
                req == null ? Map.of() : req.arguments(), ToolRegistryService.RiskLevel.L2, extra);
    }

    @GetMapping("/skills")
    List<SkillRegistryService.SkillDefinition> listSkills(Principal principal) {
        return skills.listSkills(access.account(principal.getName()));
    }

    @PostMapping(path = "/skills", consumes = MediaType.APPLICATION_JSON_VALUE)
    @ResponseStatus(HttpStatus.CREATED)
    SkillRegistryService.SkillDefinition createSkill(Principal principal,
                                                     @RequestBody SkillRegistryService.CreateSkillRequest req) {
        return skills.createCustomSkill(access.account(principal.getName()), req);
    }

    @PostMapping(path = "/skills/{skillId}/toggle", consumes = MediaType.APPLICATION_JSON_VALUE)
    SkillRegistryService.SkillDefinition toggleSkill(Principal principal,
                                                     @PathVariable("skillId") String skillId,
                                                     @RequestBody ToggleRequest req) {
        return skills.toggleSkill(access.account(principal.getName()), skillId, req.enabled());
    }

    @DeleteMapping("/skills/{skillId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void deleteSkill(Principal principal, @PathVariable("skillId") String skillId) {
        skills.deleteCustomSkill(access.account(principal.getName()), skillId);
    }

    @GetMapping("/mcp")
    List<McpConnectorService.ConnectorView> listConnectors(Principal principal) {
        return mcp.listConnectors(access.account(principal.getName()));
    }

    @PostMapping(path = "/mcp", consumes = MediaType.APPLICATION_JSON_VALUE)
    @ResponseStatus(HttpStatus.CREATED)
    McpConnectorService.ConnectorView createConnector(Principal principal,
                                                      @RequestBody McpConnectorService.CreateConnectorRequest req) {
        return mcp.createConnector(access.account(principal.getName()), req);
    }

    @PostMapping(path = "/mcp/{connectorId}/toggle", consumes = MediaType.APPLICATION_JSON_VALUE)
    McpConnectorService.ConnectorView toggleConnector(Principal principal,
                                                      @PathVariable("connectorId") String connectorId,
                                                      @RequestBody ToggleRequest req) {
        return mcp.toggleConnector(access.account(principal.getName()), connectorId, req.enabled());
    }

    @PostMapping(path = "/mcp/{connectorId}/test", consumes = MediaType.APPLICATION_JSON_VALUE)
    McpConnectorService.TestConnectorResult testConnector(Principal principal,
                                                          @PathVariable("connectorId") String connectorId) {
        return mcp.testAndSync(access.account(principal.getName()), connectorId);
    }

    @PostMapping(path = "/mcp/{connectorId}/invoke", consumes = MediaType.APPLICATION_JSON_VALUE)
    McpConnectorService.InvokeToolResult invokeMcp(Principal principal,
                                                   @PathVariable("connectorId") String connectorId,
                                                   @RequestBody InvokeMcpRequest req) {
        if (req == null || req.toolName() == null || req.toolName().isBlank()) {
            throw new IllegalArgumentException("请指定要调用的 MCP 工具名称");
        }
        return mcp.invokeTool(access.account(principal.getName()), connectorId, req.toolName().trim(), req.arguments());
    }

    @DeleteMapping("/mcp/{connectorId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void deleteConnector(Principal principal, @PathVariable("connectorId") String connectorId) {
        mcp.deleteConnector(access.account(principal.getName()), connectorId);
    }

    @GetMapping("/audits")
    List<ToolRegistryService.ToolAuditEntry> audits(Principal principal,
                                                    @RequestParam(value = "limit", defaultValue = "40") int limit) {
        return tools.listRecentAudits(access.account(principal.getName()), limit);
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

    @ExceptionHandler(SecurityException.class)
    @ResponseStatus(HttpStatus.FORBIDDEN)
    Map<String, String> forbidden(SecurityException ex) {
        return Map.of("error", ex.getMessage() == null ? "无权限执行该操作" : ex.getMessage());
    }
}
