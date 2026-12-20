package com.server.zelo.domain.chat;

import static org.assertj.core.api.Assertions.assertThat;
import com.server.zelo.domain.user.entity.UserRole;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.startsWith;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.then;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.server.zelo.ai.gateway.FakeLlmGateway;
import com.server.zelo.ai.plan.MenuPlanIntent;
import com.server.zelo.ai.plan.QuoteEdit;
import com.server.zelo.ai.plan.QuoteEditAction;
import com.server.zelo.ai.plan.QuoteEditPlan;
import com.jayway.jsonpath.JsonPath;
import com.server.zelo.common.auth.JwtUtil;
import com.server.zelo.common.lock.LockDistributeService;
import com.server.zelo.common.lock.LockKey;
import com.server.zelo.domain.chat.entity.ChatRoom;
import com.server.zelo.domain.chat.repository.ChatRoomRepository;
import com.server.zelo.domain.product.entity.BaseUnit;
import com.server.zelo.domain.quote.model.ExcludedItem;
import com.server.zelo.domain.quote.model.Quote;
import com.server.zelo.domain.quote.model.QuoteItem;
import com.server.zelo.domain.quote.model.SubstituteItem;
import com.server.zelo.domain.quote.repository.QuoteRepository;
import com.server.zelo.domain.quote.service.QuoteCommandService;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import com.server.zelo.domain.chat.service.ChatRateLimitService;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.annotation.Transactional;

// 채팅 메시지 → 메뉴 계획(Fake) → 견적 발급 → 견적 카드 메시지 저장·응답까지를 실제 JWT·컨트롤러·DB로 확인한다.
// 견적 발급·수정 결과는 DB의 상품 데이터(로컬은 시드 있음, CI는 비어 있음)에 따라 달라지므로 고정값으로 바꿔 둔다.
// 현재 견적은 실제 Redis에서 읽으므로, 수정 테스트는 견적을 Redis에 넣고 끝나면 지운다
@Transactional
@SpringBootTest
@ActiveProfiles("test")
@AutoConfigureMockMvc
class ChatQuoteApiIntegrationTest {

    // 로컬 DB에 쌓인 데이터와 섞이지 않도록 실제로 쓰이지 않을 사용자 ID를 쓴다
    private static final Long OWNER_ID = 9_000_701L;
    private static final LocalDateTime CREATED_AT = LocalDateTime.of(2026, 10, 23, 12, 0);
    private static final QuoteItem KIMCHI_ITEM = new QuoteItem(1L, "SID-0008", "백김치", "1kg", 12_000L, 1, 12_000L);
    private static final QuoteItem EGG_ITEM = new QuoteItem(2L, "MEA-0025", "계란", "10구", 4_500L, 1, 4_500L);

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JwtUtil jwtUtil;

    @Autowired
    private FakeLlmGateway fakeLlmGateway;

    @Autowired
    private CircuitBreaker llmCircuitBreaker;

    @Autowired
    private QuoteRepository quoteRepository;

    @Autowired
    private ChatRoomRepository chatRoomRepository;

    @Autowired
    private StringRedisTemplate stringRedisTemplate;

    @Autowired
    private LockDistributeService lockDistributeService;

    // Redis는 테스트 트랜잭션으로 되돌려지지 않아 넣은 견적·멱등 키를 모아 두었다가 지운다
    private final List<String> quoteKeys = new ArrayList<>();

    @MockitoBean
    private QuoteCommandService quoteCommandService;

    // 횟수 제한은 ChatRateLimitService 테스트에서 따로 확인한다. 여기서는 같은 사용자로 1분에 10번 넘게 보내므로 끈다
    @MockitoBean
    private ChatRateLimitService chatRateLimitService;

    @BeforeEach
    void setUp() {
        fakeLlmGateway.changePlanIntent(MenuPlanIntent.SHOPPING_REQUEST);
    }

