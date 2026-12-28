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

    static class LoginLocked extends RuntimeException {}

    private static boolean validInput(String password) {
        return password != null && !password.isBlank() && password.getBytes(StandardCharsets.UTF_8).length <= 72;
    }

    // 失败也要提交计数。同一用户名的并发登录按行串行，未知账号使用相同流程。
    @Transactional(noRollbackFor = {BadCredentialsException.class, LoginLocked.class})
    public Tokens login(String username, String password) {
        if (username == null || username.isBlank() || username.contains("\0")
                || username.codePointCount(0, username.length()) > 64) {
            throw new BadCredentialsException("Invalid credentials");
        }
        int failures = jdbc.queryForObject("""
                INSERT INTO login_attempt(username) VALUES (?)
                ON CONFLICT (username) DO UPDATE SET username = excluded.username
                RETURNING CASE WHEN locked_until > clock_timestamp() THEN 5
                               WHEN locked_until IS NOT NULL THEN 0 ELSE failures END
                """, Integer.class, username);
        if (failures == 5) throw new LoginLocked();

        var accounts = jdbc.query("SELECT id, password_hash FROM sys_user WHERE username = ? FOR UPDATE",
                (rs, row) -> new Account(rs.getLong("id"), rs.getString("password_hash")), username);
        String hash = accounts.isEmpty() ? dummyHash : accounts.getFirst().hash();
        if (!validInput(password) || !passwords.matches(password, hash) || accounts.isEmpty()) {
            jdbc.update("""
                    UPDATE login_attempt SET failures = ?,
                        locked_until = CASE WHEN ? = 5 THEN clock_timestamp() + interval '15 minutes' END
                    WHERE username = ?
                    """, failures + 1, failures + 1, username);
            if (failures == 4) throw new LoginLocked();
            throw new BadCredentialsException("Invalid credentials");
        }
        jdbc.update("DELETE FROM login_attempt WHERE username = ?", username);
        return issue(accounts.getFirst().id());
    }

    enum ChangeResult { SUCCESS, WRONG_PASSWORD, WEAK_PASSWORD }

    @Transactional
    public ChangeResult changePassword(long userId, String oldPassword, String newPassword) {
        String hash = jdbc.queryForObject("SELECT password_hash FROM sys_user WHERE id = ? FOR UPDATE",
                String.class, userId);
        if (!validInput(oldPassword) || !passwords.matches(oldPassword, hash)) {
            return ChangeResult.WRONG_PASSWORD;
        }
        if (!validInput(newPassword) || newPassword.codePointCount(0, newPassword.length()) < 10
                || newPassword.codePoints().noneMatch(Character::isLetter)
                || newPassword.codePoints().noneMatch(Character::isDigit)) {
            return ChangeResult.WEAK_PASSWORD;
        }
        jdbc.update("UPDATE sys_user SET password_hash = ? WHERE id = ?", passwords.encode(newPassword), userId);
        jdbc.update("UPDATE refresh_token SET revoked_at = clock_timestamp() WHERE user_id = ? AND revoked_at IS NULL",
                userId);
        return ChangeResult.SUCCESS;
    }

    @Transactional
    public Tokens refresh(String token, Long authenticatedUserId) {
        // 与改密采用相同的加锁顺序，避免轮换的新令牌漏过整户吊销。
        String digest = hashToken(token);
        jdbc.queryForList("""
                SELECT id FROM sys_user WHERE id = (
                    SELECT user_id FROM refresh_token WHERE token_hash = ? AND revoked_at IS NULL
                ) FOR UPDATE
                """, Long.class, digest);
        // PostgreSQL 等待并发更新后会重新检查条件。旧令牌只能被消费一次，签发失败则一起回滚。
        var owners = jdbc.queryForList("""
                UPDATE refresh_token SET revoked_at = clock_timestamp()
                WHERE token_hash = ? AND revoked_at IS NULL AND expires_at > clock_timestamp()
                  AND user_id = COALESCE(?, user_id)
                RETURNING user_id
                """, Long.class, digest, authenticatedUserId);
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
