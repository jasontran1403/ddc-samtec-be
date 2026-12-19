package com.ddc.reconcile.ecus;

import com.ddc.reconcile.auth.UserEntity;
import com.ddc.reconcile.auth.repo.UserRepository;
import com.ddc.reconcile.common.dto.ApiResponse;
import jakarta.validation.constraints.NotBlank;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ResponseEntity;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.web.bind.annotation.*;

import java.security.SecureRandom;
import java.time.Instant;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Forgot password + OTP verify + reset password.
 *
 * Vì backend chưa config SMTP, OTP sẽ được LOG ra console (prefix "[OTP]").
 * Thực tế sẽ gửi qua email khi config spring.mail.*.
 *
 * Flow:
 *  1. POST /api/auth/forgot-password { username } → tạo OTP 6 số, lưu vào map, log
 *  2. POST /api/auth/verify-otp { username, otp } → trả reset_token (short-lived)
 *  3. POST /api/auth/reset-password { resetToken, newPassword } → update password
 */
@Slf4j
@RestController
@RequestMapping("/api/auth")
@RequiredArgsConstructor
public class ForgotPasswordExtension {

    private final UserRepository userRepo;
    private final PasswordEncoder encoder;

    // In-memory store: username → OtpRecord
    private final ConcurrentHashMap<String, OtpRecord> otpStore = new ConcurrentHashMap<>();
    // Reset token → username (short-lived 10 min)
    private final ConcurrentHashMap<String, ResetRecord> resetTokens = new ConcurrentHashMap<>();
    private final SecureRandom random = new SecureRandom();

    private static final long OTP_TTL_MS = 10 * 60_000L;
    private static final long RESET_TTL_MS = 10 * 60_000L;

    public record ForgotRequest(@NotBlank String username) {}
    public record VerifyOtpRequest(@NotBlank String username, @NotBlank String otp) {}
    public record ResetRequest(@NotBlank String resetToken, @NotBlank String newPassword) {}

    @PostMapping("/forgot-password")
    public ResponseEntity<?> forgotPassword(@RequestBody ForgotRequest req) {
        String username = req.username().trim();
        Optional<UserEntity> opt = userRepo.findByUsername(username);
        if (opt.isEmpty()) {
            // Không tiết lộ username có tồn tại hay không (security)
            return ResponseEntity.ok(ApiResponse.ok(null, "Nếu tài khoản tồn tại, mã OTP đã gửi"));
        }

        String otp = String.format("%06d", random.nextInt(1_000_000));
        otpStore.put(username, new OtpRecord(otp, Instant.now().plusMillis(OTP_TTL_MS)));

        // TODO: gửi mail thực khi SMTP được config
        log.info("[OTP] Username={} email={} → OTP={} (TTL 10 phút)",
            username, opt.get().getEmail(), otp);

        return ResponseEntity.ok(ApiResponse.ok(null, "OTP đã được gửi. Kiểm tra email."));
    }

    @PostMapping("/verify-otp")
    public ResponseEntity<?> verifyOtp(@RequestBody VerifyOtpRequest req) {
        String username = req.username().trim();
        OtpRecord rec = otpStore.get(username);
        if (rec == null || rec.expiresAt.isBefore(Instant.now())) {
            otpStore.remove(username);
            return ResponseEntity.status(400).body(ApiResponse.error("OTP không hợp lệ hoặc đã hết hạn"));
        }
        if (!rec.otp.equals(req.otp().trim())) {
            return ResponseEntity.status(400).body(ApiResponse.error("OTP sai"));
        }

        otpStore.remove(username);
        String resetToken = generateResetToken();
        resetTokens.put(resetToken, new ResetRecord(username, Instant.now().plusMillis(RESET_TTL_MS)));
        return ResponseEntity.ok(ApiResponse.ok(resetToken, "OTP đúng, hãy đặt mật khẩu mới"));
    }

    @PostMapping("/reset-password")
    public ResponseEntity<?> resetPassword(@RequestBody ResetRequest req) {
        ResetRecord rec = resetTokens.remove(req.resetToken());
        if (rec == null || rec.expiresAt.isBefore(Instant.now())) {
            return ResponseEntity.status(400).body(ApiResponse.error("Token reset hết hạn, làm lại từ đầu"));
        }
        String err = PasswordValidator.validate(req.newPassword());
        if (err != null) return ResponseEntity.status(400).body(ApiResponse.error(err));

        UserEntity u = userRepo.findByUsername(rec.username).orElse(null);
        if (u == null) return ResponseEntity.status(400).body(ApiResponse.error("User không tồn tại"));
        u.setPasswordHash(encoder.encode(req.newPassword()));
        userRepo.save(u);
        return ResponseEntity.ok(ApiResponse.ok(null, "Đổi mật khẩu thành công"));
    }

    private String generateResetToken() {
        byte[] b = new byte[24];
        random.nextBytes(b);
        return java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(b);
    }

    record OtpRecord(String otp, Instant expiresAt) {}
    record ResetRecord(String username, Instant expiresAt) {}
}
