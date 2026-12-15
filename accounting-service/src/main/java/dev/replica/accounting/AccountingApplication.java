package dev.replica.accounting;

import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.builder.SpringApplicationBuilder;

@SpringBootApplication
public class AccountingApplication {

    public static final String CONFIG_NAME = "accounting-service";

    public static void main(String[] args) {
        new SpringApplicationBuilder(AccountingApplication.class)
                .properties("spring.config.name=" + CONFIG_NAME)
                .run(args);
    }
}
