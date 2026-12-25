package io.dataanaagent.app;

import io.dataanaagent.runtime.coordinator.RunScheduler;
import io.dataanaagent.spi.storage.RunRepository;
import io.dataanaagent.learning.ExperienceStore;
import io.dataanaagent.learning.model.ExperienceScope;
import java.time.Duration;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"agent.root=..", "agent.workers=2", "agent.model=mock",
                "spring.datasource.url=jdbc:h2:mem:testboot;DB_CLOSE_ON_EXIT=FALSE"})
class AgentApplicationTest {
    static final String password = UUID.randomUUID().toString();

    @DynamicPropertySource
    static void settings(DynamicPropertyRegistry registry) {
        registry.add("agent.accounts[0].password", () -> password);
        registry.add("agent.accounts[0].name", () -> "tester");
        registry.add("agent.accounts[0].tenant", () -> "synthetic");
    }

    @Autowired TestRestTemplate client;
    @Autowired RunRepository repo;
    @Autowired RunScheduler scheduler;
    @Autowired RuntimeConfig.Catalog catalog;
    @Autowired ExperienceStore experiences;

    @Test void assemblesPluginsAndRunsToCompletion() {
        assertThat(scheduler.workerThreads()).isEqualTo(2);
        assertThat(catalog.domains().keySet()).contains("ecommerce", "saas");
        assertThat(catalog.tools()).containsKey("sql.query");
        var api = client.withBasicAuth("tester", password);
        var body = Map.of("domainId","ecommerce", "sessionId","session", "goal","GMV",
                "clientRequestId","request", "ownerId","spoof", "tenantId","spoof");
        var created = api.postForEntity("/api/runs", body, Runs.View.class);
        assertThat(created.getStatusCode().value()).isEqualTo(202);
        var id = created.getBody().runId();
        var run = repo.findRun(id).orElseThrow();
        assertThat(run.ownerId()).isEqualTo("tester");
        assertThat(run.tenantId()).isEqualTo("synthetic");
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> {
            assertThat(repo.findRun(id).orElseThrow().state().name()).isEqualTo("COMPLETED");
            assertThat(experiences.listByScope(ExperienceScope.USER)).isNotEmpty();
        });
        assertThat(api.postForObject("/api/runs", body, Runs.View.class).runId()).isEqualTo(id);
        var path = "/api/runs/" + id;
        var edit = new Runs.ChartEdit("换成折线图", "line", 0);
        api.postForObject(path + "/charts", edit, Runs.ChartEdit.class);
        assertThat(api.getForObject(path + "/charts", Runs.ChartEdit[].class)).containsExactly(edit);
        assertThat(api.postForEntity(path + "/charts",
                new Runs.ChartEdit("换图", "bar", 1000), String.class).getStatusCode().value()).isEqualTo(400);
        api.postForObject(path + "/organization",
                new Runs.Organization("测试标题", true, true, false), Runs.Organization.class);
        assertThat(api.getForObject("/api/runs", JdbcContext.Item[].class)).anyMatch(item ->
                id.equals(item.runId()) && item.pinned() && item.archived() && "测试标题".equals(item.title()));
        api.postForObject(path + "/organization",
                new Runs.Organization(null, false, false, true), Runs.Organization.class);
        assertThat(api.getForObject("/api/runs", JdbcContext.Item[].class)).noneMatch(item -> id.equals(item.runId()));
        assertThat(repo.listEventsAfter(id, 0, 200)).filteredOn(e -> "done".equals(e.eventType())).hasSize(1);
    }
}
