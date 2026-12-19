package ai.datatalk.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

class SealedCookiesTest {
    private final SealedCookies cookies = new SealedCookies("secret-one");

    @Test
    void roundTrip() {
        String sealed = cookies.seal("hello".getBytes(StandardCharsets.UTF_8));
        assertThat(cookies.open(sealed)).map(b -> new String(b, StandardCharsets.UTF_8)).contains("hello");
    }

    @Test
    void tamperedIsEmpty() {
        String sealed = cookies.seal("hello".getBytes(StandardCharsets.UTF_8));
        char last = sealed.charAt(sealed.length() - 2);
        String tampered = sealed.substring(0, sealed.length() - 2) + (last == 'A' ? 'B' : 'A') + sealed.charAt(sealed.length() - 1);
        assertThat(cookies.open(tampered)).isEmpty();
    }

    @Test
    void otherKeyIsEmpty() {
        String sealed = cookies.seal("hello".getBytes(StandardCharsets.UTF_8));
        assertThat(new SealedCookies("secret-two").open(sealed)).isEmpty();
    }

    @Test
    void garbageIsEmpty() {
        assertThat(cookies.open("not base64 !!")).isEmpty();
        assertThat(cookies.open("")).isEmpty();
        assertThat(cookies.open(null)).isEmpty();
        assertThat(cookies.open("AAAA")).isEmpty();
    }
}
