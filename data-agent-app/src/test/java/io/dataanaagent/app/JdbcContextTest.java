package io.dataanaagent.app;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.dataanaagent.learning.model.*;
import io.dataanaagent.spi.storage.SessionMemory;
import java.nio.file.Path;
import java.time.Instant;
import java.util.*;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import static org.assertj.core.api.Assertions.*;
import static io.dataanaagent.learning.model.ExperienceStatus.*;

class JdbcContextTest {
    private JdbcContext open(Path dir) {
        var source = new DriverManagerDataSource("jdbc:h2:file:" + dir.resolve("store"), "sa", "");
        Flyway.configure().dataSource(source).load().migrate();
        return new JdbcContext(new JdbcTemplate(source), new ObjectMapper().findAndRegisterModules());
    }

    @Test void reloadsSessionAndScopedLessons(@TempDir Path dir) {
        var db = open(dir);
        var now = Instant.now();
        var memory = new SessionMemory("t","alice","s","saas","r","goal",
                Map.of("tier","pro"), List.of("MRR"), List.of(), now);
        db.save(memory);
        db.save(new Experience("e", ExperienceScope.USER, CANDIDATE,"t","saas",null,"alice",
                "title","lesson",List.of(),1,.8,"r",now,now.plusSeconds(60)));
        assertThatThrownBy(() -> db.transitionStatus("e", ACTIVE)).isInstanceOf(IllegalStateException.class);
        db.transitionStatus("e", VERIFIED);
        db.transitionStatus("e", ACTIVE);
        var next = open(dir);
        assertThat(next.load("t","alice","s")).contains(memory);
        assertThat(next.load("t","bob","s")).isEmpty();
        assertThat(next.load("other","alice","s")).isEmpty();
        assertThat(next.queryActive("t","saas",null,"alice",now)).hasSize(1);
        assertThat(next.queryActive("t","saas",null,"bob",now)).isEmpty();
        assertThat(next.queryActive("other","saas",null,"alice",now)).isEmpty();
        assertThat(next.queryActive("t","ecommerce",null,"alice",now)).isEmpty();
        assertThat(next.queryActive("t","saas",null,"alice",now.plusSeconds(61))).isEmpty();
    }
}
