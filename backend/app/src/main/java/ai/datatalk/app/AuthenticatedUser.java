package ai.datatalk.app;

public record AuthenticatedUser(String id, String workspaceId, String email, String displayName, String role,
                                boolean platformAdmin) {
    public void requireAdmin() {
        if (!"ADMIN".equals(role)) {
            throw ApiException.forbidden("Only an administrator can perform this operation.");
        }
    }

    public void requirePlatformAdmin() {
        if (!platformAdmin) {
            throw ApiException.forbidden("Only a platform administrator can perform this operation.");
        }
    }

    public void requireAnalyst() {
        if ("VIEWER".equals(role)) {
            throw ApiException.forbidden("This operation requires analyst access.");
        }
    }
}
