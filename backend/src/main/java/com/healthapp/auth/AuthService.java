package com.healthapp.auth;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.UUID;

@Service
class AuthService {

    private static final Duration ACCESS_TTL = Duration.ofMinutes(15);
    private static final SecureRandom RANDOM = new SecureRandom();

    private final JdbcTemplate jdbc;
    private final BCryptPasswordEncoder passwords;
    private final String dummyHash;
    private final JwtEncoder encoder;

    AuthService(JdbcTemplate jdbc, BCryptPasswordEncoder passwords, JwtEncoder encoder) {
        this.jdbc = jdbc;
        this.passwords = passwords;
        this.dummyHash = passwords.encode(UUID.randomUUID().toString());
        this.encoder = encoder;
    }

    record Tokens(String tokenType, String accessToken, long expiresIn, String refreshToken) {}
    private record Account(long id, String hash) {}

    Tokens login(String username, String password) {
        if (username == null || username.isBlank() || username.contains("\0")
                || username.codePointCount(0, username.length()) > 64
                || password == null || password.isBlank() || password.getBytes(StandardCharsets.UTF_8).length > 72) {
            throw new BadCredentialsException("Invalid credentials");
        }
        var accounts = jdbc.query("SELECT id, password_hash FROM sys_user WHERE username = ?",
                (rs, row) -> new Account(rs.getLong("id"), rs.getString("password_hash")), username);
        // 即使用户名不存在也做一次等成本的 BCrypt 校验。
        String hash = accounts.isEmpty() ? dummyHash : accounts.getFirst().hash();
        if (!passwords.matches(password, hash) || accounts.isEmpty()) {
            throw new BadCredentialsException("Invalid credentials");
        }
        return issue(accounts.getFirst().id());
    }

    @Transactional
    public Tokens refresh(String token, Long authenticatedUserId) {
        // PostgreSQL 等待并发更新后会重新检查条件。旧令牌只能被消费一次，签发失败则一起回滚。
        var owners = jdbc.queryForList("""
                UPDATE refresh_token SET revoked_at = clock_timestamp()
                WHERE token_hash = ? AND revoked_at IS NULL AND expires_at > clock_timestamp()
                  AND user_id = COALESCE(?, user_id)
                RETURNING user_id
                """, Long.class, hashToken(token), authenticatedUserId);
        if (owners.isEmpty()) {
            throw new BadCredentialsException("Invalid refresh token");
        }
        return issue(owners.getFirst());
    }

    void logout(long userId, String token) {
        jdbc.update("""
                UPDATE refresh_token SET revoked_at = clock_timestamp()
                WHERE user_id = ? AND token_hash = ? AND revoked_at IS NULL
                """, userId, hashToken(token));
    }

    private Tokens issue(long userId) {
        Instant now = Instant.now();
        var claims = JwtClaimsSet.builder()
                .issuer(SecurityConfig.ISSUER).subject(Long.toString(userId))
                .issuedAt(now).expiresAt(now.plus(ACCESS_TTL)).id(UUID.randomUUID().toString())
                .build();
        var header = JwsHeader.with(MacAlgorithm.HS256).build();
        String access = encoder.encode(JwtEncoderParameters.from(header, claims)).getTokenValue();

        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        String refresh = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        jdbc.update("""
                INSERT INTO refresh_token (user_id, token_hash, expires_at)
                VALUES (?, ?, CURRENT_TIMESTAMP + INTERVAL '30 days')
                """, userId, hashToken(refresh));
        return new Tokens("Bearer", access, ACCESS_TTL.toSeconds(), refresh);
    }

    private static String hashToken(String token) {
        if (token == null || token.length() != 43) {
            throw new BadCredentialsException("Invalid refresh token");
        }
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
