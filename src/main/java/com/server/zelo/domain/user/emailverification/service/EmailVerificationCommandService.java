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
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.security.SecureRandom;
import java.time.Duration;
import java.util.Base64;
import java.util.Locale;

@Slf4j
@Service
@RequiredArgsConstructor
public class EmailVerificationCommandService {

    private static final int CODE_LENGTH = 6; // 인증 코드 자릿수
    private static final int MAX_IP_COUNT = 20; // 한 ip가 시간당 보낼 수 있는 횟수
    private static final int TICKET_BYTES = 32; // 티켓 난수 크기
    private static final int MAX_SEND_COUNT = 5; // 윈도우 동안 최대 발송 횟수
    private static final int MAX_CODE_FAILURES = 5; // 코드를 틀릴 수 있는 횟수(넘으면 코드 폐기)
    private static final Duration CODE_TTL = Duration.ofMinutes(5); // 코드 유효 시간
    private static final Duration COOLDOWN = Duration.ofSeconds(60); // 같은 이메일 재발송 대기 시간
    private static final Duration SEND_WINDOW = Duration.ofHours(1); // 발송 횟수를 세는 시간
    private static final Duration IP_BLOCK = Duration.ofMinutes(30); // 동일 ip 차단 시간
    private static final Duration SEND_BLOCK = Duration.ofMinutes(10); // 횟수 초과 시 차단 시간
    private static final Duration TICKET_TTL = Duration.ofMinutes(30); // 티켓 유효 시간
    private static final int CODE_BOUND = (int) Math.pow(10, CODE_LENGTH);
    private static final int MAX_PASSWORD_RESET_COUNT = 5; // 한 ip가 윈도우 동안 보낼 수 있는 비밀번호 재설정 요청 횟수
    private static final Duration PASSWORD_RESET_WINDOW = Duration.ofSeconds(60); // 재설정 요청 횟수를 세는 시간
    private static final Duration PASSWORD_RESET_BLOCK = Duration.ofMinutes(5); // 횟수 초과 시 차단 시간
    private static final int MAX_SIGNUP_CHECK_COUNT = 5; // 한 ip가 윈도우 동안 할 수 있는 가입 이메일 중복 확인 횟수
    private static final Duration SIGNUP_CHECK_WINDOW = Duration.ofSeconds(60); // 중복 확인 횟수를 세는 시간
    private static final Duration SIGNUP_CHECK_BLOCK = Duration.ofMinutes(5); // 횟수 초과 시 차단 시간

    private static final String TITLE = "[zelo] 이메일 검증 요청";
    private static final String BODY_FORMAT = "당신의 검증 코드는 %s 입니다. %d분 이내에 입력해 주세요.";

    private final EmailSender emailSender;
    private final SecureRandom secureRandom;
    private final BusinessMetrics businessMetrics;
    private final EmailVerificationRepository emailVerificationRepository;

    public void sendEmail(String email, EmailVerificationPurpose purpose, String remoteAddr) {

        // ip카운트 (1시간동안 같은 IP에서 여러번 메일 요청을 하면 플러딩으로 의심하여 제한)
        // 가장 넓은 범위라서 먼저 검사하고, 차단된 뒤에도 요청마다 세어서 계속 차단 상태를 유지한다
        long ipCount = emailVerificationRepository.increaseIpCount(remoteAddr, MAX_IP_COUNT, SEND_WINDOW, IP_BLOCK);
        if (ipCount > MAX_IP_COUNT) {
            throw new RateLimitExceededException(ErrorCode.TOO_MANY_MAIL_SEND, IP_BLOCK.toSeconds());
        }

        // 쿨다운 (N초 이내 메일을 보낸 이력이 있으면 보내지 않는다. 연타해도 아래 시간당 횟수가 소모되지 않게 먼저 검사)
        if (!emailVerificationRepository.acquireCooldown(email, purpose, COOLDOWN)) {
            throw new RateLimitExceededException(ErrorCode.TOO_MANY_MAIL_SEND, COOLDOWN.toSeconds());
        }

        // 윈도우 동안 몇번 메일을 발송했는지 확인하여 N번을 넘으면 보내지 않는다.
        long count = emailVerificationRepository.increaseSendCount(email, MAX_SEND_COUNT, SEND_WINDOW, SEND_BLOCK);
        if (count > MAX_SEND_COUNT) {
            throw new RateLimitExceededException(ErrorCode.TOO_MANY_MAIL_SEND, SEND_BLOCK.toSeconds());
        }

        String code = generate();
        // 코드를 저장할 때 실패횟수를 지운다.
        emailVerificationRepository.saveCode(email, purpose, code, CODE_TTL);

        // 코드 저장 성공 후 이메일 발송
        try {
            emailSender.send(email, TITLE, BODY_FORMAT.formatted(code, CODE_TTL.toMinutes()));
        } catch ( BusinessException e) {
            // 코드 및 쿨다운 제거
            log.warn("이메일 전송 실패로 코드와 쿨다운 제거, 윈도우 감소, purpose={}", purpose);
            emailVerificationRepository.rollbackSend(email, purpose);
            throw e;
        }

        businessMetrics.count(BusinessMetric.EMAIL_VERIFICATION_SENT, "purpose", purpose.name());
    }

