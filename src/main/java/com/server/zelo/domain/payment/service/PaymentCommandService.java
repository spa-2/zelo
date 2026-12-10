package com.server.zelo.domain.payment.service;

import com.server.zelo.common.exception.BusinessException;
import com.server.zelo.common.exception.ErrorCode;
import com.server.zelo.domain.chat.dto.response.PaymentCardPayload;
import com.server.zelo.domain.chat.service.ChatMessageService;
import com.server.zelo.domain.delivery.service.DeliveryService;
import com.server.zelo.domain.order.entity.Order;
import com.server.zelo.domain.order.entity.OrderStatus;
import com.server.zelo.domain.order.service.OrderCommandService;
import com.server.zelo.domain.order.service.OrderService;
import com.server.zelo.domain.payment.dto.response.RetryPaymentResponse;
import com.server.zelo.domain.payment.entity.Payment;
import com.server.zelo.domain.payment.entity.PaymentMethod;
import com.server.zelo.domain.payment.entity.PaymentStatus;
import com.server.zelo.domain.portone.client.PortOneClient;
import com.server.zelo.domain.portone.dto.response.PortOnePayment;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionOperations;
import com.server.zelo.common.monitoring.BusinessMetric;
import com.server.zelo.common.monitoring.BusinessMetrics;

import java.time.LocalDateTime;
import java.util.Optional;

@Slf4j
@Service
@RequiredArgsConstructor
public class PaymentCommandService {

    private static final String NO_REASON = "NONE";
    private static final String EXPIRED_REASON = "결제 대기 시간 만료";
    private static final String AMOUNT_MISMATCH_REASON = "결제 금액 불일치";
    private static final String CONFIRM_REASON = "결제 결과를 확인하지 못했습니다";
    private static final String CLOSED_ORDER_REASON = "결제 대기 중이 아닌 주문";
    private static final String LATE_PAID_REASON = "실패 처리 후 늦게 승인된 결제";

    private final OrderService orderService;
    private final PortOneClient portOneClient;
    private final PaymentService paymentService;
    private final BusinessMetrics businessMetrics;
    private final DeliveryService deliveryService;
    private final ChatMessageService chatMessageService;
    private final OrderCommandService orderCommandService;
    private final PaymentMethodService paymentMethodService;
    private final TransactionOperations transactionOperations;


    public PaymentStatus confirmPayment(Long userId, String portoneId) {
        Payment payment = paymentService.getPayment(portoneId);
        orderService.validateOwner(payment.getOrderId(), userId);
        return confirmPayment(portoneId);
    }

    // 포트원 호출은 DB 커넥션을 붙잡지 않게 트랜잭션 밖에서 하고, 상태 반영만 트랜잭션으로 묶는다
    public PaymentStatus confirmPayment(String portoneId) {
        Payment payment = transactionOperations.execute(status -> paymentService.startConfirm(portoneId));

        // 이미 결제 처리가 된 상태
        if (payment.isPaid()) {
            return PaymentStatus.PAID;
        }

        // 결제가 실패나 취소인데 확인 요청이 들어오면 pg에 확인을 하여 돈이 지불 되었다면 환불을 진행
        if (payment.isConfirmed()) {
            return refundIfLatePaid(payment);
        }

        PortOnePayment pgPayment = portOneClient.getPayment(portoneId);
        Long orderId = payment.getOrderId();

        if (pgPayment.isPaid()) {
            return applyPaid(payment, pgPayment);
        }

        if (pgPayment.isFailed()) {
            return failPayment(portoneId, orderId, pgPayment.failureReason());
        }

        // 결제창을 닫아도 재결제할 수 있게 주문과 재고 선점은 그대로 둔다
        if (pgPayment.isCancelled()) {
            transactionOperations.executeWithoutResult(status -> paymentService.cancel(portoneId, pgPayment.amount()));
            createPaymentCard(orderId, PaymentStatus.CANCELED, PaymentCardPayload.USER_CANCELED, null, null);
            log.info("결제창 닫음으로 결제 취소 portoneId={} orderId={}", portoneId, orderId);
            countResult(PaymentStatus.CANCELED, PaymentCardPayload.USER_CANCELED);
            return PaymentStatus.CANCELED;
        }

        // 결제창 진행 중 등은 확인 대기로 두고 웹훅이나 스케줄러가 다시 확인한다
        return PaymentStatus.CONFIRM_PENDING;
    }

