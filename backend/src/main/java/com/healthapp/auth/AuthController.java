package com.healthapp.auth;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

@RestController
@RequestMapping("/api/v1/auth")
class AuthController {

    private final AuthService auth;
    private final LoginRateLimiter limiter;

    AuthController(AuthService auth, LoginRateLimiter limiter) {
        this.auth = auth;
        this.limiter = limiter;
    }

    record LoginRequest(String username, String password) {}
    record TokenRequest(String refreshToken) {}

    @PostMapping("/login")
    ResponseEntity<?> login(@RequestBody LoginRequest body, HttpServletRequest request) {
        if (!limiter.allow(request.getRemoteAddr())) {
            return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                    .header("Retry-After", "60").body(Map.of("code", "LOGIN_RATE_LIMITED"));
        }
        return ResponseEntity.ok(auth.login(body.username(), body.password()));
    }

    record PasswordRequest(String oldPassword, String newPassword) {}

    @PostMapping("/password")
    ResponseEntity<?> changePassword(@RequestBody PasswordRequest body, @AuthenticationPrincipal Jwt jwt) {
        return switch (auth.changePassword(Long.parseLong(jwt.getSubject()), body.oldPassword(), body.newPassword())) {
            case SUCCESS -> ResponseEntity.noContent().build();
            case WRONG_PASSWORD -> ResponseEntity.badRequest().body(Map.of("code", "WRONG_PASSWORD"));
            case WEAK_PASSWORD -> ResponseEntity.badRequest().body(Map.of("code", "WEAK_PASSWORD"));
        };
    }

    @ExceptionHandler(AuthService.LoginLocked.class)
    @ResponseStatus(HttpStatus.LOCKED)
    Map<String, String> locked() {
        return Map.of("code", "LOGIN_LOCKED");
    }

    @PostMapping("/refresh")
    AuthService.Tokens refresh(@RequestBody TokenRequest body, @AuthenticationPrincipal Jwt jwt) {
        // access token 过期时只需提交 refresh token。若同时携带 JWT，两者必须属于同一用户。
        return auth.refresh(body.refreshToken(), jwt == null ? null : Long.valueOf(jwt.getSubject()));
    }

    @PostMapping("/logout")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void logout(@RequestBody TokenRequest body, @AuthenticationPrincipal Jwt jwt) {
        auth.logout(Long.parseLong(jwt.getSubject()), body.refreshToken());
    }

    @ExceptionHandler(BadCredentialsException.class)
    @ResponseStatus(HttpStatus.UNAUTHORIZED)
    Map<String, String> unauthorized() {
        return Map.of("code", "INVALID_CREDENTIALS");
    }
}
