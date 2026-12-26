package com.tomato.live.demo;

import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnProperty(name = "tomato.demo.enabled", havingValue = "true")
class DemoMigration {
    @Bean
    InitializingBean demoMigrationRunner(DataSource dataSource) {
        return () -> Flyway.configure().dataSource(dataSource)
                .defaultSchema("tomato_demo").schemas("tomato_demo")
                .locations("classpath:db/demo-migration").cleanDisabled(true).load().migrate();
    }
}
