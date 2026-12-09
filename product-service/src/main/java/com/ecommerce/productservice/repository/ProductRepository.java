package com.ecommerce.productservice.repository;

import com.ecommerce.productservice.domain.Product;
import com.ecommerce.productservice.domain.ProductStatus;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.mongodb.core.query.TextCriteria;
import org.springframework.data.mongodb.repository.MongoRepository;

public interface ProductRepository extends MongoRepository<Product, String> {

    // Полнотекстовый поиск
    Page<Product> findAllByStatus(ProductStatus status, TextCriteria criteria, Pageable pageable);
}