    // 빌링키로 결제하고 결과는 일반 결제처럼 포트원 재조회로 반영한다
    public PaymentStatus payWithPaymentMethod(Long userId, String portoneId, Long paymentMethodId) {
        Payment payment = paymentService.getPayment(portoneId);
        Long orderId = payment.getOrderId();
        orderService.validateOwner(orderId, userId);
        PaymentMethod paymentMethod = paymentMethodService.getOwnedMethod(paymentMethodId, userId);

        Order order = orderService.getOrderWithItems(orderId);
        if (order.getStatus() != OrderStatus.PAYMENT_PENDING) {
            throw new BusinessException(ErrorCode.INVALID_ORDER_STATUS);
        }

        transactionOperations.executeWithoutResult(status -> paymentService.startBillingPayment(portoneId));
        try {
            portOneClient.payWithBillingKey(portoneId, paymentMethod.getBillingKey(), order.getOrderName(), payment.getAmount());
        } catch (BusinessException e) {
            // 거절 응답만 믿지 않고 포트원 상태로 확인한다. 타임아웃은 결제됐을 수 있어 확인 대기로 둔다
            if (e.getErrorCode() == ErrorCode.PG_REQUEST_REJECTED) {
                return confirmRejectedBilling(portoneId, orderId, (String) e.getData());
            }
            throw e;
        }
        return confirmPayment(portoneId);
    }

    private boolean isPaymentPending(Long orderId) {
        return orderService.getOrderWithItems(orderId).getStatus() == OrderStatus.PAYMENT_PENDING;
    }

    // 주문할 때 저장한 배송지로 배송을 접수한다
    private void createDelivery(Long orderId) {
        Order order = orderService.getOrderWithItems(orderId);
        deliveryService.createDelivery(orderId, order.getShippingAddress());
    }

    private void createPaymentCard(Long orderId, PaymentStatus paymentStatus, String reason,
                                   Long paidAmount, LocalDateTime paidAt) {
        createPaymentCard(orderId, paymentStatus, reason, paidAmount, paidAt, null);
    }

    // paidAmount는 실제로 돈이 나간 경우(결제 완료, 환불)에만 넘긴다
    private void createPaymentCard(Long orderId, PaymentStatus paymentStatus, String reason,
                                   Long paidAmount, LocalDateTime paidAt, String failureReason) {
        try {
            transactionOperations.executeWithoutResult(status -> {
                Order order = orderService.getOrderWithItems(orderId);
                if (order.getChatRoom() == null) {
                    return;
                }
                chatMessageService.createPaymentCardMessage(order.getChatRoom().getId(), order.getUser().getId(),
                        PaymentCardPayload.from(order, paymentStatus, reason, paidAmount, paidAt, failureReason));
            });
        } catch (RuntimeException e) {
            log.warn("결제 결과 카드 저장 실패 orderId={} status={}", orderId, paymentStatus, e);
        }
    }

    // 확인 요청과 웹훅이 모두 오지 않은 결제를 포트원에 다시 확인한다
    public PaymentStatus closeReady(String portoneId) {
        Payment payment = paymentService.getPayment(portoneId);
        // 락 대기 중 이미 처리됐을 수 있다
        if (!payment.isReady()) {
            return payment.getStatus();
        }
        // confirmPayment는 확인 대기로 먼저 바꾸므로 결제됐을 때만 넘긴다
        if (isPaidInPortOne(portoneId)) {
            return confirmPayment(portoneId);
        }
        // 결제창이 열려 있을 수 있어 주문이 닫힌 뒤에만 정리한다
        if (isPaymentPending(payment.getOrderId())) {
            return PaymentStatus.READY;
        }
        transactionOperations.executeWithoutResult(status -> paymentService.fail(portoneId, EXPIRED_REASON));
        return PaymentStatus.FAILED;
    }


