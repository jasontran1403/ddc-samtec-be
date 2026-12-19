package com.ddc.reconcile.config;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

@Getter
@Setter
@Component
@ConfigurationProperties(prefix = "ddc.storage")
public class StorageProperties {
    /** Thu muc goc luu toan bo du lieu (vd: ~/Desktop/Doi-chieu-du-lieu). */
    private String baseDir;
}
