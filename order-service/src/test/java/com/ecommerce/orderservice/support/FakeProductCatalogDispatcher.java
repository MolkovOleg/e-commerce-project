package com.ecommerce.orderservice.support;

import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.RecordedRequest;
import org.jetbrains.annotations.NotNull;

public class FakeProductCatalogDispatcher extends Dispatcher {

    @Override
    public @NotNull MockResponse dispatch(@NotNull RecordedRequest request) throws InterruptedException {
        String path = request.getPath();
        if (path == null) {
            return new MockResponse().setResponseCode(404);
        }

        return switch (path) {
            case "/api/v1/products/SKU-100", "/api/v1/products/SKU-PUBLISH-100" ->
                    jsonResponse(path.substring(path.lastIndexOf('/') + 1), "1500.00", "PUBLISHED");
            case "/api/v1/products/SKU-200" -> jsonResponse("SKU-200", "2000.00", "PUBLISHED");
            case "/api/v1/products/SKU-SAGA-ORDER" -> jsonResponse("SKU-SAGA-ORDER", "3500.00", "PUBLISHED");
            case "/api/v1/products/SKU-EXPENSIVE" -> jsonResponse("SKU-EXPENSIVE", "9999999999.99", "PUBLISHED");
            case "/api/v1/products/SKU-ZERO-PRICE" -> jsonResponse("SKU-ZERO-PRICE", "0.00", "PUBLISHED");
            case "/api/v1/products/SKU-DRAFT" -> jsonResponse("SKU-DRAFT", "500.00", "DRAFT");
            case "/api/v1/products/SKU-DOWN" -> new MockResponse().setResponseCode(503);
            case "/api/v1/products/SKU-MISSING" -> new MockResponse().setResponseCode(404);
            default -> new MockResponse().setResponseCode(404);
        };
    }

    private @NotNull MockResponse jsonResponse(String id, String price, String status) {
        String body = """
                {
                    "id": "%s",
                    "name": "Product %s",
                    "price": "%s",
                    "status": "%s"
                }
                """.formatted(id, id, price, status);

        return new MockResponse()
                .setResponseCode(200)
                .addHeader("Content-Type", "application/json")
                .setBody(body);
    }
}

