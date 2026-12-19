package com.ddc.reconcile.config;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

@Getter
@Setter
@Component
@ConfigurationProperties(prefix = "ddc.upload")
public class UploadProperties {
    /** TTL cua 1 phien upload chua commit (phut). */
    private int sessionTtlMinutes = 120;
}
