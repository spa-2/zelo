package com.server.zelo.ai.gateway;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.server.zelo.ai.plan.MenuPlan;
import com.server.zelo.ai.prompt.MenuPlanPrompt;
import com.server.zelo.common.exception.BusinessException;
import com.server.zelo.common.exception.ErrorCode;
import com.server.zelo.domain.chat.entity.ChatMessage;
import com.server.zelo.domain.chat.entity.ChatSender;
import com.server.zelo.domain.product.entity.BaseUnit;
import com.server.zelo.domain.product.entity.Keyword;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

// 실제 OpenAI 클라이언트(우리 코드)는 그대로 두고, 요청이 가는 OpenAI 서버만 이 테스트 안의 가짜 서버로 바꿔서 확인한다.
// 그래서 진짜 OpenAI에는 요청이 나가지 않고 비용도 들지 않는다.
// 확인하는 것: 우리가 보내는 요청 모양 / 응답을 MenuPlan으로 바꾸는 과정 / 잘못된 응답일 때 한 번 더 묻는 재시도
// 흐름: 테스트 -> llmGateway(진짜) -> OpenAI 클라이언트(진짜) -> 127.0.0.1 가짜 서버(handle) -> 미리 정한 응답
// @ActiveProfiles("test")를 붙이지 않는 이유: test 프로필은 OpenAI 클라이언트를 만들지 않는데 이 테스트는 그게 필요하다
@SpringBootTest
class MenuPlanHttpTest {

    // 테스트에서 쓰는 재료만 담은 재료 목록 (실제로는 재료 테이블에서 읽는다)
    private static final Map<String, BaseUnit> INGREDIENT_UNITS = Map.of(
            "김치", BaseUnit.G, "밥", BaseUnit.G, "계란", BaseUnit.EA, "대파", BaseUnit.G);
    // 가짜 서버가 OpenAI 대신 돌려줄 LLM의 답(MenuPlan 모양의 JSON)
    // 정상: MenuPlan.validate를 통과한다. 장보기 요청이고, 메뉴 이름이 있고, 인원이 1~20명이고, 재료가 1~20개이고,
    //       재료 이름·단위가 INGREDIENT_UNITS와 맞다 (김치·밥은 G 단위)
    private static final String VALID_PLAN = """
            {"intent":"SHOPPING_REQUEST","menuName":"김치볶음밥","servings":4,"budget":30000,
             "ingredients":[{"name":"김치","amount":400,"unit":"G"},{"name":"밥","amount":800,"unit":"G"}],
             "conditions":["NOT_SPICY"],"unmatchedConditions":[]}""";
    // 비정상: 장보기 요청(SHOPPING_REQUEST)인데 재료가 비어 있어 검증에 실패한다 (MenuPlan.findInvalidField의 ingredients 규칙).
    // LLM은 JSON 모양만 맞고 내용은 틀린 답을 할 수 있어서, 우리 쪽에서 한 번 더 걸러야 한다
    private static final String INVALID_PLAN = """
            {"intent":"SHOPPING_REQUEST","menuName":"김치볶음밥","servings":4,"budget":0,
             "ingredients":[],"conditions":[],"unmatchedConditions":[]}""";
    // 비정상: JSON이 아니라 일반 문장이라 MenuPlan으로 바꾸는 단계에서 실패한다
    private static final String NOT_JSON = "죄송해요, 다시 말씀해 주세요.";

    // 테스트 안에서 띄우는 가짜 OpenAI 서버 (JDK 내장 HttpServer)
    private static HttpServer fakeOpenAi;
    // 요청 순서대로 돌려줄 응답 내용. 마지막 것은 이후 요청에도 계속 쓴다
    private static volatile List<String> contents = List.of(VALID_PLAN);
    // 가짜 서버가 받은 요청 본문을 쌓아 둔다. 우리가 OpenAI에 무엇을 보냈는지, 몇 번 보냈는지 확인하는 데 쓴다
    private static final List<String> requestBodies = new CopyOnWriteArrayList<>();

    @Autowired
    private LlmGateway llmGateway;

    @Autowired
    private MenuPlanPrompt menuPlanPrompt;

    @Autowired
    private CircuitBreaker llmCircuitBreaker;

