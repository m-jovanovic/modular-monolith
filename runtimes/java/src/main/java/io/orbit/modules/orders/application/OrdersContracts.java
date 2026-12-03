package io.orbit.modules.orders.application;

import io.orbit.common.application.ICommand;
import io.orbit.common.application.IQuery;
import io.orbit.common.application.PagedList;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public final class OrdersContracts {
    private OrdersContracts() {
    }

    public record OrderItemResponse(
            UUID id,
            UUID productId,
            String sku,
            String productName,
            int quantity,
            BigDecimal unitPrice,
            BigDecimal lineTotal) {
    }

    public record OrderResponse(
            UUID id,
            String orderNumber,
            UUID customerId,
            String customerName,
            String customerEmail,
            String shippingStreet,
            String shippingCity,
            String shippingCountry,
            String shippingPostalCode,
            String currency,
            BigDecimal totalAmount,
            String status,
            String carrier,
            String trackingCode,
            String rejectionReason,
            String cancellationReason,
            Instant createdAtUtc,
            Instant updatedAtUtc,
            List<OrderItemResponse> items) {
    }

    public record OrdersOverviewResponse(
            int totalOrders,
            int pendingStockCount,
            int confirmedCount,
            int shippedCount,
            int deliveredCount,
            int rejectedOrCancelledCount,
            BigDecimal confirmedRevenue) {
    }

    public record PlaceOrderLineRequest(UUID productId, int quantity) {
    }

    public record PlaceOrderCommand(
            UUID customerId,
            String fallbackEmail,
            String recipientName,
            String shippingStreet,
            String shippingCity,
            String shippingCountry,
            String shippingPostalCode,
            List<PlaceOrderLineRequest> items) implements ICommand<UUID> {
    }

    public record CancelOrderCommand(UUID orderId, String reason) implements ICommand<Void> {
    }

    public record UpsertCustomerCommand(
            UUID customerId,
            String email,
            String firstName,
            String lastName) implements ICommand<Void> {
    }

    public record GetOrderByIdQuery(UUID orderId) implements IQuery<OrderResponse> {
    }

    public record GetOrdersQuery(
            UUID customerId,
            String status,
            int page,
            int pageSize) implements IQuery<PagedList<OrderResponse>> {
    }

    public record GetOrdersOverviewQuery() implements IQuery<OrdersOverviewResponse> {
    }

    public interface IOrdersReadQueries {
        Optional<OrderResponse> findOrderById(UUID orderId);

        PagedList<OrderResponse> findOrders(UUID customerId, String status, int page, int pageSize);

        OrdersOverviewResponse computeOverview();
    }
}
