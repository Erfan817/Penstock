package io.penstock.common.protocol;

import io.penstock.common.chat.ChatRequest;
import io.penstock.common.chat.ChatResponse;
import io.penstock.common.chat.Protocol;
import io.penstock.common.error.GatewayErrorCode;

/** Synchronous bounded encoding only. Network IO belongs to the gateway transport. */
public interface ProtocolCodec {
    Protocol protocol();
    CapabilityProfile capabilities();
    ChatRequest decodeRequest(byte[] payload, int defaultMaxTokens);
    byte[] encodeRequest(ChatRequest request, String physicalModel);
    ChatResponse decodeResponse(byte[] payload);
    byte[] encodeResponse(ChatResponse response, String logicalModel);
    byte[] encodeError(GatewayErrorCode code);
    StreamDecoder newDecoder();
    StreamEncoder newEncoder(String logicalModel, boolean includeUsage);
}
