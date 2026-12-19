package com.ddc.reconcile.auth.dto;

import com.ddc.reconcile.auth.UserEntity;
import jakarta.validation.constraints.NotBlank;

public class AuthDtos {

    public record RegisterRequest(
            @NotBlank String username,
            @NotBlank String password,
            String email,
            String fullName
    ) {}

    public record LoginRequest(
            @NotBlank String username,
            @NotBlank String password
    ) {}

    public record UserDto(Long id, String username, String email, String fullName, String role) {
        public static UserDto from(UserEntity u) {
            return new UserDto(u.getId(), u.getUsername(), u.getEmail(), u.getFullName(),
                    u.getRole() == null ? "USER" : u.getRole().name());
        }
    }

    public record AuthResponse(String token, UserDto user) {}
}
