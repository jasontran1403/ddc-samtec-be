package com.ddc.reconcile.extract;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * Cau hinh doi chieu / retry (ddc.reconcile trong application.yml).
 */
@Getter
@Setter
@Component
@ConfigurationProperties(prefix = "ddc.reconcile")
public class ReconcileProperties {

    /**
     * Tu dong retry cac JOB SAI sau khi doi chieu xong.
     * - false (mac dinh): KHONG tu retry; hien nut "Retry" de nguoi dung bam thu cong.
     * - true: sau khi batch xong, tu dong retry cac JOB sai (toi da maxRetries vong).
     */
    private boolean autoRetry = false;

    /** So vong retry toi da (vd 3): het so vong thi dung va hien ket qua cuoi. */
    private int maxRetries = 3;
}
