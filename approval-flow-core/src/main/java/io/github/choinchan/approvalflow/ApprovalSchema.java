package io.github.choinchan.approvalflow;

import javax.sql.DataSource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

/** Creates the three tables if they are missing. */
public final class ApprovalSchema {

    private ApprovalSchema() {
    }

    public static void create(DataSource dataSource) {
        ResourceDatabasePopulator populator =
                new ResourceDatabasePopulator(new ClassPathResource("approval-flow-schema.sql"));
        populator.execute(dataSource);
    }
}
