package com.server.zelo.domain.user.emailverification.service;

import com.server.zelo.common.exception.BusinessException;
import com.server.zelo.common.exception.ErrorCode;
import com.server.zelo.common.exception.RateLimitExceededException;
import com.server.zelo.common.mail.EmailSender;
import com.server.zelo.common.monitoring.BusinessMetric;
import com.server.zelo.common.monitoring.BusinessMetrics;
import com.server.zelo.domain.user.emailverification.dto.CodeValidationResult;
import com.server.zelo.domain.user.emailverification.dto.ValidateEmailResponse;
import com.server.zelo.domain.user.emailverification.entity.EmailVerificationPurpose;
import com.server.zelo.domain.user.emailverification.repository.EmailVerificationRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.security.SecureRandom;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.then;
import static org.mockito.BDDMockito.willThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;

@ExtendWith(MockitoExtension.class)
class EmailVerificationCommandServiceTest {

    private static final String IP = "203.0.113.7";
    private static final String EMAIL = "jieun@example.com";
    private static final Duration COOLDOWN = Duration.ofSeconds(60);
    private static final Duration CODE_TTL = Duration.ofMinutes(5);
    private static final EmailVerificationPurpose PURPOSE = EmailVerificationPurpose.SIGNUP;

    @Mock
    private EmailSender emailSender;

    @Mock
    private SecureRandom secureRandom;

    @Mock
    private BusinessMetrics businessMetrics;

    @Mock
    private EmailVerificationRepository emailVerificationRepository;

    @InjectMocks
    private EmailVerificationCommandService emailVerificationCommandService;

    @Test
    void 정상_요청이면_코드를_저장한_뒤_메일을_발송한다() {
        // given
        givenIpCount(1);
        givenCooldownAcquired();
        givenSendCount(1);
        given(secureRandom.nextInt(1_000_000)).willReturn(123456);

        // when
        emailVerificationCommandService.sendEmail(EMAIL, PURPOSE, IP);

        // then 코드가 저장된 뒤에 메일이 나가야 함(저장에 실패했는데 메일만 나가면 안 됨)
        InOrder inOrder = inOrder(emailVerificationRepository, emailSender);
        inOrder.verify(emailVerificationRepository).saveCode(EMAIL, PURPOSE, "123456", CODE_TTL);
        inOrder.verify(emailSender).send(anyString(), anyString(), anyString());
        then(businessMetrics).should().count(BusinessMetric.EMAIL_VERIFICATION_SENT, "purpose", "SIGNUP");
    }

