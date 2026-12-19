package ai.datatalk.app;

import java.time.Instant;
import java.util.List;
import org.springframework.data.annotation.Id;

record Account(@Id String id, String workspaceId, String email, String displayName, String passwordHash,
               AuthService.Role role, boolean enabled, Instant createdAt, Boolean platformAdmin,
               List<Identity> identities, Instant lastSeenAt) {
    record Identity(String provider, String subject, String email, Instant linkedAt) {}

    boolean isPlatformAdmin() {
        return Boolean.TRUE.equals(platformAdmin);
    }

    List<Identity> identitiesOrEmpty() {
        return identities == null ? List.of() : identities;
    }

    AuthenticatedUser identity() {
        return new AuthenticatedUser(id, workspaceId, email, displayName, role.name(), isPlatformAdmin());
    }
}
