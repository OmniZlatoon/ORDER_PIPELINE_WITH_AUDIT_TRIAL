package com.omnizlatoon.orderpipeline.service;

import com.omnizlatoon.orderpipeline.dto.FapshiWebhookRequest;
import com.omnizlatoon.orderpipeline.dto.OrderResponse;
import com.omnizlatoon.orderpipeline.entity.AuditExecutionStatus;
import com.omnizlatoon.orderpipeline.entity.Order;
import com.omnizlatoon.orderpipeline.entity.OrderStatus;
import com.omnizlatoon.orderpipeline.entity.PaymentStatus;
import com.omnizlatoon.orderpipeline.pattern.template.BookstoreOrderProcessor;
import com.omnizlatoon.orderpipeline.repository.OrderRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.web.server.ResponseStatusException;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicBoolean;

@Service
public class FapshiWebhookService {
    private static final Logger logger = LoggerFactory.getLogger(FapshiWebhookService.class);
    private static final Set<String> ACCEPTED_STATUSES =
            Set.of("CREATED", "PENDING", "SUCCESSFUL", "FAILED", "EXPIRED");
    private static final Duration RECONCILIATION_INTERVAL = Duration.ofSeconds(15);

    private final FapshiApiClient fapshiApiClient;
    private final OrderRepository orderRepository;
    private final AuditService auditService;
    private final BookstoreOrderProcessor processor;
    private final HostedPaymentService hostedPaymentService;
    private final ConcurrentMap<String, Instant> lastStatusCheckAt = new ConcurrentHashMap<>();

    public FapshiWebhookService(
            FapshiApiClient fapshiApiClient,
            OrderRepository orderRepository,
            AuditService auditService,
            BookstoreOrderProcessor processor,
            HostedPaymentService hostedPaymentService
    ) {
        this.fapshiApiClient = fapshiApiClient;
        this.orderRepository = orderRepository;
        this.auditService = auditService;
        this.processor = processor;
        this.hostedPaymentService = hostedPaymentService;
    }