    // 스프링 컨텍스트는 테스트 클래스끼리 공유될 수 있으므로, 바꾼 Fake 판단과 서킷 기록을 반드시 되돌린다
    @AfterEach
    void tearDown() {
        fakeLlmGateway.changePlanIntent(MenuPlanIntent.GENERAL_QUESTION);
        fakeLlmGateway.changeQuoteEditPlan(QuoteEditPlan.of(List.of(), FakeLlmGateway.EDIT_QUESTION));
        fakeLlmGateway.changeMode(FakeLlmGateway.Mode.NORMAL);
        llmCircuitBreaker.reset();
        stringRedisTemplate.delete(quoteKeys);
    }

    @Test
    void 장보기_요청을_보내면_안내_문장과_견적_카드가_담긴_AI_메시지를_201로_돌려준다() throws Exception {
        // given
        Long roomId = createRoom();
        given(quoteCommandService.createQuote(eq(OWNER_ID), eq(roomId), any())).willReturn(quote(roomId, List.of(
                new QuoteItem(1L, "SID-0008", "백김치", "1kg", 12_000L, 1, 12_000L)),
                List.of(new ExcludedItem("소주", "CATEGORY_NOT_ALLOWED"))));

        // when & then
        send(roomId, "김치볶음밥 재료 준비해 줘")
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.sender").value("ASSISTANT"))
                .andExpect(jsonPath("$.data.content").value(startsWith("[FAKE] 메뉴: 김치볶음밥 (4인분)")))
                .andExpect(jsonPath("$.data.payload.type").value("QUOTE_CARD"))
                .andExpect(jsonPath("$.data.payload.quoteId").value("quote-1"))
                .andExpect(jsonPath("$.data.payload.items[0].productName").value("백김치"))
                .andExpect(jsonPath("$.data.payload.items[0].lineAmount").value(12_000))
                .andExpect(jsonPath("$.data.payload.excludedItems[0].reason").value("CATEGORY_NOT_ALLOWED"))
                .andExpect(jsonPath("$.data.payload.totalAmount").value(12_000))
                .andExpect(jsonPath("$.data.payload.userId").doesNotExist());
    }

