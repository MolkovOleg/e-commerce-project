package com.ecommerce.orderservice.client;

import com.ecommerce.common.exception.ServiceUnavailableException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.time.Duration;
import java.util.NoSuchElementException;

@Slf4j
@Component
public class ProductClient {

    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(2);
    private static final Duration READ_TIMEOUT = Duration.ofSeconds(3);
    private final RestClient restClient;

    /**
     * Основной конструктор для Spring DI.
     * Настраиваемые явные connect/read таймауты
     */
    @Autowired
    public ProductClient(
            RestClient.Builder restClient,
            @Value("${product.service.url:http://127.0.0.1:8084}") String productServiceUrl
    ) {
        SimpleClientHttpRequestFactory requestFactory = new SimpleClientHttpRequestFactory();
        requestFactory.setConnectTimeout(CONNECT_TIMEOUT);
        requestFactory.setReadTimeout(READ_TIMEOUT);

        this.restClient = restClient
                .baseUrl(productServiceUrl)
                .requestFactory(requestFactory)
                .build();
    }

    /**
     * Конструктор для модульных тестов
     */
    ProductClient(RestClient restClient) {
        this.restClient = restClient;
    }

    /**
     * Запрашивает товар из каталога product-service и валидирует его доступность для заказа.
     * - 404 или статус != PUBLISHED -> NoSuchElementException (404 Not Found)
     * - прочие 4xx -> IllegalArgumentException (400 Bad Request)
     * - 5xx / сетевой сбой / таймаут -> ServiceUnavailableException (503 Service Unavailable)
     */
    public ProductDetailsResponse getPublishedProduct(String productId) {
        log.info("Fetching product details from product-service for productId={}", productId);

        try {
            ProductDetailsResponse product = restClient.get()
                    .uri("/api/v1/products/{id}", productId)
                    .retrieve()
                    .onStatus(status -> status.isSameCodeAs(HttpStatus.NOT_FOUND),
                            (request, response) -> {
                                throw new NoSuchElementException("Product not found with id=" + productId);
                            })
                    .onStatus(HttpStatusCode::is4xxClientError,
                            (request, response) -> {
                                throw new IllegalArgumentException("Invalid product request for id=" + productId
                                        + ", status=" + response.getStatusCode());
                            })
                    .onStatus(HttpStatusCode::is5xxServerError,
                            (request, response) -> {
                                throw new ServiceUnavailableException(
                                        "Product service returned error: " + response.getStatusCode());
                            })
                    .body(ProductDetailsResponse.class);

            if (product == null || !"PUBLISHED".equalsIgnoreCase(product.status())) {
                log.warn("Product with id={} is not published (status={})",
                        productId, product != null ? product.status() : "null");
                throw new NoSuchElementException("Product with id=" + productId + " is not published");
            }

            if (product.price() == null || product.price().signum() <= 0) {
                log.error("Product with id={} has invalid price={}", productId, product.price());
                throw new ServiceUnavailableException(
                        "Product service returned invalid price for productId=" + productId);
            }

            return product;
        } catch (NoSuchElementException | IllegalArgumentException | ServiceUnavailableException ex) {
            throw ex;
        } catch (Exception ex) {
            log.error("Failed to communicate with product-service for productId={}: {}", productId, ex.getMessage());
            throw new ServiceUnavailableException(
                    "Product service is unavailable: " + ex.getMessage(), ex);
        }
    }
}