    public ValidateEmailResponse validateEmail(String email, EmailVerificationPurpose purpose, String code) {
        CodeValidationResult result = emailVerificationRepository.validateCode(
                email, purpose, code, MAX_CODE_FAILURES, CODE_TTL);

        return switch (result) {
            // 검증에 성공하면 가입 요청에서 쓸 티켓을 발급
            case SUCCESS -> {
                ValidateEmailResponse response = new ValidateEmailResponse(issueTicket(email, purpose));
                businessMetrics.count(BusinessMetric.EMAIL_VERIFICATION_CONFIRMED, "purpose", purpose.name());
                yield response;
            }
            case EXPIRED -> throw new BusinessException(ErrorCode.EXPIRED_EMAIL_CODE);
            case MISMATCH -> throw new BusinessException(ErrorCode.INVALID_EMAIL_CODE);
            case TOO_MANY_FAILURES -> throw new BusinessException(ErrorCode.TOO_MANY_EMAIL_CODE_FAILURES);
        };
    }

    // 가입 여부를 조회하기 전에 호출해서, 없는 이메일로 하는 요청도 한도에 포함시킨다
    public void validatePasswordResetLimit(String remoteAddr) {
        long count = emailVerificationRepository.increasePasswordResetCount(
                remoteAddr, MAX_PASSWORD_RESET_COUNT, PASSWORD_RESET_WINDOW, PASSWORD_RESET_BLOCK);
        if (count > MAX_PASSWORD_RESET_COUNT) {
            throw new RateLimitExceededException(ErrorCode.TOO_MANY_PASSWORD_RESET_REQUESTS, PASSWORD_RESET_BLOCK.toSeconds());
        }
    }

    // 회원가입 목적도 이미 가입된 이메일이면 예외로 알려 주므로, 조회하기 전에 호출해서 이메일을 하나씩 대입하는 조회를 막는다
    public void validateSignupEmailCheckLimit(String remoteAddr) {
        long count = emailVerificationRepository.increaseSignupCheckCount(
                remoteAddr, MAX_SIGNUP_CHECK_COUNT, SIGNUP_CHECK_WINDOW, SIGNUP_CHECK_BLOCK);
        if (count > MAX_SIGNUP_CHECK_COUNT) {
            throw new RateLimitExceededException(ErrorCode.TOO_MANY_SIGNUP_EMAIL_CHECKS, SIGNUP_CHECK_BLOCK.toSeconds());
        }
    }

    private String issueTicket(String email, EmailVerificationPurpose purpose) {
        // 값을 추측할 수 없는 예측 불가능한 원본 토큰 생성, URL로 전달 가능한 문자열로 변환
        byte[] randomBytes = new byte[TICKET_BYTES];
        secureRandom.nextBytes(randomBytes);
        String ticket = Base64.getUrlEncoder().withoutPadding().encodeToString(randomBytes);

        emailVerificationRepository.saveTicket(ticket, purpose, email, TICKET_TTL);
        return ticket;
    }

    private String generate() {
        return String.format(
                Locale.ROOT,
                "%0" + CODE_LENGTH + "d",
                secureRandom.nextInt(CODE_BOUND)
        );
    }
}
