package com.ecommerce.orderservice.client;

import java.math.BigDecimal;

public record ProductDetailsResponse(
        String id,
        String name,
        BigDecimal price,
        String status
) {
}
