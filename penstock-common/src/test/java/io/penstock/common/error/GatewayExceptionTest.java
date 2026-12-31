package io.penstock.common.error;

import static io.penstock.common.error.GatewayErrorCode.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

import org.junit.jupiter.api.Test;

class GatewayExceptionTest {
    @Test void carriesOnlyLocalWaitTimesAndStableMessages() {
        for (var code : GatewayErrorCode.values()) {
            assertThat(new GatewayException(code).retryAfterSeconds()).isZero();
            if (code != RPM_LIMIT_EXCEEDED && code != TPM_LIMIT_EXCEEDED) {
                assertThatIllegalArgumentException().isThrownBy(() -> GatewayException.rateLimited(code, 1));
                continue;
            }
            for (int seconds : new int[]{1, 17, 61}) {
                var error = GatewayException.rateLimited(code, seconds);
                assertThat(error).hasMessage(code.defaultMessage()).hasNoCause();
                assertThat(error.code()).isSameAs(code);
                assertThat(error.retryAfterSeconds()).isEqualTo(seconds);
            }
            assertThatIllegalArgumentException().isThrownBy(() -> GatewayException.rateLimited(code, 0));
            assertThatIllegalArgumentException().isThrownBy(() -> GatewayException.rateLimited(code, 62));
        }
    }
}
