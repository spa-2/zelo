package com.server.zelo.domain.user.social;

import com.server.zelo.common.exception.BusinessException;
import com.server.zelo.common.exception.ErrorCode;
import com.server.zelo.domain.user.dto.social.KakaoUserInfoResponse;
import com.server.zelo.domain.user.dto.social.SocialTokenResponse;
import com.server.zelo.domain.user.entity.SocialProvider;
import com.server.zelo.domain.user.social.config.KakaoOAuthProperties;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.client.RestClient;

@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name = "zelo.social.mode", havingValue = "real")
public class KakaoSocialLoginClient implements SocialLoginClient {

    private final RestClient kakaoSocialRestClient;
    private final SocialApiMetrics socialApiMetrics;
    private final KakaoOAuthProperties kakaoOAuthProperties;
    private final SocialOAuthClientSupport oauthClientSupport;

    @Override
    public SocialProvider getProvider() {
        return SocialProvider.KAKAO;
    }

    @Override
    public SocialProfile getProfile(String code, String redirectUri, String codeVerifier) {
        MultiValueMap<String, String> params = new LinkedMultiValueMap<>();
        params.add("code", code);
        params.add("client_id", kakaoOAuthProperties.clientId());
        params.add("client_secret", kakaoOAuthProperties.clientSecret());
        params.add("redirect_uri", redirectUri);
        params.add("grant_type", "authorization_code");
        SocialTokenResponse tokenResponse = socialApiMetrics.measure(getProvider(),"TOKEN", () -> oauthClientSupport.fetchToken(
                kakaoSocialRestClient, kakaoOAuthProperties.tokenUri(), params, getProvider().name()));

        KakaoUserInfoResponse userInfoResponse = socialApiMetrics.measure(getProvider(),"USER_INFO", () -> {
                KakaoUserInfoResponse fetchedUserInfo = oauthClientSupport.fetchUserInfo(kakaoSocialRestClient, kakaoOAuthProperties.userInfoUri(),
                        tokenResponse.accessToken() , KakaoUserInfoResponse.class, getProvider().name());
                if (fetchedUserInfo == null || fetchedUserInfo.id() == null || fetchedUserInfo.getProviderId().isBlank()) {
                    throw new BusinessException(ErrorCode.SOCIAL_AUTH_FAILED);
                }
                return fetchedUserInfo;
        });

        return SocialProfile.of(
                getProvider(),
                userInfoResponse.getProviderId(),
                userInfoResponse.getEmail(),
                userInfoResponse.isEmailVerified(),
                userInfoResponse.getNickname());
    }
}
