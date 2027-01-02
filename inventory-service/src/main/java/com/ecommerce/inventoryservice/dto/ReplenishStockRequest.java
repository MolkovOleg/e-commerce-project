package com.ecommerce.inventoryservice.dto;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

public record ReplenishStockRequest(
        @NotBlank(message = "Stock ID cannot be blank")
        @Size(max = 100, message = "Stock ID must not exceed 100 characters")
        String stockId,

        @NotNull(message = "Quantity is required")
        @Min(value = 1, message = "Quantity must be at least 1")
        @Max(value = 1_000_000_000, message = "Quantity must not exceed 1_000_000_000")
        Integer quantity
) {
}
