package com.ecommerce.orderservice.client;

import com.ecommerce.common.exception.ServiceUnavailableException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.io.IOException;
import java.math.BigDecimal;
import java.util.NoSuchElementException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withException;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class ProductClientTest {

    private MockRestServiceServer mockServer;
    private ProductClient productClient;

    @BeforeEach
    void setUp() {
        RestClient.Builder builder = RestClient.builder().baseUrl("http://product-service");
        this.mockServer = MockRestServiceServer.bindTo(builder).build();
        this.productClient = new ProductClient(builder.build());
    }

    @Test
    @DisplayName("Успешное получение опубликованного товара (PUBLISHED) из product-service")
    void getPublishedProductShouldReturnProductWhenPublished() {
        String body = """
                {
                    "id": "prod-1",
                    "name": "MacBook Pro",
                    "price": "1999.99",
                    "status": "PUBLISHED"
                } 
                """;

        mockServer.expect(requestTo("http://product-service/api/v1/products/prod-1"))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess(body, MediaType.APPLICATION_JSON));

        ProductDetailsResponse response = productClient.getPublishedProduct("prod-1");

        assertThat(response.id()).isEqualTo("prod-1");
        assertThat(response.price()).isEqualByComparingTo(new BigDecimal("1999.99"));
        assertThat(response.status()).isEqualTo("PUBLISHED");
        mockServer.verify();
    }

    @Test
    @DisplayName("Товар не найден (404) -> NoSuchElementException")
    void getPublishedProductShouldThrowNotFoundOn404() {
        mockServer.expect(requestTo("http://product-service/api/v1/products/miss"))
                .andRespond(withStatus(HttpStatus.NOT_FOUND));

        assertThatThrownBy(() -> productClient.getPublishedProduct("miss"))
                .isInstanceOf(NoSuchElementException.class)
                .hasMessageContaining("Product not found with id");

        mockServer.verify();
    }

    @Test
    @DisplayName("Неопубликованный товар (DRAFT) -> NoSuchElementException")
    void getPublishedProductShouldThrowNotFoundWhenDraft() {
        String body = """
                {
                    "id": "prod-draft",
                    "name": "MacBook Pro",
                    "price": "1999.99",
                    "status": "DRAFT"
                } 
                """;

        mockServer.expect(requestTo("http://product-service/api/v1/products/prod-draft"))
                .andRespond(withSuccess(body, MediaType.APPLICATION_JSON));

        assertThatThrownBy(() -> productClient.getPublishedProduct("prod-draft"))
                .isInstanceOf(NoSuchElementException.class)
                .hasMessageContaining("is not published");

        mockServer.verify();
    }

    @Test
    @DisplayName("Ошибка 400 от product-service -> IllegalArgumentException (а не 503)")
    void getPublishedProductShouldThrowIllegalArgumentOn400() {
        mockServer.expect(requestTo("http://product-service/api/v1/products/bad-id"))
                .andRespond(withStatus(HttpStatus.BAD_REQUEST));
        assertThatThrownBy(() -> productClient.getPublishedProduct("bad-id"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("400");
        mockServer.verify();
    }

    @Test
    @DisplayName("Ошибка 500/503 от product-service -> ServiceUnavailableException (503, а не 409)")
    void getPublishedProductShouldThrowServiceUnavailableOn5xx() {
        mockServer.expect(requestTo("http://product-service/api/v1/products/prod-1"))
                .andRespond(withStatus(HttpStatus.INTERNAL_SERVER_ERROR));

        assertThatThrownBy(() -> productClient.getPublishedProduct("prod-1"))
                .isInstanceOf(ServiceUnavailableException.class)
                .hasMessageContaining("500");

        mockServer.verify();
    }

    @Test
    @DisplayName("Сетевой сбой / таймаут при обращении к product-service -> ServiceUnavailableException")
    void getPublishedProductShouldThrowServiceUnavailableOnNetworkError() {
        mockServer.expect(requestTo("http://product-service/api/v1/products/prod-1"))
                .andRespond(withException(new IOException("Connection refused")));
        assertThatThrownBy(() -> productClient.getPublishedProduct("prod-1"))
                .isInstanceOf(ServiceUnavailableException.class)
                .hasMessageContaining("unavailable");
        mockServer.verify();
    }
}
