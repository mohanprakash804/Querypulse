package com.querypulse;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

@SpringBootApplication
@ConfigurationPropertiesScan
public class QueryPulseApplication {

    public static void main(String[] args) {
        SpringApplication.run(QueryPulseApplication.class, args);
    }
}
