package io.github.choinchan.approvalflow.example;

import io.github.choinchan.approvalflow.ApprovalHandler;
import io.github.choinchan.approvalflow.ApprovalSchema;
import io.github.choinchan.approvalflow.ApprovalService;
import java.time.Clock;
import java.util.List;
import javax.sql.DataSource;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.PlatformTransactionManager;

/** Wires the library: tables, clock and the service. */
@Configuration
class ApprovalConfig {

    @Bean
    Clock clock() {
        return Clock.systemUTC();
    }

    /** Creates the library's tables and the example table when the application starts. */
    @Bean
    InitializingBean schema(DataSource dataSource) {
        return () -> {
            ApprovalSchema.create(dataSource);
            new ResourceDatabasePopulator(new ClassPathResource("example-schema.sql")).execute(dataSource);
        };
    }

    @Bean
    ApprovalService approvalService(JdbcTemplate jdbc, PlatformTransactionManager txManager, Clock clock,
                                    List<ApprovalHandler> handlers) {
        return new ApprovalService(jdbc, txManager, clock, handlers);
    }
}