    // 스프링 컨텍스트가 만들어지기 전에 설정값을 넣는다.
    // base-url이 람다인 이유: 가짜 서버의 포트는 @BeforeAll에서 서버를 띄워야 알 수 있어서, 값이 필요할 때 읽게 미룬다
    @DynamicPropertySource
    static void openAiProperties(DynamicPropertyRegistry registry) {
        // real이어야 진짜 OpenAI 클라이언트를 쓰는 게이트웨이가 만들어진다 (fake면 정해진 답을 돌려주는 가짜 게이트웨이)
        registry.add("zelo.llm.mode", () -> "real");
        registry.add("zelo.llm.timeout", () -> "2s");
        registry.add("zelo.llm.retry.wait-duration", () -> "10ms");
        // 가짜 서버는 키를 검사하지 않지만, 클라이언트가 만들어지려면 값이 있어야 한다
        registry.add("spring.ai.openai.api-key", () -> "sk-test");
        registry.add("spring.ai.openai.base-url", () -> "http://127.0.0.1:" + fakeOpenAi.getAddress().getPort());
    }

    // 이 클래스의 테스트를 시작하기 전에 한 번: 가짜 서버를 띄운다
    @BeforeAll
    static void startFakeOpenAi() throws IOException {
        // 포트 0: 비어 있는 포트를 운영체제가 알아서 골라 준다(다른 프로그램과 포트가 겹치지 않게), 두 번째 0은 대기열 크기 기본값이다
        fakeOpenAi = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        // "/" 아래 모든 경로로 온 요청을 handle이 처리한다. 가짜 응답을 미리 등록해 두는 게 아니라, 요청이 올 때마다 handle이 실행된다
        fakeOpenAi.createContext("/", MenuPlanHttpTest::handle);
        fakeOpenAi.setExecutor(Executors.newCachedThreadPool());
        fakeOpenAi.start();
    }

    // 테스트 하나가 시작될 때마다: 앞 테스트의 흔적을 지운다
    @BeforeEach
    void reset() {
        contents = List.of(VALID_PLAN);
        requestBodies.clear();
        // 앞 테스트에서 실패가 쌓여 서킷 브레이커가 열리면 다음 테스트의 요청이 막혀서, 매번 닫힌 상태로 되돌린다
        llmCircuitBreaker.reset();
    }

    // 이 클래스의 테스트가 모두 끝난 뒤 한 번: 가짜 서버를 멈춘다
    @AfterAll
    static void stopFakeOpenAi() {
        // 0: 진행 중인 요청을 기다리지 않고 바로 멈춘다
        fakeOpenAi.stop(0);
    }

    @Test
    void 메뉴_계획_요청은_JSON_스키마를_엄격_모드로_보내고_프롬프트_파일을_system으로_보낸다() {
        // when
        planMenu("초등학생 둘이랑 넷이 김치볶음밥");

        // then: 가짜 서버가 받은 요청 본문(JSON 글자)에 들어 있어야 할 것들을 확인한다
        // singleElement: 요청이 정확히 한 번 갔고, 그 한 건을 body로 꺼낸다
        assertThat(requestBodies).singleElement().satisfies(body -> {
            // OpenAI에 "이 JSON 스키마대로만 답해라"를 엄격 모드로 요청했는지
            assertThat(body).contains("\"response_format\"").contains("\"json_schema\"").contains("\"strict\":true");
            // 조건 키워드(NOT_SPICY 등)가 전부 스키마에 들어 있는지. 스키마에 있어야 OpenAI가 목록 밖의 값을 만들지 못한다.
            // Keyword.values()는 enum의 모든 값이고, for문은 그 값을 하나씩 꺼내 본문에 있는지 반복 확인한다
            for (Keyword keyword : Keyword.values()) {
                assertThat(body).contains("\"" + keyword + "\"");
            }
            // "재료 목록"은 프롬프트 파일(prompts/menu-plan.md)에 있는 제목이다. system 프롬프트가 실제로 실렸다는 표시이고, 뒤의 문장은 사용자가 한 말이 그대로 실렸는지 본다
            assertThat(body).contains("재료 목록").contains("초등학생 둘이랑 넷이 김치볶음밥");
        });
    }

    @Test
    void 응답을_MenuPlan으로_바꿔_돌려준다() {
        // when
        LlmResult<MenuPlan> result = planMenu("김치볶음밥 3만 원");

        // then
        assertThat(result.content().menuName()).isEqualTo("김치볶음밥");
        assertThat(result.content().budget()).isEqualTo(30_000L);
        assertThat(result.content().conditions()).containsExactly(Keyword.NOT_SPICY);
        assertThat(result.model()).isEqualTo("gpt-5-mini");
        assertThat(result.promptTokens()).isEqualTo(50);
    }

