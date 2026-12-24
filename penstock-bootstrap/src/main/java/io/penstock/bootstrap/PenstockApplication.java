package io.penstock.bootstrap;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/** Penstock application assembly entry point. */
@SpringBootApplication(scanBasePackages = "io.penstock")
public class PenstockApplication {

    public static void main(String[] args) {
        SpringApplication.run(PenstockApplication.class, args);
    }
}
