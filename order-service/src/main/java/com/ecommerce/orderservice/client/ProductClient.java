package com.ecommerce.orderservice.client;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;

import java.util.NoSuchElementException;

@Slf4j
@Component
public class ProductClient {

    private final RestClient restClient;

    public ProductClient(
            @Value("${product.service.url:http://127.0.0.1:8084}") String productServiceUrl
    ) {
        this.restClient = RestClient.builder()
                .baseUrl(productServiceUrl)
                .build();
    }

    /**
     * Запрашивает товар из каталога product-service.
     * Проверяет, что товар существует и опубликован (status = PUBLISHED)
     */
    public ProductDetailsResponse getPublishedProduct(String productId) {
        log.info("Fetching product details from product-service for productId={}", productId);

        try {
            ProductDetailsResponse product = restClient.get()
                    .uri("/api/v1/products/{id}", productId)
                    .retrieve()
                    .onStatus(status -> status.equals(HttpStatus.NOT_FOUND),
                            (request, response) -> {
                                throw new NoSuchElementException("Product not found with id=" + productId);
                            })
                    .onStatus(HttpStatusCode::isError,
                            (request, response) -> {
                                throw new IllegalStateException("Product service returned error: " + response.getStatusCode());
                            })
                    .body(ProductDetailsResponse.class);

            if (product == null || !"PUBLISHED".equalsIgnoreCase(product.status())) {
                log.warn("Product with id={} is not published (status={})",
                        productId, product != null ? product.status() : "null");
                throw new NoSuchElementException("Product with id=" + productId + " is not published");
            }
            return product;
        } catch (NoSuchElementException ex) {
            throw ex;
        } catch (HttpClientErrorException.NotFound ex) {
            throw new NoSuchElementException("Product not found with id=" + productId);
        } catch (Exception ex) {
            log.error("Failed to communicate with product-service for productId={}: {}", productId, ex.getMessage());
            throw new IllegalStateException("Failed to communicate with product-service: " + ex.getMessage(), ex);
        }
    }
}
