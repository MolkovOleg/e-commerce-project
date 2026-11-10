package com.ecommerce.userservice.controller;

import com.ecommerce.common.security.Role;
import com.ecommerce.common.security.RoleChecker;
import com.ecommerce.userservice.dto.AddressRequest;
import com.ecommerce.userservice.dto.AddressResponse;
import com.ecommerce.userservice.dto.UpdateRolesRequest;
import com.ecommerce.userservice.dto.UpdateUserProfileRequest;
import com.ecommerce.userservice.dto.UserProfileResponse;
import com.ecommerce.userservice.service.UserService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/users")
@RequiredArgsConstructor
@Tag(name = "User Profile Controller", description = "Endpoints for managing user profiles, deliver addresses and roles")
public class UserController {

    private final UserService userService;

    @GetMapping("/{profileId}")
    @Operation(summary = "Get user profile by ID (UUID)")
    public ResponseEntity<UserProfileResponse> getUserProfile(
            @RequestHeader(value = "X-User-Id", required = false) UUID currentUserId,
            @RequestHeader(value = "X-User-Roles", defaultValue = "") String rolesHeader,
            @PathVariable UUID profileId) {

        RoleChecker.requireSelfOrAdmin(currentUserId, rolesHeader, profileId);
        return ResponseEntity.ok(userService.getProfile(profileId));
    }

    @PutMapping("/{profileId}")
    @Operation(summary = "Update user profile details (first name, last name, phone)")
    public ResponseEntity<UserProfileResponse> updateUserProfile(
            @RequestHeader(value = "X-User-Id", required = false) UUID currentUserId,
            @RequestHeader(value = "X-User-Roles", defaultValue = "") String rolesHeader,
            @PathVariable UUID profileId,
            @Valid @RequestBody UpdateUserProfileRequest request) {

        RoleChecker.requireSelfOrAdmin(currentUserId, rolesHeader, profileId);
        return ResponseEntity.ok(userService.updateProfile(profileId, request));
    }

    @GetMapping("/{profileId}/addresses")
    @Operation(summary = "Get all delivery addresses for a user")
    public ResponseEntity<List<AddressResponse>> getAddresses(
            @RequestHeader(value = "X-User-Id", required = false) UUID currentUserId,
            @RequestHeader(value = "X-User-Roles", defaultValue = "") String rolesHeader,
            @PathVariable UUID profileId) {

        RoleChecker.requireSelfOrAdmin(currentUserId, rolesHeader, profileId);
        return ResponseEntity.ok(userService.getAddresses(profileId));
    }

    @PostMapping("/{profileId}/addresses")
    @Operation(summary = "Add a new delivery address")
    public ResponseEntity<AddressResponse> addAddress(
            @RequestHeader(value = "X-User-Id", required = false) UUID currentUserId,
            @RequestHeader(value = "X-User-Roles", defaultValue = "") String rolesHeader,
            @PathVariable UUID profileId,
            @Valid @RequestBody AddressRequest request) {

        RoleChecker.requireSelfOrAdmin(currentUserId, rolesHeader, profileId);
        return ResponseEntity
                .status(HttpStatus.CREATED)
                .body(userService.addAddress(profileId, request));
    }

    @DeleteMapping("/{profileId}/addresses/{addressId}")
    @Operation(summary = "Delete delivery address")
    public ResponseEntity<Void> deleteAddress(
            @RequestHeader(value = "X-User-Id", required = false) UUID currentUserId,
            @RequestHeader(value = "X-User-Roles", defaultValue = "") String rolesHeader,
            @PathVariable UUID profileId,
            @PathVariable UUID addressId) {

        RoleChecker.requireSelfOrAdmin(currentUserId, rolesHeader, profileId);
        userService.deleteAddress(addressId, profileId);
        return ResponseEntity.noContent().build();
    }

    @PatchMapping("/{profileId}/roles")
    @Operation(summary = "Update roles for user profile")
    public ResponseEntity<UserProfileResponse> updateRoles(
            @RequestHeader(value = "X-User-Roles", defaultValue = "") String rolesHeader,
            @PathVariable UUID profileId,
            @Valid @RequestBody UpdateRolesRequest request) {

        RoleChecker.requireAnyRole(rolesHeader, Role.ROLE_ADMIN);
        return ResponseEntity.ok(userService.updateRoles(profileId, request));
    }
}
