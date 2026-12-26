package io.penstock.governance;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import org.junit.jupiter.api.Test;

class DevelopmentKeyVerifierTest {
    @Test
    void onlyTheConfiguredKeyMatches() {
        var value = "test-key-".repeat(4);
        var verifier = new DevelopmentKeyVerifier(value);
        assertThat(verifier.matches(value)).isTrue();
        assertThat(verifier.matches(value + "x")).isFalse();
        assertThat(verifier.matches("")).isFalse();
        assertThat(verifier.matches(null)).isFalse();
        assertThat(verifier.matches("x".repeat(4097))).isFalse();
        assertThat(verifier.toString()).doesNotContain(value);
    }

    @Test
    void invalidConfigurationFailsWithoutEchoingTheValue() {
        for (var value : List.of("", "x".repeat(23), "x".repeat(4097), " ".repeat(24),
                "x".repeat(24) + "\r", "x".repeat(24) + "\n")) {
            assertThatThrownBy(() -> new DevelopmentKeyVerifier(value))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("Development access key must contain 24 to 4096 characters");
        }
    }
}
