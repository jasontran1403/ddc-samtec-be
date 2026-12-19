package com.ddc.reconcile.auth;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

@Getter
@Setter
@Component
@ConfigurationProperties(prefix = "ddc.auth")
public class AuthProperties {
    private String jwtSecret = "change-me-please-use-a-long-random-secret-key-32b+";
    private int jwtExpiryHours = 24;
    private String seedAdminUsername = "admin";
    private String seedAdminPassword = "admin123";
}
