package io.dataanaagent.app;

import io.dataanaagent.spi.security.AuthorizationProvider;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.context.annotation.*;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.userdetails.*;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.provisioning.InMemoryUserDetailsManager;
import org.springframework.security.web.SecurityFilterChain;

@Configuration(proxyBeanMethods = false)
class Access {
    private final Map<String, AgentSettings.Account> accounts;

    Access(AgentSettings settings) {
        accounts = settings.accounts().stream().collect(Collectors.toUnmodifiableMap(
                AgentSettings.Account::name, Function.identity()));
    }

    AgentSettings.Account account(String name) {
        var account = accounts.get(name);
        if (account == null) throw new SecurityException();
        return account;
    }

    @Bean AuthorizationProvider permissions(org.springframework.beans.factory.ObjectProvider<DataSourceService> dataSources) {
        return (tenant, owner, domain, permission, scope) -> {
            if (!accounts.containsKey(owner) || !accounts.get(owner).tenant().equals(tenant)) return false;
            if (!accounts.get(owner).allowed(AssistantPlan.Tool.ANALYSIS)) return false;
            DataSourceService ds = dataSources.getIfAvailable();
            return ds == null || ds.canAccessDomain(tenant, owner, domain);
        };
    }

    @Bean UserDetailsService users() {
        var encoder = new BCryptPasswordEncoder();
        var users = new InMemoryUserDetailsManager();
        for (var a : accounts.values()) {
            if (a.password() == null || a.password().isBlank())
                throw new IllegalArgumentException("Set DEMO_PASSWORD or configure agent.accounts");
            users.createUser(User.withUsername(a.name()).roles("ANALYST")
                    .password("{bcrypt}" + encoder.encode(a.password())).build());
        }
        return users;
    }

    @Bean SecurityFilterChain security(HttpSecurity http) throws Exception {
        // All mutations require application/json, including cancellation. No CORS.
        return http.csrf(c -> c.disable())
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(a -> a.requestMatchers("/actuator/health", "/", "/index.html", "/app.js", "/platform.js", "/workbench.js", "/workbench.css", "/app.css", "/favicon.svg", "/favicon.ico", "/vendor/**").permitAll()
                        .anyRequest().authenticated())
                .httpBasic(org.springframework.security.config.Customizer.withDefaults()).build();
    }
}
