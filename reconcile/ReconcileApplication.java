package com.ddc.reconcile;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.autoconfigure.security.servlet.UserDetailsServiceAutoConfiguration;
import org.springframework.scheduling.annotation.EnableScheduling;

@EnableScheduling
// Loai bo auto-config tao user mac dinh -> khong con in "generated security password" khi khoi dong
@SpringBootApplication(exclude = UserDetailsServiceAutoConfiguration.class)
public class ReconcileApplication {
    public static void main(String[] args) {
        SpringApplication.run(ReconcileApplication.class, args);
    }
}
