package ai.datatalk.app;

/**
 * The signed-in user. {@code role} is the role inside the current workspace (OWNER, ADMIN, ANALYST, VIEWER);
 * {@code platformRole} is the instance-wide role (SUPER_ADMIN, USER). The two are independent: a platform
 * administrator gains no access to another workspace's connections or data.
 */
public record AuthenticatedUser(String id, String workspaceId, String email, String displayName, String role,
                                String platformRole, boolean onboarded, boolean hasPassword, boolean google) {

    public AuthenticatedUser(String id, String workspaceId, String email, String displayName, String role) {
        this(id, workspaceId, email, displayName, role, "USER", true, true, false);
    }

    /** Workspace owners and administrators manage connections, members, glossary and audit records. */
    public boolean workspaceAdmin() {
        return "OWNER".equals(role) || "ADMIN".equals(role);
    }

    public boolean platformAdmin() {
        return "SUPER_ADMIN".equals(platformRole);
    }

    public void requireAdmin() {
        if (!workspaceAdmin()) {
            throw ApiException.forbidden("Only a workspace owner or administrator can perform this operation.");
        }
    }

    public void requireAnalyst() {
        if ("VIEWER".equals(role)) {
            throw ApiException.forbidden("This operation requires analyst access.");
        }
    }

    /** AI model, MCP and platform-wide configuration is managed centrally, never by workspace users. */
    public void requirePlatformAdmin() {
        if (!platformAdmin()) {
            throw ApiException.forbidden("Only the platform administrator can manage AI models and platform settings.");
        }
    }
}
