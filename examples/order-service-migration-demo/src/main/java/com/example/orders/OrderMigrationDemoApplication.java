package com.example.orders;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;

@SpringBootApplication
@EnableMethodSecurity
public class OrderMigrationDemoApplication {

    public static void main(String[] args) {
        SpringApplication.run(OrderMigrationDemoApplication.class, args);
    }
}
