package com.server.zelo.domain.user.social;

import com.server.zelo.common.exception.BusinessException;
import com.server.zelo.common.exception.ErrorCode;
import com.server.zelo.domain.user.dto.social.SocialTokenResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.util.MultiValueMap;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

@Slf4j
@Component
@ConditionalOnProperty(name = "zelo.social.mode", havingValue = "real")
public class SocialOAuthClientSupport {

    public SocialTokenResponse fetchToken(RestClient socialClient, String tokenUri, MultiValueMap<String,String> params, String providerName) {
        try {
            SocialTokenResponse tokenResponse = socialClient.post()
                    .uri(tokenUri)
                    .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                    .body(params)
                    .retrieve()
                    .body(SocialTokenResponse.class);
            if (tokenResponse == null || tokenResponse.accessToken() == null || tokenResponse.accessToken().isBlank()) {
                throw new BusinessException(ErrorCode.SOCIAL_AUTH_FAILED);
            }
            return tokenResponse;
        }catch (RestClientResponseException e) {
            String responseBody = e.getResponseBodyAsString();

            // 1. 5xx 에러 (소셜 서버 장애)와 4xx 에러 (사용자 인증 실패) 분기, invalid 보다 먼저 확인
            if (e.getStatusCode().is5xxServerError()) {
                log.error("{} 토큰 서버 내부 오류 (5xx), 응답: {}",providerName, responseBody);
                throw new BusinessException(ErrorCode.SOCIAL_PROVIDER_UNAVAILABLE);
            }

            // 2. 잘못된 설정 파일 오류 (invalid_client) 캐치
            if (responseBody.contains("invalid_client")) {
                log.error("🚨 [설정오류] {} client_id 또는 client_secret이 올바르지 않음, 응답: {}",providerName ,responseBody);
                throw new BusinessException(ErrorCode.SOCIAL_AUTH_FAILED);
            }

            log.warn("{} 토큰 교환 실패 (4xx), 상태코드: {}, 응답: {}",providerName, e.getStatusCode(), responseBody);
            throw new BusinessException(ErrorCode.SOCIAL_AUTH_FAILED);
        } catch (RestClientException e) {
            // 응답 본문을 해석하지 못했거나 연결실패, 타임아웃
            log.error("{} 토큰 응답 처리 실패",providerName, e);
            throw new BusinessException(ErrorCode.SOCIAL_PROVIDER_UNAVAILABLE);
        }
    }

    public <T> T fetchUserInfo(RestClient client, String userInfoUri, String accessToken, Class<T> type, String providerName) {
        try {
            return client.get()
                    .uri(userInfoUri)
                    .header("Authorization", "Bearer " + accessToken)
                    .retrieve()
                    .body(type);
        } catch (HttpClientErrorException e) {
            log.error("{} 사용자 정보 조회 실패, 인증 오류, 응답: {}",providerName, e.getResponseBodyAsString());
            throw new BusinessException(ErrorCode.SOCIAL_AUTH_FAILED);
        } catch (RestClientException e) {
            log.error("{} 사용자 정보 서버 오류, 연결 실패 또는 응답 처리 실패",providerName, e);
            throw new BusinessException(ErrorCode.SOCIAL_PROVIDER_UNAVAILABLE);
        }

    }
}