    // 확인 대기 결제는 재결제 전에 결제 확인 락을 걸고 다시 조회해야 해서 결제 ID를 먼저 꺼낸다
    public Optional<String> findConfirmPendingPortoneId(Long userId, Long orderId) {
        orderService.validateOwner(orderId, userId);
        return paymentService.findLatestPayment(orderId)
                .filter(Payment::isConfirmPending)
                .map(Payment::getPortoneId);
    }

    // 실패 원인 대신 최신 결제 상태로 재결제할 결제를 정한다
    public RetryPaymentResponse retryPayment(Long userId, Long orderId) {
        return transactionOperations.execute(status -> {
            Order order = orderService.getOrderWithItemsForUpdate(orderId);
            if (!userId.equals(order.getUser().getId())) {
                throw new BusinessException(ErrorCode.ORDER_ACCESS_DENIED);
            }
            Payment latest = paymentService.getLatestPayment(orderId);
            if (latest.isPaid()) {
                return RetryPaymentResponse.from(order, latest);
            }
            if (order.getStatus() != OrderStatus.PAYMENT_PENDING) {
                throw new BusinessException(ErrorCode.INVALID_ORDER_STATUS);
            }
            // 다시 조회해도 결과를 모르면 이미 결제됐을 수 있어 새 결제를 만들지 않는다
            if (latest.isConfirmPending()) {
                throw new BusinessException(ErrorCode.PAYMENT_CONFIRM_PENDING);
            }
            if (order.isPaymentExpired(LocalDateTime.now())) {
                throw new BusinessException(ErrorCode.ORDER_PAYMENT_EXPIRED);
            }
            if (latest.isReady()) {
                return RetryPaymentResponse.from(order, latest);
            }
            return RetryPaymentResponse.from(order, paymentService.createPayment(orderId, order.getTotalAmount()));
        });
    }

    // 끝난 결제가 늦게 승인되면 재결제와 겹쳐 두 번 결제될 수 있어 돌려준다
    private PaymentStatus refundIfLatePaid(Payment payment) {
        String portoneId = payment.getPortoneId();
        PortOnePayment pgPayment = portOneClient.getPayment(portoneId);
        if (!pgPayment.isPaid()) {
            return payment.getStatus();
        }
        log.warn("실패 처리 후 늦게 승인된 결제 환불 portoneId={} orderId={}", portoneId, payment.getOrderId());
        portOneClient.cancelPayment(portoneId, LATE_PAID_REASON);
        transactionOperations.executeWithoutResult(status -> paymentService.cancelLatePaid(portoneId, pgPayment.amount()));
        createPaymentCard(payment.getOrderId(), PaymentStatus.CANCELED, PaymentCardPayload.LATE_PAID, pgPayment.amount(), null);
        countResult(PaymentStatus.CANCELED, PaymentCardPayload.LATE_PAID);
        return PaymentStatus.CANCELED;
    }