    @Test
    void 방을_다시_열어도_그때_본_견적_카드가_그대로_보인다() throws Exception {
        // given
        Long roomId = createRoom();
        given(quoteCommandService.createQuote(eq(OWNER_ID), eq(roomId), any())).willReturn(quote(roomId, List.of(
                new QuoteItem(1L, "SID-0008", "백김치", "1kg", 12_000L, 1, 12_000L)), List.of()));
        send(roomId, "김치볶음밥 재료 준비해 줘").andExpect(status().isCreated());

        // when & then: 최신순이라 첫 번째가 AI 메시지
        mockMvc.perform(get("/api/chat/rooms/{roomId}/messages", roomId)
                        .header("Authorization", "Bearer " + jwtUtil.createAccessToken(OWNER_ID, UserRole.BASIC)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.messages[0].payload.type").value("QUOTE_CARD"))
                .andExpect(jsonPath("$.data.messages[0].payload.items[0].productName").value("백김치"))
                .andExpect(jsonPath("$.data.messages[1].sender").value("USER"));
    }

    @Test
    void 담은_상품이_없으면_카드_없이_안내만_돌려준다() throws Exception {
        // given
        Long roomId = createRoom();
        given(quoteCommandService.createQuote(eq(OWNER_ID), eq(roomId), any())).willReturn(quote(roomId, List.of(),
                List.of(new ExcludedItem("김치", "OUT_OF_STOCK"))));

        // when & then
        send(roomId, "김치볶음밥 재료 준비해 줘")
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.content").value(containsString("담은 상품: 없음")))
                .andExpect(jsonPath("$.data.payload").doesNotExist());
    }

    @Test
    void 견적_수정_요청이면_수정_계획대로_고친_견적으로_카드를_돌려준다() throws Exception {
        // given: "김치 빼줘"
        Long roomId = createRoom();
        saveCurrentQuote(quote(roomId, "quote-1", List.of(KIMCHI_ITEM, EGG_ITEM), List.of()));
        fakeLlmGateway.changePlanIntent(MenuPlanIntent.QUOTE_EDIT);
        fakeLlmGateway.changeQuoteEditPlan(QuoteEditPlan.of(
                List.of(QuoteEdit.of(QuoteEditAction.REMOVE, 1L, 0, "", 0, BaseUnit.EA)), ""));
        given(quoteCommandService.removeItem(OWNER_ID, roomId, 1L))
                .willReturn(quote(roomId, "quote-2", List.of(EGG_ITEM), List.of()));

        // when & then: 수정 전 카드로 주문되지 않게 카드에는 새 견적 ID가 담긴다
        send(roomId, "김치 빼줘")
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.content").value(containsString("수정한 내용:\n- 백김치 (1kg) 빼기")))
                .andExpect(jsonPath("$.data.payload.type").value("QUOTE_CARD"))
                .andExpect(jsonPath("$.data.payload.quoteId").value("quote-2"))
                .andExpect(jsonPath("$.data.payload.items.length()").value(1))
                .andExpect(jsonPath("$.data.payload.items[0].productName").value("계란"));
        then(quoteCommandService).should().removeItem(OWNER_ID, roomId, 1L);
    }

    @Test
    void 무엇을_고칠지_정하지_못하면_견적을_고치지_않고_되물은_문장으로_답한다() throws Exception {
        // given: Fake 수정 계획은 기본으로 되묻는다
        Long roomId = createRoom();
        saveCurrentQuote(quote(roomId, "quote-1", List.of(KIMCHI_ITEM), List.of()));
        fakeLlmGateway.changePlanIntent(MenuPlanIntent.QUOTE_EDIT);

        // when & then
        send(roomId, "그거 바꿔줘")
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.content").value(FakeLlmGateway.EDIT_QUESTION))
                .andExpect(jsonPath("$.data.payload").doesNotExist());
        then(quoteCommandService).shouldHaveNoInteractions();
    }

    @Test
    void 고칠_견적이_없으면_견적을_고치지_않고_정해진_문장으로_답한다() throws Exception {
        // given
        Long roomId = createRoom();
        fakeLlmGateway.changePlanIntent(MenuPlanIntent.QUOTE_EDIT);

        // when & then
        send(roomId, "계란 빼줘")
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.content").value("고칠 견적이 없어요. 견적이 만료됐을 수 있으니 만들 메뉴를 다시 말씀해 주세요."))
                .andExpect(jsonPath("$.data.payload").doesNotExist());
        then(quoteCommandService).shouldHaveNoInteractions();
    }

    @Test
    void 조회_질문이면_견적을_만들지_않고_조회_답변을_201로_돌려준다() throws Exception {
        // given
        Long roomId = createRoom();
        fakeLlmGateway.changePlanIntent(MenuPlanIntent.LOOKUP_QUESTION);

        // when & then
        send(roomId, "백김치 리뷰 어때?")
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.content").value("[FAKE] 백김치 리뷰 어때?에 대한 답변입니다."))
                .andExpect(jsonPath("$.data.payload").doesNotExist());
        then(quoteCommandService).shouldHaveNoInteractions();
    }

    @Test
    void 카드_버튼으로_빼면_LLM_없이_새_견적_카드를_201로_돌려준다() throws Exception {
        // given
        Long roomId = createRoom();
        saveCurrentQuote(quote(roomId, "quote-1", List.of(KIMCHI_ITEM, EGG_ITEM), List.of()));
        given(quoteCommandService.removeItem(OWNER_ID, roomId, 1L))
                .willReturn(quote(roomId, "quote-2", List.of(EGG_ITEM), List.of()));

        // when & then
        pressItemButton(roomId, "quote-1", 1L, 0)
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.content").value("백김치 (1kg) 상품을 뺐어요."))
                .andExpect(jsonPath("$.data.payload.quoteId").value("quote-2"))
                .andExpect(jsonPath("$.data.payload.items.length()").value(1))
                .andExpect(jsonPath("$.data.quoteCardStatus").value("ACTIVE"));
    }

    @Test
    void 지난_카드의_버튼을_누르면_견적을_고치지_않고_정해진_문장으로_답한다() throws Exception {
        // given: 지금 견적은 quote-2인데 화면은 quote-1 카드의 버튼을 눌렀다
        Long roomId = createRoom();
        saveCurrentQuote(quote(roomId, "quote-2", List.of(KIMCHI_ITEM), List.of()));

        // when & then
        pressItemButton(roomId, "quote-1", 1L, 0)
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.content").value("견적이 방금 바뀌어서 고치지 않았어요. 최신 견적 카드를 확인하고 다시 말씀해 주세요."))
                .andExpect(jsonPath("$.data.payload").doesNotExist());
        then(quoteCommandService).shouldHaveNoInteractions();
    }

    @Test
    void 같은_방의_다른_요청이_견적_락을_잡고_있으면_카드_버튼은_3초_뒤_409로_거절되고_아무것도_저장하지_않는다() throws Exception {
        // given: 다른 스레드가 실제 Redis에 이 방의 견적 락을 잡고 놓지 않는다
        Long roomId = createRoom();
        saveCurrentQuote(quote(roomId, "quote-1", List.of(KIMCHI_ITEM, EGG_ITEM), List.of()));
        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService otherRequest = Executors.newSingleThreadExecutor();
        Future<?> holder = otherRequest.submit(() -> lockDistributeService.execute(LockKey.quote(roomId), () -> {
            locked.countDown();
            await(release);
        }));
        assertThat(locked.await(5, TimeUnit.SECONDS)).isTrue();

        try {
            // when & then
            long start = System.nanoTime();
            pressItemButton(roomId, "quote-1", 1L, 0)
                    .andExpect(status().isConflict())
                    .andExpect(jsonPath("$.code").value("COMMON_003"))
                    .andExpect(jsonPath("$.data").doesNotExist());
            assertThat(Duration.ofNanos(System.nanoTime() - start)).isGreaterThanOrEqualTo(Duration.ofSeconds(3));
            then(quoteCommandService).shouldHaveNoInteractions();
            getMessages(roomId).andExpect(jsonPath("$.data.messages.length()").value(0));
        } finally {
            release.countDown();
            holder.get(5, TimeUnit.SECONDS);
            otherRequest.shutdown();
        }
    }

    @Test
    void 후보의_좋아요를_누르면_LLM_없이_새_견적_카드를_201로_돌려준다() throws Exception {
        // given
        Long roomId = createRoom();
        QuoteItem importedLeek = new QuoteItem(5L, "VEG-0102", "수입 대파", "1단", 2_500L, 1, 2_500L);
        saveCurrentQuote(new Quote("quote-1", OWNER_ID, roomId, "김치볶음밥", List.of(KIMCHI_ITEM), List.of(), 12_000L,
                CREATED_AT, CREATED_AT.plusMinutes(10), Set.of(), List.of(new SubstituteItem("대파", "국산 대파", importedLeek))));
        given(quoteCommandService.acceptSubstitute(OWNER_ID, roomId, "대파"))
                .willReturn(quote(roomId, "quote-2", List.of(KIMCHI_ITEM, importedLeek), List.of()));

        // when & then
        mockMvc.perform(post("/api/chat/rooms/{roomId}/quote-substitutes", roomId)
                        .header("Authorization", "Bearer " + jwtUtil.createAccessToken(OWNER_ID, UserRole.BASIC))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"quoteId\":\"quote-1\",\"ingredientName\":\"대파\",\"accept\":true}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.content").value("수입 대파 (1단) 상품을 담았어요."))
                .andExpect(jsonPath("$.data.payload.quoteId").value("quote-2"))
                .andExpect(jsonPath("$.data.payload.items.length()").value(2))
                .andExpect(jsonPath("$.data.payload.substitutes").isEmpty())
                .andExpect(jsonPath("$.data.quoteCardStatus").value("ACTIVE"));
    }

    @Test
    void 같은_멱등_키로_두_번_보내면_한_번만_처리하고_같은_응답을_돌려준다() throws Exception {
        // given: 일반 질문(Fake LLM). 화면이 응답을 잃고 같은 키로 다시 보낸 경우
        Long roomId = createRoom();
        String key = UUID.randomUUID().toString();
        quoteKeys.add("chat:idempotency:" + OWNER_ID + ":" + key);
        fakeLlmGateway.changePlanIntent(MenuPlanIntent.GENERAL_QUESTION);

        // when
        String first = sendWithKey(roomId, "보관은 어떻게 해?", key)
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        String second = sendWithKey(roomId, "보관은 어떻게 해?", key)
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();

        // then: 같은 AI 메시지로 응답하고, 방에는 사용자 메시지 1개 + AI 메시지 1개만 있다
        assertThat(JsonPath.<Integer>read(second, "$.data.messageId")).isEqualTo(JsonPath.<Integer>read(first, "$.data.messageId"));
        mockMvc.perform(get("/api/chat/rooms/{roomId}/messages", roomId)
                        .header("Authorization", "Bearer " + jwtUtil.createAccessToken(OWNER_ID, UserRole.BASIC)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.messages.length()").value(2));
    }

    @Test
    void 같은_멱등_키로_다른_문장을_보내면_409와_CHAT_003을_돌려준다() throws Exception {
        // given
        Long roomId = createRoom();
        String key = UUID.randomUUID().toString();
        quoteKeys.add("chat:idempotency:" + OWNER_ID + ":" + key);
        fakeLlmGateway.changePlanIntent(MenuPlanIntent.GENERAL_QUESTION);
        sendWithKey(roomId, "보관은 어떻게 해?", key).andExpect(status().isCreated());

        // when & then
        sendWithKey(roomId, "유통기한은?", key)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("CHAT_003"));
    }

    @Test
    void LLM이_실패한_뒤_다시_시도하면_사용자_메시지를_또_저장하지_않고_두_번_눌러도_한_번만_답한다() throws Exception {
        // given: 일반 질문이 LLM 서버 오류로 고정 문구(AI_004)로 끝났다
        Long roomId = createRoom();
        fakeLlmGateway.changePlanIntent(MenuPlanIntent.GENERAL_QUESTION);
        fakeLlmGateway.changeMode(FakeLlmGateway.Mode.FAIL);
        String failed = send(roomId, "보관은 어떻게 해?")
                .andExpect(status().isBadGateway())
                .andExpect(jsonPath("$.code").value("AI_004"))
                .andExpect(jsonPath("$.data.retryable").value(true))
                .andReturn().getResponse().getContentAsString();
        Integer fallbackId = JsonPath.read(failed, "$.data.messageId");
        quoteKeys.add(retryKey(fallbackId));
        getMessages(roomId).andExpect(jsonPath("$.data.messages[0].retryable").value(true));
        fakeLlmGateway.changeMode(FakeLlmGateway.Mode.NORMAL);

        // when: 두 탭에서 [다시 시도]를 눌렀다
        String first = retry(roomId, fallbackId).andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        String second = retry(roomId, fallbackId).andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();

        // then: 같은 답변이고, 방에는 사용자 메시지 1개 + 고정 문구 + 답변 1개만 있으며 버튼은 사라진다
        assertThat(JsonPath.<Integer>read(second, "$.data.messageId")).isEqualTo(JsonPath.<Integer>read(first, "$.data.messageId"));
        getMessages(roomId)
                .andExpect(jsonPath("$.data.messages.length()").value(3))
                .andExpect(jsonPath("$.data.messages[0].sender").value("ASSISTANT"))
                .andExpect(jsonPath("$.data.messages[0].retryable").value(false))
                .andExpect(jsonPath("$.data.messages[1].messageId").value(fallbackId))
                .andExpect(jsonPath("$.data.messages[1].retryable").value(false))
                .andExpect(jsonPath("$.data.messages[2].sender").value("USER"));
    }

    @Test
    void 고정_문구_뒤에_새_메시지를_보냈으면_다시_시도는_409와_CHAT_004를_돌려준다() throws Exception {
        // given
        Long roomId = createRoom();
        fakeLlmGateway.changePlanIntent(MenuPlanIntent.GENERAL_QUESTION);
        fakeLlmGateway.changeMode(FakeLlmGateway.Mode.FAIL);
        String failed = send(roomId, "보관은 어떻게 해?").andExpect(status().isBadGateway())
                .andReturn().getResponse().getContentAsString();
        Integer fallbackId = JsonPath.read(failed, "$.data.messageId");
        quoteKeys.add(retryKey(fallbackId));
        fakeLlmGateway.changeMode(FakeLlmGateway.Mode.NORMAL);
        send(roomId, "유통기한은?").andExpect(status().isCreated());

        // when & then
        retry(roomId, fallbackId)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("CHAT_004"));
    }

    private Long createRoom() {
        return chatRoomRepository.save(ChatRoom.of(OWNER_ID)).getId();
    }

    private ResultActions send(Long roomId, String text) throws Exception {
        return mockMvc.perform(post("/api/chat/rooms/{roomId}/messages", roomId)
                .header("Authorization", "Bearer " + jwtUtil.createAccessToken(OWNER_ID, UserRole.BASIC))
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"text\":\"" + text + "\"}"));
    }

