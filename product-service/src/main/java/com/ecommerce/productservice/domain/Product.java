package com.ecommerce.productservice.domain;


import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.index.CompoundIndex;
import org.springframework.data.mongodb.core.index.CompoundIndexes;
import org.springframework.data.mongodb.core.index.TextIndexed;
import org.springframework.data.mongodb.core.mapping.Document;
import org.springframework.data.mongodb.core.mapping.Field;
import org.springframework.data.mongodb.core.mapping.FieldType;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;

@Document(collection = "products")
@CompoundIndexes({
        @CompoundIndex(name = "status_created_idx", def = "{'status': 1, 'createdAt': -1}"),
        @CompoundIndex(name = "status_category_created_idx", def = "{'status': 1, 'category': 1, 'createdAt': -1}"),
        @CompoundIndex(name = "status_price_created_idx", def = "{'status': 1, 'price': 1, 'createdAt': -1}"),
        @CompoundIndex(name = "status_category_price_created_idx", def = "{'status': 1, 'category': 1, 'price': 1, 'createdAt': -1}")
})
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class Product {

    @Id
    private String id;

    @TextIndexed(weight = 3) // Приоритет при полнотекстовом поиске
    private String name;

    @TextIndexed(weight = 1)
    private String description;

    private String category;

    @Field(targetType = FieldType.DECIMAL128)
    private BigDecimal price;

    @Builder.Default
    private ProductStatus status = ProductStatus.DRAFT;

    private Map<String, Object> attributes;

    private List<String> images;

    private Instant createdAt;

    private Instant updatedAt;

}
