package com.server.zelo.domain.portone.client.mock;

import com.server.zelo.common.exception.BusinessException;
import com.server.zelo.common.exception.ErrorCode;
import com.server.zelo.domain.payment.entity.PaymentMethodType;
import com.server.zelo.domain.portone.client.PortOneClient;
import com.server.zelo.domain.portone.dto.response.PortOneBillingKey;
import com.server.zelo.domain.portone.dto.response.PortOnePayment;
import com.server.zelo.domain.payment.entity.Payment;
import com.server.zelo.domain.payment.repository.PaymentRepository;
import com.server.zelo.domain.portone.entity.PortOneCancellationStatus;
import com.server.zelo.domain.portone.entity.PortOnePaymentStatus;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import java.time.Duration;
import java.time.LocalDateTime;

@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name = "zelo.portone.mode", havingValue = "fake")
public class FakePortOneClient implements PortOneClient {

    private final PaymentRepository paymentRepository;

    // 부하 테스트용 포트원 응답 지연. 기본 0이라 로컬 개발에는 영향이 없다
    // 조회는 포트원만, 빌링키 결제는 PG사 승인까지 거쳐서 실측 시간이 크게 달라 따로 둔다 (load-test/payment/README.md)
    @Value("${zelo.portone.fake-delay:0ms}")
    private Duration fakeDelay = Duration.ZERO;

    @Value("${zelo.portone.fake-billing-delay:0ms}")
    private Duration fakeBillingDelay = Duration.ZERO;

    @Value("${zelo.portone.fake-cancel-delay:0ms}")
    private Duration fakeCancelDelay = Duration.ZERO;

    @PostConstruct
    void warn() {
        log.warn("FakePortOneClient 활성화, 운영 환경이라면 절대 사용 금지");
    }

    @Override
    public PortOnePayment getPayment(String portoneId) {
        delay(fakeDelay);
        Payment payment = paymentRepository.findByPortoneId(portoneId)
                .orElseThrow(() -> new BusinessException(ErrorCode.PAYMENT_NOT_FOUND));
        return PortOnePayment.of(portoneId, PortOnePaymentStatus.PAID, payment.getAmount(), LocalDateTime.now(), "TEST_CARD");
    }

    @Override
    public void cancelPayment(String portoneId, String reason) {
        delay(fakeCancelDelay);
        log.info("[FAKE] 포트원 결제 취소 portoneId={}, reason={}", portoneId, reason);
    }

    @Override
    public PortOneCancellationStatus cancelPaymentWithAmount(String portoneId, String cancelKey, Long amount,
                                                             Long currentCancellableAmount, String reason) {
        delay(fakeCancelDelay);
        log.info("[FAKE] 포트원 결제 금액 지정 취소 portoneId={}, cancelKey={}, amount={}, cancellable={}, reason={}",
                portoneId, cancelKey, amount, currentCancellableAmount, reason);
        return PortOneCancellationStatus.SUCCEEDED;
    }

    // 가짜 모드는 결제창이 없어 빌링키 끝의 사용자 ID를 발급 고객으로 본다 (예: fake-billing-key-1)
    @Override
    public PortOneBillingKey getBillingKey(String billingKey) {
        delay(fakeDelay);
        String customerId = billingKey.substring(billingKey.lastIndexOf('-') + 1);
        return PortOneBillingKey.of(billingKey, PaymentMethodType.CARD, "테스트카드 1234", customerId);
    }

    @Override
    public void deleteBillingKey(String billingKey) {
        delay(fakeDelay);
        log.info("[FAKE] 포트원 빌링키 삭제");
    }

    @Override
    public void payWithBillingKey(String portoneId, String billingKey, String orderName, Long amount) {
        delay(fakeBillingDelay);
        log.info("[FAKE] 포트원 빌링키 결제 portoneId={}, amount={}", portoneId, amount);
    }

    private void delay(Duration duration) {
        if (duration.isZero()) {
            return;
        }
        try {
            Thread.sleep(duration);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
