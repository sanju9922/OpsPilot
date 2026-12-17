package com.opspilot.demo;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableAsync;

@SpringBootApplication
@EnableAsync
public class DemoCommerceApplication {
    public static void main(String[] args) { SpringApplication.run(DemoCommerceApplication.class, args); }
}
