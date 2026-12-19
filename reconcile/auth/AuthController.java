package com.ddc.reconcile.auth;

import com.ddc.reconcile.auth.dto.AuthDtos.*;
import com.ddc.reconcile.auth.repo.UserRepository;
import com.ddc.reconcile.common.ApiException;
import com.ddc.reconcile.common.dto.ApiResponse;
import com.ddc.reconcile.common.enums.FlowType;
import com.ddc.reconcile.common.enums.Role;
import com.ddc.reconcile.folder.FolderService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/auth")
@RequiredArgsConstructor
public class AuthController {

    private final UserRepository userRepo;
    private final PasswordEncoder encoder;
    private final JwtService jwt;
    private final FolderService folderService;

    @PostMapping("/register")
    public ApiResponse<AuthResponse> register(@Valid @RequestBody RegisterRequest req) {
        if (userRepo.existsByUsername(req.username().trim()))
            throw ApiException.conflict("Tên đăng nhập đã tồn tại");
        if (req.email() != null && !req.email().isBlank() && userRepo.existsByEmail(req.email().trim()))
            throw ApiException.conflict("Email đã được dùng");

        UserEntity u = UserEntity.builder()
                .username(req.username().trim())
                .passwordHash(encoder.encode(req.password()))
                .email(req.email() == null ? null : req.email().trim())
                .fullName(req.fullName() == null ? null : req.fullName().trim())
                .role(Role.USER)
                .build();
        userRepo.save(u);
        // Tao thu muc goc Nhap-khau / Xuat-khau rieng cho user vua dang ky
        folderService.ensureFlowRoot(FlowType.IMPORT, u.getId());
        folderService.ensureFlowRoot(FlowType.EXPORT, u.getId());
        return ApiResponse.ok(new AuthResponse(jwt.generate(u), UserDto.from(u)), "Đăng ký thành công");
    }

    @PostMapping("/login")
    public ApiResponse<AuthResponse> login(@Valid @RequestBody LoginRequest req) {
        com.ddc.reconcile.auth.UserEntity u = userRepo.findByUsername(req.username().trim())
                .orElseThrow(() -> ApiException.unauthorized("Sai tên đăng nhập hoặc mật khẩu"));
        if (!encoder.matches(req.password(), u.getPasswordHash()))
            throw ApiException.unauthorized("Sai tên đăng nhập hoặc mật khẩu");
        return ApiResponse.ok(new AuthResponse(jwt.generate(u), UserDto.from(u)));
    }

    @GetMapping("/me")
    public ApiResponse<UserDto> me() {
        UserPrincipal p = AuthUtil.current();
        com.ddc.reconcile.auth.UserEntity u = userRepo.findById(p.id())
                .orElseThrow(() -> ApiException.unauthorized("Phiên không hợp lệ"));
        return ApiResponse.ok(UserDto.from(u));
    }
}
