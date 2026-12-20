package com.eclinician.services;

import com.eclinician.domains.entities.AppUser;
import com.eclinician.domains.entities.Tenant;
import com.eclinician.repositories.TenantRepository;
import java.time.Instant;
import java.util.Optional;
import org.springframework.stereotype.Component;

/**
 * Decides whether a token is older than the last time its account's sessions were ended
 * — by a password change, a deactivation, or the hospital being suspended.
 *
 * <p>Compared to the microsecond, the precision the database keeps. A JWT's standard
 * {@code iat} is in whole seconds, which would let a token issued earlier in the same
 * second as a suspension survive it, so access tokens also carry {@code iat_us} (see
 * {@code AuthService}). The fresh pair a password change hands back is issued after the
 * cut-off is set, so it is never older than it.
 */
@Component
public class SessionCutoff {

    private final TenantRepository tenants;

    public SessionCutoff(TenantRepository tenants) {
        this.tenants = tenants;
    }

    public boolean predates(AppUser user, Instant issuedAt) {
        if (issuedAt == null) return true;
        Instant cutoff = latest(user.getSessionsValidAfter(), hospitalOf(user)
                .map(Tenant::getSessionsValidAfter).orElse(null));
        return cutoff != null && micros(issuedAt) < micros(cutoff);
    }

    /** The same rule sign-in applies: a hospital with no row of its own is not suspended. */
    public boolean hospitalIsActive(AppUser user) {
        return hospitalOf(user).map(Tenant::isActive).orElse(true);
    }

    private Optional<Tenant> hospitalOf(AppUser user) {
        return user.getTenantId() == null ? Optional.empty() : tenants.findById(user.getTenantId());
    }

    public static long micros(Instant instant) {
        return instant.getEpochSecond() * 1_000_000L + instant.getNano() / 1_000;
    }

    public static Instant fromMicros(long micros) {
        return Instant.ofEpochSecond(Math.floorDiv(micros, 1_000_000L),
                Math.floorMod(micros, 1_000_000L) * 1_000L);
    }

    private static Instant latest(Instant a, Instant b) {
        if (a == null) return b;
        if (b == null) return a;
        return a.isAfter(b) ? a : b;
    }
}
