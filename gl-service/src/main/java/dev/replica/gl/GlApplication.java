package dev.replica.gl;

import dev.replica.common.BookScope;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.annotation.Bean;
import org.springframework.web.client.RestClient;

@SpringBootApplication
public class GlApplication {

    public static final String CONFIG_NAME = "gl-service";

    @Bean
    BookScope bookScope(@Value("${book.access:}") String access) {
        return new BookScope(access, false);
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
        new SpringApplicationBuilder(GlApplication.class)
                .properties("spring.config.name=" + CONFIG_NAME)
                .run(args);
    }

    @Bean
    RestClient accountingClient(
            RestClient.Builder builder, @Value("${accounting.url}") String accountingUrl) {
        return builder.baseUrl(accountingUrl)
                .requestInterceptor(
                        (request, body, next) -> {
                            request.getHeaders().set(BookScope.HEADER, BookScope.scope());
                            if (BookScope.token() != null)
                                request.getHeaders().setBearerAuth(BookScope.token());
                            return next.execute(request, body);
                        })
                .build();
    }
}
