package com.michaelbecker.tankmaintainer.config;

import com.zaxxer.hikari.HikariDataSource;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

@Configuration
public class AgentDataSourceConfig {

    /**
     * Read-only pool for agent tools. Not registered as a DataSource bean so
     * Spring Boot still auto-configures the primary JPA datasource.
     */
    @Bean(name = "agentJdbcTemplate")
    public NamedParameterJdbcTemplate agentJdbcTemplate(
            @Value("${agent.datasource.url}") String url,
            @Value("${agent.datasource.username}") String username,
            @Value("${agent.datasource.password}") String password
    ) {
        HikariDataSource dataSource = new HikariDataSource();
        dataSource.setJdbcUrl(url);
        dataSource.setUsername(username);
        dataSource.setPassword(password);
        dataSource.setReadOnly(true);
        dataSource.setPoolName("agent-readonly");
        dataSource.setMaximumPoolSize(3);
        dataSource.setMinimumIdle(0);
        dataSource.setInitializationFailTimeout(-1);
        return new NamedParameterJdbcTemplate(dataSource);
    }
}
