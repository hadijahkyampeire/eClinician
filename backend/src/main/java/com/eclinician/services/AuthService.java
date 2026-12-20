package com.eclinician.services;

import com.eclinician.domains.dtos.request.LoginRequest;
import com.eclinician.domains.dtos.request.PasswordChangeRequest;
import com.eclinician.domains.dtos.request.ProfileRequest;
import com.eclinician.domains.dtos.response.LoginResponse;
import com.eclinician.domains.dtos.response.ProfileResponse;
import com.eclinician.domains.dtos.response.TenantResponse;
import com.eclinician.domains.entities.AppUser;
import com.eclinician.domains.entities.Tenant;
import com.eclinician.exceptions.ConflictException;
import com.eclinician.repositories.UserRepository;
import java.time.Duration;
import java.time.Instant;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class AuthService {

    private final UserRepository users;
    private final PasswordEncoder passwords;
    private final JwtEncoder tokens;
    private final TenantService tenantService;
    private final RefreshTokenService refreshTokens;
    private final Duration ttl;

    public AuthService(UserRepository users, PasswordEncoder passwords, JwtEncoder tokens,
            TenantService tenantService, RefreshTokenService refreshTokens,
            @Value("${app.jwt.ttl-minutes:480}") long ttlMinutes) {
        this.users = users;
        this.passwords = passwords;
        this.tokens = tokens;
        this.tenantService = tenantService;
        this.refreshTokens = refreshTokens;
        this.ttl = Duration.ofMinutes(ttlMinutes);
    }

    public LoginResponse login(LoginRequest request) {
        AppUser user = users.findByEmailIgnoreCase(request.email().trim())
                .filter(AppUser::isActive)
                .filter(found -> passwords.matches(request.password(), found.getPasswordHash()))
                // One message for both a wrong email and a wrong password, so the response
                // cannot be used to discover which accounts exist.
                .orElseThrow(() -> new BadCredentialsException("Invalid email or password"));

        return session(user);
    }

    /**
     * Trades a refresh token for a new pair. The account is read again rather than
     * trusted from the old token, so someone deactivated — or a hospital suspended —
     * since signing in cannot renew their way past it.
     */
    public LoginResponse refresh(String refreshToken) {
        String email = refreshTokens.exchange(refreshToken);
        AppUser user = users.findByEmailIgnoreCase(email)
                .filter(AppUser::isActive)
                .orElseThrow(() -> new BadCredentialsException(
                        "Your session has ended. Please sign in again."));
        return session(user);
    }

    /** Signing out ends the refresh token too, so the browser cannot renew after it. */
    public void logout(String refreshToken) {
        if (refreshToken != null && !refreshToken.isBlank()) {
            refreshTokens.revoke(refreshToken);
        }
    }

    /** The one place a signed-in session is built, for login and for renewal alike. */
    private LoginResponse session(AppUser user) {
        Tenant tenant = tenantService.configFor(user.getTenantId()).orElse(null);
        // A suspended hospital keeps its data and its accounts; nobody there signs in.
        if (tenant != null && !tenant.isActive()) {
            throw new BadCredentialsException("This hospital's account is suspended");
        }

        return new LoginResponse(token(user), refreshTokens.issue(user.getEmail()),
                ttl.toSeconds(), user.getName(), user.getEmail(),
                user.getRole().label(), user.getProfileImage(), user.getTenantId(), user.isPlatformAdmin(),
                tenant == null ? null : TenantResponse.from(tenant));
    }

    public ProfileResponse profile(String email) {
        return ProfileResponse.from(activeUser(email));
    }

    @Transactional
    public ProfileResponse updateProfile(String email, ProfileRequest request) {
        AppUser user = activeUser(email);
        String image = request.profileImage();
        if (image != null && !image.isBlank()
                && !image.matches("^data:image/(png|jpeg|webp);base64,[A-Za-z0-9+/=]+$")) {
            throw new ConflictException("Profile photo must be a PNG, JPEG, or WebP image");
        }
        user.setName(request.name().trim());
        user.setProfileImage(image == null || image.isBlank() ? null : image);
        return ProfileResponse.from(users.save(user));
    }

    private AppUser activeUser(String email) {
        return users.findByEmailIgnoreCase(email)
                .filter(AppUser::isActive)
                .orElseThrow(() -> new BadCredentialsException("Your account is unavailable"));
    }

    /**
     * Self-service, so it takes the current password rather than trusting the session:
     * a token left open on a shared desk should not be enough to lock the owner out.
     *
     * <p>Every refresh token the account holds is revoked — a password is usually changed
     * because someone else may know it — and the caller is handed a fresh pair, so the
     * browser that made the change stays signed in while every other one is sent back to
     * the login page at its next renewal.
     */
    @Transactional
    public LoginResponse changePassword(String email, PasswordChangeRequest request) {
        AppUser user = users.findByEmailIgnoreCase(email)
                .filter(AppUser::isActive)
                .orElseThrow(() -> new BadCredentialsException("Invalid email or password"));
        if (!passwords.matches(request.currentPassword(), user.getPasswordHash())) {
            throw new BadCredentialsException("Your current password is not correct");
        }
        if (passwords.matches(request.newPassword(), user.getPasswordHash())) {
            throw new ConflictException("The new password must be different");
        }
        user.setPasswordHash(passwords.encode(request.newPassword()));
        user.setSessionsValidAfter(Instant.now());
        users.save(user);
        refreshTokens.endSessionsFor(user.getEmail());
        return session(user);
    }

    private String token(AppUser user) {
        Instant now = Instant.now();
        JwtClaimsSet.Builder claims = JwtClaimsSet.builder()
                .issuer("eclinician")
                .issuedAt(now)
                .expiresAt(now.plus(ttl))
                .subject(user.getEmail())
                // iat is whole seconds; this is what the session cut-off is compared with.
                .claim("iat_us", SessionCutoff.micros(now))
                .claim("name", user.getName())
                .claim("role", user.getRole().name());
        if (user.getTenantId() != null) {
            claims.claim("tenant", user.getTenantId());
        }
        // The console's own authority. It travels in the token for the same reason the
        // tenant does: the browser must not be able to award it to itself.
        if (user.isPlatformAdmin()) {
            claims.claim("platform", true);
        }
        // The header has to name HS256 explicitly; the encoder defaults to RS256 and
        // would then find no matching key.
        JwsHeader header = JwsHeader.with(MacAlgorithm.HS256).build();
        return tokens.encode(JwtEncoderParameters.from(header, claims.build())).getTokenValue();
    }
}