    private ResultActions pressItemButton(Long roomId, String quoteId, Long productId, int quantity) throws Exception {
        return mockMvc.perform(post("/api/chat/rooms/{roomId}/quote-items", roomId)
                .header("Authorization", "Bearer " + jwtUtil.createAccessToken(OWNER_ID, UserRole.BASIC))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"quoteId\":\"" + quoteId + "\",\"productId\":" + productId + ",\"quantity\":" + quantity + "}"));
    }

    private ResultActions sendWithKey(Long roomId, String text, String idempotencyKey) throws Exception {
        return mockMvc.perform(post("/api/chat/rooms/{roomId}/messages", roomId)
                .header("Authorization", "Bearer " + jwtUtil.createAccessToken(OWNER_ID, UserRole.BASIC))
                .header("Idempotency-Key", idempotencyKey)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"text\":\"" + text + "\"}"));
    }

    private ResultActions retry(Long roomId, Integer messageId) throws Exception {
        return mockMvc.perform(post("/api/chat/rooms/{roomId}/messages/{messageId}/retry", roomId, messageId)
                .header("Authorization", "Bearer " + jwtUtil.createAccessToken(OWNER_ID, UserRole.BASIC)));
    }

    private ResultActions getMessages(Long roomId) throws Exception {
        return mockMvc.perform(get("/api/chat/rooms/{roomId}/messages", roomId)
                        .header("Authorization", "Bearer " + jwtUtil.createAccessToken(OWNER_ID, UserRole.BASIC)))
                .andExpect(status().isOk());
    }

    // 서버가 [다시 시도]마다 FALLBACK 메시지 ID로 만드는 멱등 키
    private static String retryKey(Integer messageId) {
        String key = UUID.nameUUIDFromBytes(("retry:" + messageId).getBytes(StandardCharsets.UTF_8)).toString();
        return "chat:idempotency:" + OWNER_ID + ":" + key;
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void saveCurrentQuote(Quote quote) {
        quoteRepository.save(quote);
        quoteKeys.add("quote:" + quote.roomId());
    }

    private static Quote quote(Long roomId, List<QuoteItem> items, List<ExcludedItem> excludedItems) {
        return quote(roomId, "quote-1", items, excludedItems);
    }

    private static Quote quote(Long roomId, String quoteId, List<QuoteItem> items, List<ExcludedItem> excludedItems) {
        long total = items.stream().mapToLong(QuoteItem::lineAmount).sum();
        return new Quote(quoteId, OWNER_ID, roomId, "김치볶음밥", items, excludedItems, total,
                CREATED_AT, CREATED_AT.plusMinutes(10));
    }
}
