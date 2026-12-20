package com.eclinician.security;

import com.eclinician.domains.entities.AppUser;
import com.eclinician.domains.entities.Tenant;
import com.eclinician.repositories.TenantRepository;
import com.eclinician.repositories.UserRepository;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.OAuth2ErrorCodes;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Component;

/**
 * Refuses a correctly signed, unexpired token whose account has since been deactivated
 * or whose hospital has been suspended.
 *
 * <p>The token alone cannot know either: it was true when it was issued and stays valid
 * for its whole lifetime (eight hours by default). Without this check a member of staff
 * removed at nine in the morning could keep reading patient records until five. It costs
 * two primary-key-sized lookups per request, which is the price of "stops working
 * immediately" meaning what it says.
 */
@Component
public class ActiveAccountValidator implements OAuth2TokenValidator<Jwt> {

    private static final OAuth2Error CLOSED = new OAuth2Error(OAuth2ErrorCodes.INVALID_TOKEN,
            "This account is no longer active", null);

    private final UserRepository users;
    private final TenantRepository tenants;

    public ActiveAccountValidator(UserRepository users, TenantRepository tenants) {
        this.users = users;
        this.tenants = tenants;
    }

    @Override
    public OAuth2TokenValidatorResult validate(Jwt token) {
        String email = token.getSubject();
        boolean open = email != null && users.findByEmailIgnoreCase(email)
                .filter(AppUser::isActive)
                .filter(this::hospitalIsActive)
                .isPresent();
        return open ? OAuth2TokenValidatorResult.success() : OAuth2TokenValidatorResult.failure(CLOSED);
    }

    /** The same rule sign-in applies: a hospital with no row of its own is not suspended. */
    private boolean hospitalIsActive(AppUser user) {
        return user.getTenantId() == null
                || tenants.findById(user.getTenantId()).map(Tenant::isActive).orElse(true);
    }
}
