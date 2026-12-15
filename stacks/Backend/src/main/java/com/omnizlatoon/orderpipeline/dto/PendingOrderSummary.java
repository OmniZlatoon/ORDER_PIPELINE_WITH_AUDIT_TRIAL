package com.omnizlatoon.orderpipeline.dto;

import com.omnizlatoon.orderpipeline.entity.Order;

import java.math.BigDecimal;
import java.time.LocalDateTime;

public record PendingOrderSummary(
        Long orderId,
        String orderReference,
        String orderStatus,
        String paymentStatus,
        BigDecimal totalAmount,
        LocalDateTime createdAt
) {
    public static PendingOrderSummary from(Order order) {
        return new PendingOrderSummary(
                order.getId(),
                order.getOrderReference(),
                order.getOrderStatus().name(),
                order.getPaymentStatus().name(),
                order.getTotalAmount(),
                order.getCreatedAt()
        );
    }
}
