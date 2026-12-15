package dev.replica.accounting;

import java.time.Clock;
import java.time.ZoneId;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.annotation.Bean;

@SpringBootApplication
public class AccountingApplication {

    public static final String CONFIG_NAME = "accounting-service";

    public static void main(String[] args) {
        new SpringApplicationBuilder(AccountingApplication.class)
                .properties("spring.config.name=" + CONFIG_NAME)
                .run(args);
    }

    /** The bank's business calendar: "today" for booking dates is taken in this zone, not the JVM's. */
    @Bean
    Clock businessClock(@Value("${accounting.business-zone}") String zone) {
        return Clock.system(ZoneId.of(zone));
    }
}
