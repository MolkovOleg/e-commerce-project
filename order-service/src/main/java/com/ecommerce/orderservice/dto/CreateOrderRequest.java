package com.ecommerce.orderservice.dto;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.Size;

import java.util.List;

public record CreateOrderRequest(

        @NotEmpty(message = "Order must have one item or more")
        @Size(max = 100, message = "Order cannot contain more than 100 items")
        List<@Valid OrderItemRequest> items
) {
}
