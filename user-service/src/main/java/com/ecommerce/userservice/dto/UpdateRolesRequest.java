package com.ecommerce.userservice.dto;

import com.ecommerce.common.security.Role;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;

import java.util.Set;

public record UpdateRolesRequest(
        @NotEmpty(message = "Roles set cannot be empty")
        Set<@NotNull(message = "Role cannot be null") Role> roles
) {
}