    @Test
    void JSON이_아닌_답이_계속되면_한_번_더_묻고_AI_INVALID_RESPONSE로_실패한다() {
        // given
        contents = List.of(NOT_JSON);

        // when & then
        assertInvalidResponse();
        assertThat(requestBodies).hasSize(2);
    }

    @Test
    void 검증에_실패하는_메모가_계속되면_한_번_더_묻고_AI_INVALID_RESPONSE로_실패한다() {
        // given
        contents = List.of(INVALID_PLAN);

        // when & then
        assertInvalidResponse();
        assertThat(requestBodies).hasSize(2);
    }

    @Test
    void 처음_답이_JSON이_아니어도_다시_물어서_맞게_답하면_돌려준다() {
        // given
        contents = List.of(NOT_JSON, VALID_PLAN);

        // when
        LlmResult<MenuPlan> result = planMenu("김치볶음밥");

        // then
        assertThat(result.content().menuName()).isEqualTo("김치볶음밥");
        assertThat(requestBodies).hasSize(2);
    }

    @Test
    void 현재_견적_메뉴와_대화_기록을_이번_말_앞에_순서대로_보낸다() {
        // given: 프롬프트 파일의 예시 문장과 겹치지 않는 말을 써야 위치로 순서를 확인할 수 있다
        List<ChatMessage> history = List.of(
                ChatMessage.of(1L, ChatSender.USER, "아이 둘이랑 셋이 먹을 불고기 재료"),
                ChatMessage.of(1L, ChatSender.ASSISTANT, "불고기 3인분 재료를 준비했어요."));

        // when
        llmGateway.planMenu(menuPlanPrompt.systemPrompt(INGREDIENT_UNITS, "불고기"), history,
                "다섯 명으로 늘려 줘", INGREDIENT_UNITS);

        // then
        assertThat(requestBodies).singleElement().satisfies(body -> {
            assertThat(body).contains("현재 견적 메뉴\\n불고기").contains("\"role\":\"assistant\"");
            int firstUser = body.indexOf("아이 둘이랑 셋이 먹을 불고기 재료");
            int assistant = body.indexOf("불고기 3인분 재료를 준비했어요.");
            int currentUser = body.indexOf("다섯 명으로 늘려 줘");
            assertThat(firstUser).isPositive().isLessThan(assistant);
            assertThat(assistant).isLessThan(currentUser);
        });
    }

    // 가짜 서버가 요청을 받을 때마다 실행된다. 받은 본문을 기록하고, contents에서 정해 둔 답을 OpenAI 응답 모양으로 돌려준다
    private static void handle(HttpExchange exchange) throws IOException {
        requestBodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
        List<String> current = contents;
        // 1번째 요청엔 contents의 첫 답, 2번째엔 둘째 답... 답이 모자라면 마지막 답을 계속 쓴다 (재시도 상황을 만들려고)
        String content = current.get(Math.min(requestBodies.size(), current.size()) - 1);
        byte[] body = completion(content).getBytes(StandardCharsets.UTF_8);
        try (OutputStream out = exchange.getResponseBody()) {
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            out.write(body);
        }
    }

    // 계속 잘못된 답이 와서 AI_INVALID_RESPONSE 예외가 나는지 확인한다
    private void assertInvalidResponse() {
        assertThatThrownBy(() -> planMenu("김치볶음밥"))
                .isInstanceOfSatisfying(BusinessException.class,
                        exception -> assertThat(exception.getErrorCode()).isEqualTo(ErrorCode.AI_INVALID_RESPONSE));
    }

    // 메뉴 계획 요청 한 번. 대화 기록 없이(List.of()) 사용자 말만 보낸다
    private LlmResult<MenuPlan> planMenu(String userText) {
        return llmGateway.planMenu(menuPlanPrompt.systemPrompt(INGREDIENT_UNITS, null), List.of(), userText, INGREDIENT_UNITS);
    }

    // OpenAI의 chat completion 응답을 흉내 낸 JSON. 클라이언트가 이 모양이어야 content(LLM의 답)와 토큰 수를 읽는다.
    // JSON 문자열 안에 JSON을 넣어야 해서 따옴표·줄바꿈을 이스케이프한다
    private static String completion(String content) {
        String escaped = content.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n");
        return """
                {"id":"test","object":"chat.completion","created":1,"model":"gpt-5-mini",
                 "choices":[{"index":0,"message":{"role":"assistant","content":"%s"},"finish_reason":"stop"}],
                 "usage":{"prompt_tokens":50,"completion_tokens":30,"total_tokens":80}}
                """.formatted(escaped);
    }
}
