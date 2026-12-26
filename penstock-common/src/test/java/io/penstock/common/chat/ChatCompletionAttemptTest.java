package io.penstock.common.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

import java.util.List;
import java.util.concurrent.Flow;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class ChatCompletionAttemptTest {
    private static final ChatRequest REQUEST = new ChatRequest("model",
            List.of(new ChatMessage(ChatMessage.Role.USER, "test-prompt-body")),
            false, false, 16, null, null, List.of());

    @Test
    void lambdaAttemptStillCompilesAndInheritsNoOpValidate() throws NoSuchMethodException {
        ChatCompletionAttempt attempt = request -> subscriber -> { };
        var validate = ChatCompletionAttempt.class.getMethod("validate", ChatRequest.class);

        assertThat(validate.isDefault()).isTrue();
        assertThatCode(() -> attempt.validate(REQUEST)).doesNotThrowAnyException();
    }

    @Test
    void validateCanBeOverriddenByAnAttempt() {
        var validated = new AtomicReference<ChatRequest>();
        ChatCompletionAttempt attempt = new ChatCompletionAttempt() {
            @Override
            public Flow.Publisher<ChatResponse> complete(ChatRequest request) {
                throw new UnsupportedOperationException();
            }

            @Override
            public void validate(ChatRequest request) {
                validated.set(request);
            }
        };

        attempt.validate(REQUEST);
        assertThat(validated).hasValue(REQUEST);
    }
}
