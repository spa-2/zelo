package com.server.zelo.domain.user.social;

import com.server.zelo.common.exception.BusinessException;
import com.server.zelo.common.exception.ErrorCode;
import com.server.zelo.domain.user.dto.social.SocialTokenResponse;
import com.server.zelo.domain.user.dto.social.GoogleUserInfoResponse;
import com.server.zelo.domain.user.entity.SocialProvider;
import com.server.zelo.domain.user.social.config.GoogleOAuthProperties;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.client.RestClient;

@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name = "zelo.social.mode", havingValue = "real")
public class GoogleSocialLoginClient implements SocialLoginClient {

    private final SocialApiMetrics socialApiMetrics;
    private final RestClient googleSocialRestClient;
    private final GoogleOAuthProperties googleOAuthProperties;
    private final SocialOAuthClientSupport oauthClientSupport;

    @Override
    public SocialProvider getProvider() {
        return SocialProvider.GOOGLE;
    }

    @Override
    public SocialProfile getProfile(String code, String redirectUri, String codeVerifier) {
        MultiValueMap<String, String> params = new LinkedMultiValueMap<>();
        params.add("code", code);
        params.add("client_id", googleOAuthProperties.clientId());
        params.add("client_secret", googleOAuthProperties.clientSecret());
        params.add("redirect_uri", redirectUri);
        params.add("grant_type", "authorization_code");
        if (codeVerifier != null) {
            params.add("code_verifier", codeVerifier);
        }
        // 1. 구글로부터 Access Token 받아오기
        SocialTokenResponse tokenResponse = socialApiMetrics.measure(getProvider(),"TOKEN", () -> oauthClientSupport.fetchToken(
                        googleSocialRestClient, googleOAuthProperties.tokenUri(), params, getProvider().name()));

        // 2. Access Token을 이용해 구글 사용자 정보 가져오기
        GoogleUserInfoResponse userInfoResponse = socialApiMetrics.measure(getProvider(),"USER_INFO", () -> {
                GoogleUserInfoResponse fetchedUserInfo = oauthClientSupport.fetchUserInfo(googleSocialRestClient, googleOAuthProperties.userInfoUri(),
                        tokenResponse.accessToken(), GoogleUserInfoResponse.class, getProvider().name());
                if (fetchedUserInfo == null || fetchedUserInfo.sub() == null || fetchedUserInfo.sub().isBlank()) {
                    throw new BusinessException(ErrorCode.SOCIAL_AUTH_FAILED);
                }
                return fetchedUserInfo;
            }
        );

        // 이메일 검증 여부가 null이면 false를 반환
        return SocialProfile.of(
                getProvider(),
                userInfoResponse.sub(),
                userInfoResponse.email(),
                userInfoResponse.isEmailVerified(),
                userInfoResponse.name());
    }
}
