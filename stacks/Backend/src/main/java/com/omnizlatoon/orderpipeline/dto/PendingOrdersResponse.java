package com.omnizlatoon.orderpipeline.dto;

import java.util.List;

public record PendingOrdersResponse(
        List<PendingOrderSummary> orders,
        int page,
        boolean hasMore,
        boolean hasPendingTransactions
) {
}
