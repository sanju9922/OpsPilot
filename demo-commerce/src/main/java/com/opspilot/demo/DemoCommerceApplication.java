package com.opspilot.demo;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/** Starts the simulated commerce service that produces OpsPilot telemetry. */
@SpringBootApplication
public class DemoCommerceApplication {
    public static void main(String[] args) {
        SpringApplication.run(DemoCommerceApplication.class, args);
    }
}
