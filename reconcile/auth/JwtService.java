package com.ddc.reconcile.auth;

import com.ddc.reconcile.common.enums.Role;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import javax.crypto.SecretKey;
import java.nio.charset.StandardCharsets;
import java.util.Date;

@Service
@RequiredArgsConstructor
public class JwtService {

    private final AuthProperties props;

    private SecretKey key() {
        byte[] bytes = props.getJwtSecret().getBytes(StandardCharsets.UTF_8);
        return Keys.hmacShaKeyFor(bytes);
    }

    public String generate(UserEntity u) {
        long now = System.currentTimeMillis();
        long exp = now + props.getJwtExpiryHours() * 3600_000L;
        return Jwts.builder()
                .subject(u.getUsername())
                .claim("uid", u.getId())
                .claim("role", u.getRole().name())
                .issuedAt(new Date(now))
                .expiration(new Date(exp))
                .signWith(key())
                .compact();
    }

    /** Tra ve principal neu token hop le, nguoc lai null. */
    public UserPrincipal parse(String token) {
        try {
            Claims c = Jwts.parser().verifyWith(key()).build()
                    .parseSignedClaims(token).getPayload();
            Long uid = c.get("uid", Number.class).longValue();
            Role role = Role.valueOf(c.get("role", String.class));
            return new UserPrincipal(uid, c.getSubject(), role);
        } catch (Exception e) {
            return null;
        }
    }
}
