package io.penstock.protocol.codec;

import io.penstock.common.chat.Protocol;
import io.penstock.common.protocol.StreamDecoder;

/** OpenAI Chat Completions, bounded to the common text capability profile. */
public final class OpenAiCodec extends TextCodec {
    public OpenAiCodec() {
        super(Protocol.OPENAI);
    }

    @Override
    public StreamDecoder newDecoder() {
        return new OpenAiDecoder();
    }
}
