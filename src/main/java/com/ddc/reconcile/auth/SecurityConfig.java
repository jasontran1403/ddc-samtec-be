package com.ddc.reconcile.auth;

import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;
import org.springframework.web.filter.CorsFilter;

import java.util.Arrays;
import java.util.List;

/**
 * Patch 37.63: CORS + Security.
 *
 * Nguyên nhân lỗi cũ (OPTIONS 403 qua ngrok-free):
 *  1. Spring Security chain bọc CORS bên trong → khi 1 filter nào đó throw trước
 *     khi CORS filter kịp add header, browser nhận 403 không có CORS header → fail.
 *  2. ngrok-free interstitial KHÔNG chặn OPTIONS nhưng chặn request thiếu header
 *     ngrok-skip-browser-warning. Browser không tự gửi header này vào preflight →
 *     ngrok trả 403 HTML trước khi chạm backend.
 *
 * Fix:
 *  - Đăng ký CorsFilter bean với HIGHEST_PRECEDENCE → filter CORS chạy TRƯỚC
 *    Spring Security → OPTIONS luôn trả 200 + CORS header.
 *  - Allow origin pattern thêm "https://*.ngrok-free.app" để không phải update
 *    config mỗi lần ngrok đổi subdomain.
 *  - Allow 'ngrok-skip-browser-warning' + 'bypass-tunnel-reminder' explicit.
 *  - Nếu vẫn 403: chạy backend bằng --domain custom hoặc paid ngrok.
 */
@Configuration
@EnableWebSecurity
@RequiredArgsConstructor
public class SecurityConfig {

    private final JwtAuthFilter jwtFilter;

    @Value("${app.cors.allowed-origins}")
    private String allowedOrigins;

    @Bean
    public PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }

    /** CORS filter TOP-LEVEL — chạy trước Spring Security chain. */
    @Bean
    public FilterRegistrationBean<CorsFilter> corsFilterRegistration() {
        FilterRegistrationBean<CorsFilter> bean = new FilterRegistrationBean<>(new CorsFilter(corsSource()));
        bean.setOrder(Ordered.HIGHEST_PRECEDENCE);
        return bean;
    }

    @Bean
    public SecurityFilterChain filterChain(HttpSecurity http) throws Exception {
        http
                .cors(c -> c.configurationSource(corsSource()))
                .csrf(csrf -> csrf.disable())
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(a -> a
                        // Preflight — allow ALL methods, moi path
                        .requestMatchers(HttpMethod.OPTIONS, "/**").permitAll()
                        .requestMatchers("/api/auth/**").permitAll()
                        .requestMatchers("/api/ecus/**").permitAll()
                        // ADMIN endpoint
                        .requestMatchers("/api/admin/**").hasRole("ADMIN")
                        // WORKER endpoint (Patch 37.63): WORKER co quyen scan all users
                        .requestMatchers("/api/worker/**").hasAnyRole("WORKER", "ADMIN")
                        // USER endpoint (Patch 37.63): bat ky user da dang nhap deu goi duoc
                        .requestMatchers("/api/user/**").authenticated()
                        .anyRequest().authenticated())
                .exceptionHandling(e -> e
                        .authenticationEntryPoint((req, res, ex) -> writeJson(res, 401, "Chưa đăng nhập"))
                        .accessDeniedHandler((req, res, ex) -> writeJson(res, 403, "Không có quyền")))
                .addFilterBefore(jwtFilter, UsernamePasswordAuthenticationFilter.class);
        return http.build();
    }

    private void writeJson(jakarta.servlet.http.HttpServletResponse res, int status, String msg) throws java.io.IOException {
        res.setStatus(status);
        res.setContentType("application/json;charset=UTF-8");
        res.getWriter().write("{\"success\":false,\"message\":\"" + msg + "\"}");
    }

    private CorsConfigurationSource corsSource() {
        CorsConfiguration c = new CorsConfiguration();
        // Merge pattern tu config + mac dinh ngrok-free wildcard
        List<String> patterns = new java.util.ArrayList<>(Arrays.stream(allowedOrigins.split(","))
                .map(String::trim).filter(s -> !s.isEmpty()).toList());
        if (!patterns.contains("https://*.ngrok-free.app")) patterns.add("https://*.ngrok-free.app");
        if (!patterns.contains("https://*.ngrok.io")) patterns.add("https://*.ngrok.io");
        if (!patterns.contains("https://*.ngrok.app")) patterns.add("https://*.ngrok.app");
        if (!patterns.contains("http://localhost:*")) patterns.add("http://localhost:*");
        if (!patterns.contains("http://127.0.0.1:*")) patterns.add("http://127.0.0.1:*");
        // Patch 37.63: FE production domain (original-taste.vn + subdomains)
        if (!patterns.contains("https://*.original-taste.vn")) patterns.add("https://*.original-taste.vn");
        if (!patterns.contains("https://original-taste.vn")) patterns.add("https://original-taste.vn");
        c.setAllowedOriginPatterns(patterns);
        c.setAllowedMethods(List.of("GET", "POST", "PUT", "DELETE", "OPTIONS", "PATCH", "HEAD"));
        // "*" cho header Authorization + ngrok-skip-browser-warning + content-type ...
        c.setAllowedHeaders(List.of("*"));
        c.setExposedHeaders(List.of("Content-Disposition", "Content-Length", "Content-Type"));
        c.setAllowCredentials(true);
        // Cache preflight 1 tieng → giam so lan OPTIONS
        c.setMaxAge(3600L);
        UrlBasedCorsConfigurationSource src = new UrlBasedCorsConfigurationSource();
        src.registerCorsConfiguration("/**", c);
        return src;
    }
}
