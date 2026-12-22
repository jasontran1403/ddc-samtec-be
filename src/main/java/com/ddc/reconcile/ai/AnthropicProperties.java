package com.ddc.reconcile.ai;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

@Getter
@Setter
@Component
@ConfigurationProperties(prefix = "ddc.anthropic")
public class AnthropicProperties {
    /** API key (de trong = chua cau hinh -> PDF se bao loi can key). */
    private String apiKey = "";
    // Haiku re hon nhung doc scan nhieu mau de sai o/bbox.
    // Scan mo / lay sai du lieu -> doi sang claude-sonnet-5-5 (chinh xac hon han) qua bien DDC_ANTHROPIC_MODEL.
    private String model = "claude-haiku-5-5";
    private String baseUrl = "https://api.anthropic.com";
    private String version = "2023-06-01";
    /** So trang toi da moi file gui cho AI (invoice SAMTEC co the >10 trang; tong tri gia o trang cuoi). */
    private int maxPages = 12;
    /** DPI render PDF -> anh (cao hon = scan ro hon, bbox chinh xac hon, ton token hon). */
    private int dpi = 170;
    // Adaptive thinking TINH VAO max_tokens. Effort cao (high/xhigh) + invoice NHIEU DONG -> thinking an het
    // 8192 lam TOOL OUTPUT bi cat -> rot mat dong item (so luong/tri gia khong ra). De 24000 cho du cho.
    // (Chi tra tien theo token THUC su dung, nen tang tran nay KHONG lam dat them neu khong dung het.)
    private int maxTokens = 24000;
    /**
     * Muc do suy nghi (effort): low/medium/high/xhigh/max. Mac dinh Sonnet la "high" (ton token nhat).
     * Trich xuat la viec don gian -> "low" du dung va RE HON NHIEU (giam token "thinking").
     * De trong (DDC_EFFORT=) de dung mac dinh model (vd model doi cu khong ho tro effort).
     */
    private String effort = "low";
    /** Chu ky poll trang thai batch (giay). */
    private int pollSeconds = 10;
    /** Thoi gian cho batch toi da (phut). */
    private int timeoutMinutes = 60;

    /** Don gia USD / 1 trieu token (Claude Haiku 5.5, theo export console). */
    private double priceInputPerMtok = 0.10;
    private double priceOutputPerMtok = 0.50;
    /** Batch API duoc giam gia (0.5 = 50% so voi goi truc tiep). */
    private double batchDiscount = 0.5;

    public boolean isConfigured() {
        return apiKey != null && !apiKey.isBlank();
    }
}
