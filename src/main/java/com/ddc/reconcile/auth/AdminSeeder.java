package com.ddc.reconcile.auth;

import com.ddc.reconcile.auth.repo.UserRepository;
import com.ddc.reconcile.common.enums.Role;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.ApplicationArguments;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;

/** Tao tai khoan admin lan dau neu chua co user nao. */
@Slf4j
@Component
@RequiredArgsConstructor
public class AdminSeeder implements ApplicationRunner {

    private final UserRepository userRepo;
    private final PasswordEncoder encoder;
    private final AuthProperties props;

    @Override
    public void run(ApplicationArguments args) {
        if (userRepo.count() > 0) return;
        UserEntity admin = UserEntity.builder()
                .username(props.getSeedAdminUsername())
                .passwordHash(encoder.encode(props.getSeedAdminPassword()))
                .fullName("Administrator")
                .role(Role.ADMIN)
                .build();
        userRepo.save(admin);
        log.info("Da tao tai khoan admin mac dinh: {} (doi mat khau ngay!)", props.getSeedAdminUsername());
    }
}
