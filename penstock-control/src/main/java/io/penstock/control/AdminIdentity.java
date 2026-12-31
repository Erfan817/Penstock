package io.penstock.control;

import java.util.UUID;
import io.penstock.common.error.GatewayErrorCode;
import io.penstock.common.error.GatewayException;
import org.jspecify.annotations.Nullable;

/** Resolve the actual resource's tenant server-side before authorizing access. */
@com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
@io.swagger.v3.oas.annotations.media.Schema(requiredProperties = {"username", "role"})
public record AdminIdentity(String username, Role role, @Nullable UUID tenantId) {
    public enum Role { ADMIN, TENANT_OWNER }

    public void requireGlobal() {
        if (role != Role.ADMIN) { throw new GatewayException(GatewayErrorCode.PERMISSION_DENIED); }
    }

    public void requireTenant(UUID resourceTenant) {
        if (resourceTenant == null || !(role == Role.ADMIN || role == Role.TENANT_OWNER && resourceTenant.equals(tenantId))) {
            throw new GatewayException(GatewayErrorCode.PERMISSION_DENIED);
        }
    }
}
