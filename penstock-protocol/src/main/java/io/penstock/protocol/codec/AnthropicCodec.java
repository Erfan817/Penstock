package io.penstock.protocol.codec;

import io.penstock.common.chat.Protocol;
import io.penstock.common.protocol.StreamDecoder;

/** Anthropic Messages, bounded to the common text capability profile. */
public final class AnthropicCodec extends TextCodec {
    public AnthropicCodec() {
        super(Protocol.ANTHROPIC);
    }

    @Override
    public StreamDecoder newDecoder() {
        return new AnthropicDecoder();
    }
}