    @Test
    void 메일_발송에_실패하면_코드와_쿨다운을_지우고_예외를_그대로_던진다() {
        // given
        givenIpCount(1);
        givenCooldownAcquired();
        givenSendCount(1);
        given(secureRandom.nextInt(1_000_000)).willReturn(123456);
        willThrow(new BusinessException(ErrorCode.EMAIL_SEND_FAILED))
                .given(emailSender).send(anyString(), anyString(), anyString());

        // when & then 사용자가 쿨다운을 기다리지 않고 바로 다시 요청할 수 있어야 함
        assertThatThrownBy(() -> emailVerificationCommandService.sendEmail(EMAIL, PURPOSE, IP))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).getErrorCode())
                .isEqualTo(ErrorCode.EMAIL_SEND_FAILED);
        then(emailVerificationRepository).should().rollbackSend(EMAIL, PURPOSE);
        // 보내지 못한 메일을 발송 성공으로 세면 안 됨
        then(businessMetrics).shouldHaveNoInteractions();
    }

    @Test
    void 메일_발송에_성공하면_코드와_쿨다운을_지우지_않는다() {
        // given
        givenIpCount(1);
        givenCooldownAcquired();
        givenSendCount(1);
        given(secureRandom.nextInt(1_000_000)).willReturn(123456);

        // when
        emailVerificationCommandService.sendEmail(EMAIL, PURPOSE, IP);

        // then
        then(emailVerificationRepository).should(never()).rollbackSend(anyString(), any());
    }

    @Test
    void 인증_코드는_6자리로_앞을_0으로_채우고_메일_본문에_포함된다() {
        // given
        givenIpCount(1);
        givenCooldownAcquired();
        givenSendCount(1);
        given(secureRandom.nextInt(1_000_000)).willReturn(42);

        // when
        emailVerificationCommandService.sendEmail(EMAIL, PURPOSE, IP);

        // then
        ArgumentCaptor<String> body = ArgumentCaptor.forClass(String.class);
        then(emailSender).should().send(org.mockito.ArgumentMatchers.eq(EMAIL), anyString(), body.capture());
        then(emailVerificationRepository).should().saveCode(EMAIL, PURPOSE, "000042", CODE_TTL);
        assertThat(body.getValue()).contains("000042").contains("5분");
    }

    @Test
    void 쿨다운_중이면_횟수_증가_코드_저장_발송을_모두_하지_않는다() {
        // given
        givenIpCount(1);
        given(emailVerificationRepository.acquireCooldown(EMAIL, PURPOSE, COOLDOWN)).willReturn(false);

        // when & then
        assertThatThrownBy(() -> emailVerificationCommandService.sendEmail(EMAIL, PURPOSE, IP))
                .isInstanceOf(RateLimitExceededException.class)
                .extracting(e -> ((RateLimitExceededException) e).getRetryAfterSeconds())
                .isEqualTo(60L);

        then(emailVerificationRepository).should(never()).increaseSendCount(anyString(), anyInt(), any(), any());
        then(emailVerificationRepository).should(never()).saveCode(anyString(), any(), anyString(), any());
        then(emailSender).shouldHaveNoInteractions();
    }

    @ParameterizedTest
    @ValueSource(longs = {1, 10, 20})
    void IP_요청_횟수가_20회_이하이면_통과한다(long ipCount) {
        // given
        givenIpCount(ipCount);
        givenCooldownAcquired();
        givenSendCount(1);
        given(secureRandom.nextInt(1_000_000)).willReturn(1);

        // when & then
        assertThatCode(() -> emailVerificationCommandService.sendEmail(EMAIL, PURPOSE, IP))
                .doesNotThrowAnyException();
    }

    @Test
    void IP_요청_횟수가_20회를_넘으면_쿨다운_횟수_저장_발송을_모두_하지_않는다() {
        // given
        givenIpCount(21);

        // when & then
        assertThatThrownBy(() -> emailVerificationCommandService.sendEmail(EMAIL, PURPOSE, IP))
                .isInstanceOf(RateLimitExceededException.class)
                .extracting(e -> ((RateLimitExceededException) e).getRetryAfterSeconds())
                .isEqualTo(1800L); // ip 차단 시간(30분)

        then(emailVerificationRepository).should(never()).acquireCooldown(anyString(), any(), any());
        then(emailVerificationRepository).should(never()).increaseSendCount(anyString(), anyInt(), any(), any());
        then(emailVerificationRepository).should(never()).saveCode(anyString(), any(), anyString(), any());
        then(emailSender).shouldHaveNoInteractions();
    }

    @ParameterizedTest
    @ValueSource(longs = {1, 2, 3, 4, 5})
    void 발송_횟수가_5회_이하이면_통과한다(long count) {
        // given
        givenIpCount(1);
        givenCooldownAcquired();
        givenSendCount(count);
        given(secureRandom.nextInt(1_000_000)).willReturn(1);

        // when & then
        assertThatCode(() -> emailVerificationCommandService.sendEmail(EMAIL, PURPOSE, IP))
                .doesNotThrowAnyException();
    }

    @Test
    void 발송_횟수가_5회를_넘으면_코드_저장과_발송을_하지_않는다() {
        // given
        givenIpCount(1);
        givenCooldownAcquired();
        givenSendCount(6);

        // when & then
        assertThatThrownBy(() -> emailVerificationCommandService.sendEmail(EMAIL, PURPOSE, IP))
                .isInstanceOf(RateLimitExceededException.class)
                .extracting(e -> ((RateLimitExceededException) e).getRetryAfterSeconds())
                .isEqualTo(600L); // 차단 시간(10분)

        then(emailVerificationRepository).should(never()).saveCode(anyString(), any(), anyString(), any());
        then(emailSender).shouldHaveNoInteractions();
    }

    @Test
    void 코드가_일치하면_티켓을_발급하고_30분간_저장한다() {
        // given
        given(emailVerificationRepository.validateCode(EMAIL, PURPOSE, "123456", 5, CODE_TTL))
                .willReturn(CodeValidationResult.SUCCESS);

        // when
        ValidateEmailResponse response = emailVerificationCommandService.validateEmail(EMAIL, PURPOSE, "123456");

        // then SecureRandom이 mock이라 난수는 전부 0이고, 32바이트의 URL-safe Base64는 'A' 43자
        assertThat(response.emailVerificationTicket()).isEqualTo("A".repeat(43));
        then(emailVerificationRepository).should()
                .saveTicket(response.emailVerificationTicket(), PURPOSE, EMAIL, Duration.ofMinutes(30));
        then(businessMetrics).should().count(BusinessMetric.EMAIL_VERIFICATION_CONFIRMED, "purpose", "SIGNUP");
    }

    @ParameterizedTest
    @CsvSource({
            "EXPIRED, EXPIRED_EMAIL_CODE",
            "MISMATCH, INVALID_EMAIL_CODE",
            "TOO_MANY_FAILURES, TOO_MANY_EMAIL_CODE_FAILURES"
    })
    void 코드가_실패하면_결과에_맞는_예외가_발생하고_티켓은_발급되지_않는다(CodeValidationResult result, ErrorCode expected) {
        // given
        given(emailVerificationRepository.validateCode(EMAIL, PURPOSE, "123456", 5, CODE_TTL)).willReturn(result);

        // when & then
        assertThatThrownBy(() -> emailVerificationCommandService.validateEmail(EMAIL, PURPOSE, "123456"))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).getErrorCode())
                .isEqualTo(expected);

        then(emailVerificationRepository).should(never()).saveTicket(anyString(), any(), anyString(), any());
        then(businessMetrics).shouldHaveNoInteractions();
    }

    @ParameterizedTest
    @ValueSource(longs = {1, 3, 5})
    void 비밀번호_재설정_요청이_5회_이하이면_통과한다(long count) {
        // given
        given(emailVerificationRepository.increasePasswordResetCount(
                IP, 5, Duration.ofSeconds(60), Duration.ofMinutes(5))).willReturn(count);

        // when & then
        assertThatCode(() -> emailVerificationCommandService.validatePasswordResetLimit(IP))
                .doesNotThrowAnyException();
    }

    @Test
    void 비밀번호_재설정_요청이_5회를_넘으면_차단_시간과_함께_예외가_발생한다() {
        // given
        given(emailVerificationRepository.increasePasswordResetCount(
                IP, 5, Duration.ofSeconds(60), Duration.ofMinutes(5))).willReturn(6L);

        // when & then
        assertThatThrownBy(() -> emailVerificationCommandService.validatePasswordResetLimit(IP))
                .isInstanceOfSatisfying(RateLimitExceededException.class, exception -> {
                    assertThat(exception.getErrorCode()).isEqualTo(ErrorCode.TOO_MANY_PASSWORD_RESET_REQUESTS);
                    assertThat(exception.getRetryAfterSeconds()).isEqualTo(300L); // 차단 시간(5분)
                });
    }

    @ParameterizedTest
    @ValueSource(longs = {1, 3, 5})
    void 가입_이메일_중복_확인이_5회_이하이면_통과한다(long count) {
        // given
        given(emailVerificationRepository.increaseSignupCheckCount(
                IP, 5, Duration.ofSeconds(60), Duration.ofMinutes(5))).willReturn(count);

        // when & then
        assertThatCode(() -> emailVerificationCommandService.validateSignupEmailCheckLimit(IP))
                .doesNotThrowAnyException();
    }

    @Test
    void 가입_이메일_중복_확인이_5회를_넘으면_차단_시간과_함께_예외가_발생한다() {
        // given
        given(emailVerificationRepository.increaseSignupCheckCount(
                IP, 5, Duration.ofSeconds(60), Duration.ofMinutes(5))).willReturn(6L);

        // when & then
        assertThatThrownBy(() -> emailVerificationCommandService.validateSignupEmailCheckLimit(IP))
                .isInstanceOfSatisfying(RateLimitExceededException.class, exception -> {
                    assertThat(exception.getErrorCode()).isEqualTo(ErrorCode.TOO_MANY_SIGNUP_EMAIL_CHECKS);
                    assertThat(exception.getRetryAfterSeconds()).isEqualTo(300L);
                });
    }

    private void givenIpCount(long count) {
        given(emailVerificationRepository.increaseIpCount(
                IP, 20, Duration.ofHours(1), Duration.ofMinutes(30))).willReturn(count);
    }

    private void givenCooldownAcquired() {
        given(emailVerificationRepository.acquireCooldown(EMAIL, PURPOSE, COOLDOWN)).willReturn(true);
    }

    private void givenSendCount(long count) {
        given(emailVerificationRepository.increaseSendCount(
                EMAIL, 5, Duration.ofHours(1), Duration.ofMinutes(10))).willReturn(count);
    }

    private static int anyInt() {
        return org.mockito.ArgumentMatchers.anyInt();
    }
}
