package dev.replica.gl;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.annotation.Bean;
import org.springframework.web.client.RestClient;

@SpringBootApplication
public class GlApplication {

    public static final String CONFIG_NAME = "gl-service";

    public static void main(String[] args) {
        new SpringApplicationBuilder(GlApplication.class)
                .properties("spring.config.name=" + CONFIG_NAME)
                .run(args);
    }

    @Bean
    RestClient accountingClient(RestClient.Builder builder, @Value("${accounting.url}") String accountingUrl) {
        return builder.baseUrl(accountingUrl).build();
    }
}
