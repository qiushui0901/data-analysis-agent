package io.dataanaagent.app;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

@ConfigurationProperties("agent")
@Validated
record AgentSettings(@NotBlank String root, @Min(2) @Max(32) int workers,
                     @Min(100) long pollMs, @NotNull Duration lease,
                     @NotEmpty List<@Valid Account> accounts,
                     @Pattern(regexp="mock|openai") String model,
                     @NotBlank String planner, @NotBlank String reviewer, String baseUrl, String apiKey,
                     @Min(1000) @Max(300000) int timeoutMs, @Min(100) int connectMs, boolean sendEffort) {
    @Override public String toString() { return "AgentSettings[model=" + model + "]"; }
    Path directory() { return Path.of(root).toAbsolutePath().normalize(); }
    record Account(@NotNull @Pattern(regexp="[A-Za-z0-9_-]{1,64}") String name,
                   @NotNull @Pattern(regexp="[A-Za-z0-9_-]{1,64}") String tenant,
                   String password, List<AssistantPlan.Tool> assistantTools) {
        boolean allowed(AssistantPlan.Tool tool) {
            return assistantTools == null || assistantTools.contains(tool) ||
                tool == AssistantPlan.Tool.DENY || tool == AssistantPlan.Tool.CLARIFY || tool == AssistantPlan.Tool.STATUS;
        }
        @Override public String toString() { return name; }
    }
}
