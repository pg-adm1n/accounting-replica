package dev.replica.accounting;

import dev.replica.common.BookScope;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.annotation.Bean;

import java.time.Clock;
import java.time.ZoneId;

@SpringBootApplication
@org.springframework.scheduling.annotation.EnableScheduling
public class AccountingApplication {

    public static final String CONFIG_NAME = "accounting-service";

    @Bean
    BookScope bookScope(@Value("${book.access:}") String access) {
        return new BookScope(access, true);
    }

    @Bean(destroyMethod = "close")
    @org.springframework.boot.context.properties.ConfigurationProperties("spring.datasource.hikari")
    com.zaxxer.hikari.HikariDataSource pool(
            org.springframework.boot.jdbc.autoconfigure.DataSourceProperties properties) {
        return properties
                .initializeDataSourceBuilder()
                .type(com.zaxxer.hikari.HikariDataSource.class)
                .build();
    }

    @Bean
    @org.springframework.context.annotation.Primary
    javax.sql.DataSource scopedDataSource(
            com.zaxxer.hikari.HikariDataSource pool, BookScope scope) {
        scope.migrate(pool);
        return scope.route(pool);
    }

    public static void main(String[] args) {
        new SpringApplicationBuilder(AccountingApplication.class)
                .properties("spring.config.name=" + CONFIG_NAME)
                .run(args);
    }

    /**
     * The bank's business calendar: "today" for booking dates is taken in this zone, not the JVM's.
     */
    @Bean
    Clock businessClock(@Value("${accounting.business-zone}") String zone) {
        return Clock.system(ZoneId.of(zone));
    }
}
