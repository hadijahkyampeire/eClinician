package com.eclinician.security;

import com.eclinician.domains.entities.AppUser;
import com.eclinician.repositories.UserRepository;
import com.eclinician.services.SessionCutoff;
import java.time.Instant;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.OAuth2ErrorCodes;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Component;

/**
 * Refuses a correctly signed, unexpired token whose account has since been deactivated,
 * whose hospital has been suspended, or which was issued before the account's sessions
 * were last ended (a password change, a deactivation or a suspension — even one since
 * undone).
 *
 * <p>The token alone cannot know any of that: it was true when it was issued and stays
 * valid for its whole lifetime (eight hours by default). Without this check a member of
 * staff removed at nine in the morning could keep reading patient records until five. It
 * costs two primary-key-sized lookups per request, which is the price of "stops working
 * immediately" meaning what it says.
 */
@Component
public class ActiveAccountValidator implements OAuth2TokenValidator<Jwt> {

    private static final OAuth2Error CLOSED = new OAuth2Error(OAuth2ErrorCodes.INVALID_TOKEN,
            "This session is no longer valid", null);

    private final UserRepository users;
    private final SessionCutoff cutoff;

    public ActiveAccountValidator(UserRepository users, SessionCutoff cutoff) {
        this.users = users;
        this.cutoff = cutoff;
    }

    @Override
    public OAuth2TokenValidatorResult validate(Jwt token) {
        String email = token.getSubject();
        boolean open = email != null && users.findByEmailIgnoreCase(email)
                .filter(AppUser::isActive)
                .filter(cutoff::hospitalIsActive)
                .filter(user -> !cutoff.predates(user, issuedAt(token)))
                .isPresent();
        return open ? OAuth2TokenValidatorResult.success() : OAuth2TokenValidatorResult.failure(CLOSED);
    }

    /** The microsecond issue time this API stamps; the whole-second {@code iat} otherwise. */
    private static Instant issuedAt(Jwt token) {
        Object micros = token.getClaims().get("iat_us");
        return micros instanceof Number number
                ? SessionCutoff.fromMicros(number.longValue()) : token.getIssuedAt();
    }
}