    // 돈이 나간 결제는 반영할 수 없는 경우(주문 닫힘, 금액 불일치)를 먼저 걸러 환불하고 마지막에 승인한다
    private PaymentStatus applyPaid(Payment payment, PortOnePayment pgPayment) {
        String portoneId = payment.getPortoneId();
        Long orderId = payment.getOrderId();

        if (!isPaymentPending(orderId)) {
            // 주문이 먼저 닫혀 반영할 수 없으니 돈을 돌려주고 결제만 취소로 맞춘다
            log.warn("닫힌 주문의 결제를 환불 portoneId={} orderId={}", portoneId, orderId);
            portOneClient.cancelPayment(portoneId, CLOSED_ORDER_REASON);
            transactionOperations.executeWithoutResult(
                    status -> paymentService.cancel(portoneId, pgPayment.amount()));
            createPaymentCard(orderId, PaymentStatus.CANCELED, PaymentCardPayload.ORDER_CLOSED, pgPayment.amount(), null);
            countResult(PaymentStatus.CANCELED, PaymentCardPayload.ORDER_CLOSED);
            return PaymentStatus.CANCELED;
        }

        if (!payment.isAmountMatched(pgPayment.amount())) {
            // 돈이 이미 빠져나갔으므로 실패 처리 전에 환불부터 요청한다
            log.error("결제 금액 불일치로 환불 portoneId={} orderId={} expected={} actual={}",
                    portoneId, orderId, payment.getAmount(), pgPayment.amount());
            portOneClient.cancelPayment(portoneId, AMOUNT_MISMATCH_REASON);
            transactionOperations.executeWithoutResult(status -> {
                paymentService.cancel(portoneId, pgPayment.amount());
                orderCommandService.cancel(orderId);
            });
            createPaymentCard(orderId, PaymentStatus.CANCELED, PaymentCardPayload.AMOUNT_MISMATCH, pgPayment.amount(), null);
            countResult(PaymentStatus.CANCELED, PaymentCardPayload.AMOUNT_MISMATCH);
            return PaymentStatus.CANCELED;
        }

        transactionOperations.executeWithoutResult(status -> {
            paymentService.complete(portoneId, pgPayment.amount(), pgPayment.paidAt(), pgPayment.methodName());
            orderCommandService.completePayment(orderId);
            createDelivery(orderId);
        });
        createPaymentCard(orderId, PaymentStatus.PAID, null, pgPayment.amount(), pgPayment.paidAt());
        log.info("결제 승인 portoneId={} orderId={} amount={}", portoneId, orderId, pgPayment.amount());
        countResult(PaymentStatus.PAID, NO_REASON);
        return PaymentStatus.PAID;
    }

    private PaymentStatus failPayment(String portoneId, Long orderId, String failureReason) {
        transactionOperations.executeWithoutResult(status -> paymentService.fail(portoneId, failureReason));
        createPaymentCard(orderId, PaymentStatus.FAILED, null, null, null, failureReason);
        log.info("결제 실패 portoneId={} orderId={}", portoneId, orderId);
        countResult(PaymentStatus.FAILED, NO_REASON);
        return PaymentStatus.FAILED;
    }

    public PaymentStatus closeConfirmPending(String portoneId) {
        try {
            PaymentStatus status = confirmPayment(portoneId);
            if (status != PaymentStatus.CONFIRM_PENDING) {
                return status;
            }
        } catch (BusinessException e) {
            if (e.getErrorCode() != ErrorCode.PAYMENT_NOT_FOUND) {
                throw e;
            }
        }
        log.warn("확인 대기가 오래된 결제를 실패 처리 portoneId={}", portoneId);
        return failPayment(portoneId, paymentService.getPayment(portoneId).getOrderId(), CONFIRM_REASON);
    }

    private boolean isPaidInPortOne(String portoneId) {
        try {
            return portOneClient.getPayment(portoneId).isPaid();
        } catch (BusinessException e) {
            // 결제창을 열지 않은 결제는 포트원에 기록이 없다
            if (e.getErrorCode() == ErrorCode.PAYMENT_NOT_FOUND) {
                return false;
            }
            throw e;
        }
    }

    // 재조회가 끊기면 결과를 모르는 상태라 확인 대기로 두고 정합성 대사가 정리한다
    private PaymentStatus confirmRejectedBilling(String portoneId, Long orderId, String rejectReason) {
        try {
            return confirmPayment(portoneId);
        } catch (BusinessException e) {
            if (e.getErrorCode() == ErrorCode.PAYMENT_NOT_FOUND) {
                return failPayment(portoneId, orderId, rejectReason);
            }
            if (e.getErrorCode() == ErrorCode.PG_TIMEOUT || e.getErrorCode() == ErrorCode.PG_REQUEST_FAILED) {
                return PaymentStatus.CONFIRM_PENDING;
            }
            throw e;
        }
    }

    // 태그 키를 status와 reason으로 고정해야 대시보드에서 한 지표로 묶인다
    private void countResult(PaymentStatus status, String reason) {
        businessMetrics.count(BusinessMetric.PAYMENT_RESULT, "status", status.name(), "reason", reason);
    }
}