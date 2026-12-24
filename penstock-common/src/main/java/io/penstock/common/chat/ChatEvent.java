package io.penstock.common.chat;

import java.util.Objects;

/** Incremental events. Only nonempty text is visible in the initial capability profile. */
public sealed interface ChatEvent {
    default boolean visible() {
        return this instanceof TextDelta delta && !delta.text().isEmpty();
    }

    record Start(String id) implements ChatEvent {
        public Start {
            Objects.requireNonNull(id, "id");
            if (id.isBlank() || id.length() > 256) {
                throw new IllegalArgumentException("Invalid stream identifier");
            }
        }
    }

    record TextDelta(String text) implements ChatEvent {
        public TextDelta {
            Objects.requireNonNull(text, "text");
        }

        @Override
        public String toString() {
            return "TextDelta[textLength=" + text.length() + "]";
        }
    }

    record UsageUpdate(Usage usage) implements ChatEvent {
        public UsageUpdate {
            Objects.requireNonNull(usage, "usage");
        }
    }

    record Finish(FinishReason reason) implements ChatEvent {
        public Finish {
            Objects.requireNonNull(reason, "reason");
        }
    }

    /** An explicit provider terminal marker, distinct from a transport disconnect. */
    record Done() implements ChatEvent {}
}
