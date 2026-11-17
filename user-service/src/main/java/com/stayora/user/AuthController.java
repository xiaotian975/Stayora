package com.stayora.user;

import com.nimbusds.jose.jwk.source.ImmutableSecret;
import com.stayora.common.security.StayoraSecurity;
import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import javax.crypto.SecretKey;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
public class AuthController {
    private static final long TOKEN_SECONDS = 1800;
    private final JdbcTemplate jdbc;
    private final BCryptPasswordEncoder passwords;
    private final JwtEncoder encoder;
    private final String unknownPasswordHash;

    public AuthController(JdbcTemplate jdbc, BCryptPasswordEncoder passwords, SecretKey key) {
        this.jdbc = jdbc;
        this.passwords = passwords;
        this.encoder = new NimbusJwtEncoder(new ImmutableSecret<>(key));
        this.unknownPasswordHash = passwords.encode("not-an-account");
    }

    @PostMapping("/auth/login")
    public Map<String, Object> login(@RequestBody Login request) {
        if (request.username == null || !request.username.matches("[A-Za-z0-9._-]{1,64}")
                || request.password == null || request.password.isEmpty()
                || request.password.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 72) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
        }

        List<Account> accounts = jdbc.query(
                "SELECT id, password_hash, role, enabled FROM app_user WHERE username=?",
                (row, index) -> new Account(row.getLong("id"), row.getString("password_hash"),
                        row.getString("role"), row.getBoolean("enabled")), request.username);
        Account account = accounts.isEmpty() ? null : accounts.get(0);
        boolean match = passwords.matches(request.password, account == null ? unknownPasswordHash : account.hash);
        if (!match || account == null || !account.enabled) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
        }

        Instant now = Instant.now();
        JwtClaimsSet claims = JwtClaimsSet.builder().issuer(StayoraSecurity.ISSUER)
                .audience(Collections.singletonList(StayoraSecurity.AUDIENCE))
                .subject(Long.toString(account.id)).claim("role", account.role)
                .issuedAt(now).expiresAt(now.plusSeconds(TOKEN_SECONDS)).build();
        String token = encoder.encode(JwtEncoderParameters.from(JwsHeader.with(MacAlgorithm.HS256).build(), claims))
                .getTokenValue();

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("accessToken", token);
        result.put("tokenType", "Bearer");
        result.put("expiresIn", TOKEN_SECONDS);
        return result;
    }

    @GetMapping("/auth/me")
    public Map<String, String> me(@AuthenticationPrincipal Jwt token) {
        Map<String, String> result = new LinkedHashMap<>();
        result.put("userId", token.getSubject());
        result.put("role", token.getClaimAsString("role"));
        return result;
    }

    public static final class Login {
        public String username;
        public String password;
    }

    private static final class Account {
        final long id;
        final String hash;
        final String role;
        final boolean enabled;

        Account(long id, String hash, String role, boolean enabled) {
            this.id = id;
            this.hash = hash;
            this.role = role;
            this.enabled = enabled;
        }
    }
}
