package ai.datatalk.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class GitHubEmailsTest {
    private static Map<String, Object> email(String address, boolean primary, boolean verified) {
        return Map.of("email", address, "primary", primary, "verified", verified);
    }

    @Test
    void picksPrimaryVerified() {
        var emails = List.of(email("b@x.com", false, true), email("a@x.com", true, true));
        assertThat(GitHubEmails.primaryVerified(emails)).contains("a@x.com");
    }

    @Test
    void ignoresUnverifiedPrimary() {
        var emails = List.of(email("a@x.com", true, false), email("b@x.com", false, true));
        assertThat(GitHubEmails.primaryVerified(emails)).isEmpty();
    }

    @Test
    void emptyListEmpty() {
        assertThat(GitHubEmails.primaryVerified(List.of())).isEmpty();
        assertThat(GitHubEmails.primaryVerified(null)).isEmpty();
    }

    @Test
    void oidcEmailCountsOnlyWhenVerified() {
        assertThat(GitHubEmails.verifiedOidcEmail(Map.of("email", "a@x.com", "email_verified", true))).contains("a@x.com");
        assertThat(GitHubEmails.verifiedOidcEmail(Map.of("email", "a@x.com", "email_verified", false))).isEmpty();
        assertThat(GitHubEmails.verifiedOidcEmail(Map.of("email", "a@x.com"))).isEmpty();
        assertThat(GitHubEmails.verifiedOidcEmail(Map.of("email", "a@x.com", "email_verified", "true"))).isEmpty();
    }

    @Test
    void emailsUrlDerivedFromUserInfoUri() {
        assertThat(GitHubEmails.emailsUrl("https://api.github.com/user")).isEqualTo("https://api.github.com/user/emails");
        assertThat(GitHubEmails.emailsUrl("http://127.0.0.1:9999/user")).isEqualTo("http://127.0.0.1:9999/user/emails");
        assertThat(GitHubEmails.emailsUrl("https://example.test/other")).isEqualTo("https://api.github.com/user/emails");
        assertThat(GitHubEmails.emailsUrl(null)).isEqualTo("https://api.github.com/user/emails");
    }
}
