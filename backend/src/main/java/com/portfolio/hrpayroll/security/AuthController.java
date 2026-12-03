package com.portfolio.hrpayroll.security;

import com.portfolio.hrpayroll.employee.MeService;
import com.portfolio.hrpayroll.employee.MeView;
import com.portfolio.hrpayroll.identity.UserIdentity;
import com.portfolio.hrpayroll.identity.UserIdentityRepository;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.util.Locale;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import com.portfolio.hrpayroll.common.GlobalExceptionHandler;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;

/** Local development login. Exists only in the 'local' profile; no signup, invitations or recovery messages. */
@RestController
@Profile("local")
@RequestMapping("/api/auth")
@Tag(name = "Authentication (local profile only)")
class AuthController {
    // Hash of a random value, used so unknown-email attempts cost the same as a wrong password.
    private final String dummyHash;
    private final UserIdentityRepository identities;
    private final PasswordEncoder encoder;
    private final JwtEncoder jwtEncoder;
    private final LocalAuthProperties props;
    private final MeService meService;

    AuthController(UserIdentityRepository identities, PasswordEncoder encoder, JwtEncoder jwtEncoder,
                   LocalAuthProperties props, MeService meService) {
        this.identities = identities;
        this.encoder = encoder;
        this.jwtEncoder = jwtEncoder;
        this.props = props;
        this.meService = meService;
        this.dummyHash = encoder.encode(java.util.UUID.randomUUID().toString());
    }

    record LoginRequest(@NotBlank @Size(max = 254) String email, @NotBlank @Size(max = 128) String password) {}

    record LoginResponse(String accessToken, String tokenType, long expiresInSeconds, MeView user) {}

    @PostMapping("/login")
    @Operation(summary = "Sign in with a synthetic local account",
            description = "Returns a short-lived bearer token. Keep it in memory; it is not stored by the app.")
    ResponseEntity<?> login(@Valid @RequestBody LoginRequest request) {
        String email = request.email().trim().toLowerCase(Locale.ROOT);
        UserIdentity identity = identities.findByEmail(email).filter(i -> i.active).orElse(null);
        // A hosted (passwordless) account has no hash: it is compared against the dummy so the cost is the same, and never matches.
        boolean hasPassword = identity != null && identity.passwordHash != null;
        boolean ok = encoder.matches(request.password(), hasPassword ? identity.passwordHash : dummyHash) && hasPassword;
        if (!ok) {
            ProblemDetail p = GlobalExceptionHandler.problem(HttpStatus.UNAUTHORIZED, "Unauthorized",
                    "Invalid email or password.", null);
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(p);
        }
        Instant now = Instant.now();
        Instant expires = now.plus(props.tokenTtl());
        JwtClaimsSet claims = JwtClaimsSet.builder().issuer(props.issuer()).issuedAt(now).expiresAt(expires)
                .subject(identity.id.toString()).build();
        String token = jwtEncoder.encode(JwtEncoderParameters.from(JwsHeader.with(MacAlgorithm.HS256).build(), claims))
                .getTokenValue();
        return ResponseEntity.ok(new LoginResponse(token, "Bearer", props.tokenTtl().toSeconds(),
                meService.forIdentity(identity)));
    }
}
