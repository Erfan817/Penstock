package io.penstock.common.protocol;

import java.util.List;
import io.penstock.common.chat.ChatEvent;

/** Request-local encoder. Returned strings are complete SSE frames. */
public interface StreamEncoder {
    List<String> accept(ChatEvent event);
}