    @Transactional
    public OrderResponse resumeCheckout(Long orderId) {
        Order order = orderRepository.findByIdForUpdate(orderId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Order not found."));
        if (order.getPaymentStatus() != PaymentStatus.PENDING) {
            return OrderResponse.from(order);
        }
        if (order.getPaymentLink() != null && !order.getPaymentLink().isBlank()) {
            return OrderResponse.from(order, true);
        }

        if (order.getFapshiTransactionId() != null && !order.getFapshiTransactionId().isBlank()) {
            requireKnownPaymentAmount(order);
            expireForRecovery(order, order.getFapshiTransactionId(), true);
            return OrderResponse.from(order, order.getPaymentStatus() == PaymentStatus.PENDING);
        }

        List<FapshiApiClient.TransactionStatusResponse> matches = findMatchingTransactions(order);
        List<FapshiApiClient.TransactionStatusResponse> successful = matches.stream()
                .filter(transaction -> "SUCCESSFUL".equalsIgnoreCase(transaction.status()))
                .toList();
        if (!successful.isEmpty()) {
            applyProviderStatus(order, successful.get(0));
            return OrderResponse.from(order);
        }

        List<FapshiApiClient.TransactionStatusResponse> active = matches.stream()
                .filter(transaction -> Set.of("CREATED", "PENDING")
                        .contains(transaction.status().toUpperCase(Locale.ROOT)))
                .toList();
        if (active.size() > 1) {
            throw new ResponseStatusException(
                    HttpStatus.CONFLICT, "Multiple active payment attempts need manual reconciliation.");
        }
        if (!active.isEmpty()) {
            expireForRecovery(order, active.get(0).transId(), true);
            return OrderResponse.from(order, order.getPaymentStatus() == PaymentStatus.PENDING);
        }
        List<FapshiApiClient.TransactionStatusResponse> failed = matches.stream()
                .filter(transaction -> "FAILED".equalsIgnoreCase(transaction.status()))
                .toList();
        if (!failed.isEmpty()) {
            if (failed.size() > 1 || matches.size() > 1) {
                throw new ResponseStatusException(
                        HttpStatus.CONFLICT, "Multiple payment attempts need manual reconciliation.");
            }
            expireForRecovery(order, failed.get(0).transId(), true);
            return OrderResponse.from(order, order.getPaymentStatus() == PaymentStatus.PENDING);
        }

        return startReplacementCheckout(order);
    }

    @Transactional
    public OrderResponse cancelPendingOrder(Long orderId) {
        Order order = orderRepository.findByIdForUpdate(orderId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Order not found."));
        if (order.getPaymentStatus() != PaymentStatus.PENDING) {
            return OrderResponse.from(order);
        }

        String transactionId = order.getFapshiTransactionId();
        if (transactionId == null || transactionId.isBlank()) {
            List<FapshiApiClient.TransactionStatusResponse> matches = findMatchingTransactions(order);
            List<FapshiApiClient.TransactionStatusResponse> active = matches.stream()
                    .filter(transaction -> Set.of("CREATED", "PENDING")
                            .contains(transaction.status().toUpperCase(Locale.ROOT)))
                    .toList();
            List<FapshiApiClient.TransactionStatusResponse> successful = matches.stream()
                    .filter(transaction -> "SUCCESSFUL".equalsIgnoreCase(transaction.status()))
                    .toList();
            if (!successful.isEmpty()) {
                applyProviderStatus(order, successful.get(0));
                return OrderResponse.from(order);
            }
            if (active.size() > 1) {
                throw new ResponseStatusException(
                        HttpStatus.CONFLICT, "Multiple active payment attempts need manual reconciliation.");
            }
            if (active.isEmpty() && matches.isEmpty()) {
                failPendingOrder(order, "Pending payment was cancelled before a provider transaction was created.");
                return OrderResponse.from(order);
            }
            if (!active.isEmpty()) {
                transactionId = active.get(0).transId();
            } else if (matches.size() == 1
                    && "FAILED".equalsIgnoreCase(matches.get(0).status())) {
                transactionId = matches.get(0).transId();
            } else if (matches.stream().allMatch(
                    transaction -> "EXPIRED".equalsIgnoreCase(transaction.status()))) {
                failPendingOrder(order, "Fapshi confirmed the payment link expired.");
                return OrderResponse.from(order);
            } else {
                throw new ResponseStatusException(
                        HttpStatus.CONFLICT, "Multiple payment attempts need manual reconciliation.");
            }
        }

        requireKnownPaymentAmount(order);
        expireForRecovery(order, transactionId, false);
        return OrderResponse.from(order);
    }

    @Transactional
    public void process(FapshiWebhookRequest request) {
        if (request.transId() == null || request.transId().isBlank()
                || request.transId().length() > 100 || request.status() == null
                || request.amount() == null || request.externalId() == null || request.externalId().isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid Fapshi webhook payload.");
        }
        String callbackStatus = request.status().toUpperCase(Locale.ROOT);
        if (!ACCEPTED_STATUSES.contains(callbackStatus)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Unsupported Fapshi payment status.");
        }

        Order order = orderRepository.findByFapshiTransactionIdForUpdate(request.transId()).orElse(null);
        if (order != null && order.getPaymentStatus() != PaymentStatus.PENDING) {
            return;
        }

        if (order == null) {
            order = orderRepository.findByOrderReferenceForUpdate(request.externalId()).orElse(null);
        }
        if (order == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "No order matches this Fapshi transaction.");
        }
        if (order.getFapshiTransactionId() != null
                && !order.getFapshiTransactionId().equals(request.transId())) {
            throw new ResponseStatusException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "Fapshi transaction does not match the order.");
        }
        if (!order.getOrderReference().equals(request.externalId())
                || order.getPaymentAmountXaf() == null
                || !order.getPaymentAmountXaf().equals(request.amount())) {
            throw new ResponseStatusException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "Fapshi transaction details do not match the order.");
        }
        if (order.getFapshiTransactionId() == null) {
            order.setFapshiTransactionId(request.transId());
        }
        reconcileFromProvider(order, request.transId());
    }

    @Transactional
    public void reconcileOrder(Long orderId) {
        Order order = orderRepository.findByIdForUpdate(orderId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Order not found."));
        if (order.getPaymentStatus() != PaymentStatus.PENDING) {
            return;
        }
        String transactionId = order.getFapshiTransactionId();
        if (transactionId == null || transactionId.isBlank()) {
            throw new ResponseStatusException(
                    HttpStatus.CONFLICT, "No Fapshi transaction is available for this order.");
        }
        enforceReconciliationInterval(transactionId);
        reconcileFromProvider(order, transactionId);
    }

    private void enforceReconciliationInterval(String transactionId) {
        Instant now = Instant.now();
        AtomicBoolean allowed = new AtomicBoolean();
        lastStatusCheckAt.compute(transactionId, (key, previousCheck) -> {
            if (previousCheck == null || !previousCheck.plus(RECONCILIATION_INTERVAL).isAfter(now)) {
                allowed.set(true);
                return now;
            }
            return previousCheck;
        });
        if (!allowed.get()) {
            throw new ResponseStatusException(
                    HttpStatus.TOO_MANY_REQUESTS, "Please wait before checking this payment again.");
        }
    }

    private void reconcileFromProvider(Order order, String transactionId) {
        FapshiApiClient.TransactionStatusResponse verified;
        try {
            verified = fapshiApiClient.getPaymentStatus(transactionId);
        } catch (RestClientException | IllegalStateException exception) {
            logger.warn("Could not reconcile Fapshi transaction status: {}",
                    exception.getClass().getSimpleName());
            throw new ResponseStatusException(
                    HttpStatus.BAD_GATEWAY, "Fapshi payment status could not be verified.", exception);
        }

        if (!transactionId.equals(verified.transId())) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "Fapshi transaction ID did not match.");
        }
        if (!order.getOrderReference().equals(verified.externalId())
                || order.getPaymentAmountXaf() == null
                || verified.amount() == null
                || !verified.amount().equals(order.getPaymentAmountXaf())) {
            throw new ResponseStatusException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "Fapshi transaction details do not match the order.");
        }
        String status = verified.status().toUpperCase(Locale.ROOT);
        if (!ACCEPTED_STATUSES.contains(status)) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "Fapshi returned an unsupported status.");
        }
        if (!Set.of("SUCCESSFUL", "FAILED", "EXPIRED").contains(status)) {
            return;
        }

        lastStatusCheckAt.remove(transactionId);
        applyProviderStatus(order, verified);
    }

    private List<FapshiApiClient.TransactionStatusResponse> findMatchingTransactions(Order order) {
        List<FapshiApiClient.TransactionStatusResponse> transactions;
        try {
            transactions = fapshiApiClient.getTransactionsByUser("order-" + order.getId());
        } catch (RestClientException | IllegalStateException exception) {
            logger.warn("Could not recover Fapshi transaction for order {}: {}",
                    order.getId(), exception.getClass().getSimpleName());
            throw new ResponseStatusException(
                    HttpStatus.BAD_GATEWAY, "Fapshi transaction recovery could not be verified.", exception);
        }
        List<FapshiApiClient.TransactionStatusResponse> matches = transactions.stream()
                .filter(transaction -> order.getOrderReference().equals(transaction.externalId()))
                .filter(transaction -> transaction.transId() != null && transaction.status() != null)
                .toList();
        for (FapshiApiClient.TransactionStatusResponse transaction : matches) {
            validateProviderTransaction(order, transaction.transId(), transaction);
            if (!ACCEPTED_STATUSES.contains(transaction.status().toUpperCase(Locale.ROOT))) {
                throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "Fapshi returned an unsupported status.");
            }
        }
        if (matches.size() > 1 && matches.stream()
                .anyMatch(transaction -> !"EXPIRED".equalsIgnoreCase(transaction.status()))) {
            throw new ResponseStatusException(
                    HttpStatus.CONFLICT, "Multiple payment attempts need manual reconciliation.");
        }
        return matches;
    }

    private void expireForRecovery(Order order, String transactionId, boolean startReplacement) {
        requireKnownPaymentAmount(order);
        FapshiApiClient.TransactionStatusResponse response;
        try {
            response = fapshiApiClient.expirePayment(transactionId);
        } catch (RestClientResponseException exception) {
            if (exception.getStatusCode().value() != 400) {
                logger.warn("Fapshi could not expire transaction {} (HTTP {})",
                        transactionId, exception.getStatusCode().value());
                throw new ResponseStatusException(
                        HttpStatus.BAD_GATEWAY, "Fapshi could not safely expire the payment link.", exception);
            }
            try {
                response = fapshiApiClient.getPaymentStatus(transactionId);
            } catch (RestClientException | IllegalStateException statusException) {
                throw new ResponseStatusException(
                        HttpStatus.BAD_GATEWAY, "The payment outcome could not be verified.", statusException);
            }
        } catch (RestClientException | IllegalStateException exception) {
            logger.warn("Fapshi could not expire transaction {}: {}",
                    transactionId, exception.getClass().getSimpleName());
            throw new ResponseStatusException(
                    HttpStatus.BAD_GATEWAY, "Fapshi could not safely expire the payment link.", exception);
        }

        validateProviderTransaction(order, transactionId, response);
        order.setFapshiTransactionId(transactionId);
        String status = response.status().toUpperCase(Locale.ROOT);
        if ("SUCCESSFUL".equals(status)) {
            applyProviderStatus(order, response);
        } else if ("EXPIRED".equals(status)) {
            if (startReplacement) {
                startReplacementCheckout(order);
            } else {
                failPendingOrder(order, "Fapshi confirmed the payment link expired.");
            }
        } else {
            throw new ResponseStatusException(
                    HttpStatus.CONFLICT,
                    "Fapshi has not confirmed cancellation yet. The order remains pending.");
        }
    }

    private OrderResponse startReplacementCheckout(Order order) {
        try {
            HostedPaymentService.Checkout checkout = hostedPaymentService.createCheckout(order);
            order.setFapshiTransactionId(checkout.transactionId());
            order.setPaymentAmountXaf(checkout.amountXaf());
            order.setExchangeRateUsdXaf(checkout.exchangeRate());
            order.setPaymentLink(checkout.paymentLink());
            order.setPaymentAuditMessage("A replacement checkout link is ready.");
            auditService.record(order, "PROCESS PAYMENT", AuditExecutionStatus.PENDING,
                    "A replacement Fapshi checkout was created; awaiting payment confirmation.");
            return OrderResponse.from(order, true);
        } catch (HostedPaymentService.PaymentInitiationUncertainException exception) {
            order.setFapshiTransactionId(null);
            order.setPaymentLink(null);
            if (exception.amountXaf() != null) {
                order.setPaymentAmountXaf(exception.amountXaf());
                order.setExchangeRateUsdXaf(exception.exchangeRate());
            }
            order.setPaymentAuditMessage(exception.getMessage());
            auditService.record(order, "PROCESS PAYMENT", AuditExecutionStatus.PENDING, exception.getMessage());
            return OrderResponse.from(order);
        } catch (HostedPaymentService.PaymentSetupException exception) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, exception.getMessage(), exception);
        }
    }

    private void requireKnownPaymentAmount(Order order) {
        if (order.getPaymentAmountXaf() == null) {
            throw new ResponseStatusException(
                    HttpStatus.CONFLICT, "Payment amount is unavailable for safe payment recovery.");
        }
    }

    private void validateProviderTransaction(
            Order order,
            String transactionId,
            FapshiApiClient.TransactionStatusResponse transaction
    ) {
        if (!transactionId.equals(transaction.transId())
                || !order.getOrderReference().equals(transaction.externalId())
                || transaction.amount() == null
                || (order.getPaymentAmountXaf() != null
                && !order.getPaymentAmountXaf().equals(transaction.amount()))) {
            throw new ResponseStatusException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "Fapshi transaction details do not match the order.");
        }
    }

    private void applyProviderStatus(Order order, FapshiApiClient.TransactionStatusResponse transaction) {
        validateProviderTransaction(order, transaction.transId(), transaction);
        String status = transaction.status().toUpperCase(Locale.ROOT);
        if ("SUCCESSFUL".equals(status)) {
            if (order.getPaymentAmountXaf() == null) {
                throw new ResponseStatusException(
                        HttpStatus.CONFLICT, "Payment amount is unavailable for safe payment verification.");
            }
            order.setFapshiTransactionId(transaction.transId());
            order.setPaymentStatus(PaymentStatus.SUCCESS);
            auditService.record(order, "PROCESS PAYMENT", AuditExecutionStatus.SUCCESS,
                    "Fapshi confirmed payment.");
            processor.completeSuccessfulPayment(order);
        } else if ("FAILED".equals(status) || "EXPIRED".equals(status)) {
            order.setFapshiTransactionId(transaction.transId());
            failPendingOrder(order, "EXPIRED".equals(status)
                    ? "Fapshi payment link expired before payment was completed."
                    : "Fapshi reported the payment as FAILED.");
        } else if (!"PENDING".equals(status) && !"CREATED".equals(status)) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "Fapshi returned an unsupported status.");
        }
    }

    private void failPendingOrder(Order order, String message) {
        order.setPaymentStatus(PaymentStatus.FAILED);
        order.setOrderStatus(OrderStatus.FAILED);
        auditService.record(order, "PROCESS PAYMENT", AuditExecutionStatus.FAILED, message);
    }
}
