package com.server.zelo.domain.order.service;

import com.server.zelo.common.exception.BusinessException;
import com.server.zelo.common.exception.ErrorCode;
import com.server.zelo.domain.chat.entity.ChatRoom;
import com.server.zelo.domain.chat.service.ChatRoomService;
import com.server.zelo.domain.delivery.service.DeliveryService;
import com.server.zelo.domain.refund.service.RefundService;
import com.server.zelo.domain.inventory.service.InventoryService;
import com.server.zelo.domain.order.dto.request.CreateOrderConfirmationRequest;
import com.server.zelo.domain.order.dto.response.CreateOrderConfirmationResponse;
import com.server.zelo.domain.order.entity.ActorType;
import com.server.zelo.domain.order.entity.Order;
import com.server.zelo.domain.order.entity.OrderStatus;
import com.server.zelo.domain.order.entity.ShippingAddress;
import com.server.zelo.domain.order.repository.OrderConfirmationRepository;
import com.server.zelo.domain.order.repository.OrderRepository;
import com.server.zelo.domain.quote.model.Quote;
import com.server.zelo.domain.quote.model.QuoteItem;
import com.server.zelo.domain.quote.repository.QuoteRepository;
import com.server.zelo.domain.quote.service.QuoteService;
import com.server.zelo.domain.payment.service.PaymentService;
import com.server.zelo.domain.user.dto.response.GetUserAddressResponse;
import com.server.zelo.domain.user.entity.User;
import com.server.zelo.domain.user.service.UserAddressService;
import com.server.zelo.domain.user.service.UserService;
import com.server.zelo.domain.product.service.ProductService;
import org.springframework.transaction.support.TransactionTemplate;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Captor;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.then;
import static org.mockito.BDDMockito.willThrow;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verifyNoInteractions;

// OrderCommandService.createConfirmation(주문하기 전 확인 정보 발급)만 테스트한다. 결제 후 확인(포트원)이 아니라 결제 전 단계다
// OrderCommandService의 테스트는 기능별로 파일이 나뉘어 있다 (Order○○CommandServiceTest). 같은 클래스를 테스트하지만 이 파일은 위 메서드만 다룬다
@ExtendWith(MockitoExtension.class)
class OrderConfirmationCommandServiceTest {

    private static final Long USER_ID = 7L;
    private static final Long ROOM_ID = 10L;
    private static final String QUOTE_ID = "QUOTE-114";
    private static final LocalDateTime CREATED_AT = LocalDateTime.of(2030, 1, 2, 12, 0);
    private static final LocalDateTime EXPIRES_AT = CREATED_AT.plusMinutes(10);
    private static final CreateOrderConfirmationRequest REQUEST = new CreateOrderConfirmationRequest(ROOM_ID, QUOTE_ID);

    @Mock
    private UserService userService;

    @Mock
    private RefundService refundService;

    @Mock
    private ProductService productService;

    @Mock
    private PaymentService paymentService;

    @Mock
    private QuoteRepository quoteRepository;

    @Mock
    private OrderRepository orderRepository;

    @Mock
    private ChatRoomService chatRoomService;

    @Mock
    private DeliveryService deliveryService;

    @Mock
    private InventoryService inventoryService;

    @Mock
    private OrderAuditService orderAuditService;

    @Mock
    private UserAddressService userAddressService;

    @Mock
    private TransactionTemplate transactionTemplate;

    // 목이 실제로 받은 인자를 붙잡아 꺼내 쓰는 도구. UUID는 호출마다 달라 미리 값을 정할 수 없어서, 저장 때 넘어간 값을 잡아서 비교한다
    @Captor
    private ArgumentCaptor<String> confirmationIdCaptor;

    @Mock
    private OrderConfirmationRepository orderConfirmationRepository;

    private OrderCommandService orderCommandService;

    @BeforeEach
    void setUp() {
        // 실제 견적 검증부터 확인 정보 저장까지 이어지는 흐름을 확인한다.
        OrderService orderService = new OrderService(orderRepository, orderConfirmationRepository);
        QuoteService quoteService = new QuoteService(quoteRepository);
        orderCommandService = new OrderCommandService(
                userService,
                orderService,
                quoteService,
                refundService,
                productService,
                paymentService,
                chatRoomService,
                deliveryService,
                inventoryService,
                userAddressService,
                transactionTemplate, orderAuditService);
    }

    @Test
    void 소유권과_견적을_검증하고_기본_배송지로_확인_정보를_발급한다() {
        // given
        stubQuoteAndAddresses(List.of(
                address("회사", "부산광역시 해운대구 센텀로 1", false),
                address("집", "서울특별시 강남구 테헤란로 123", true)));

        // when
        CreateOrderConfirmationResponse result = orderCommandService.createConfirmation(USER_ID, REQUEST);

        // then
        // UUID 문자열을 UUID로 읽었다가 다시 문자열로 바꿔도 같으면 올바른 UUID 형식이다 (형식이 틀리면 읽는 단계에서 예외가 난다)
        assertThat(UUID.fromString(result.confirmationId()).toString()).isEqualTo(result.confirmationId());
        assertThat(result.roomId()).isEqualTo(ROOM_ID);
        assertThat(result.quoteId()).isEqualTo(QUOTE_ID);
        assertThat(result.totalAmount()).isEqualTo(10_500L);
        assertThat(result.addressSummary()).isEqualTo("집 · 서울특별시 강남구");
        assertThat(result.expiresAt()).isEqualTo(EXPIRES_AT);

        // 채팅방 소유권 검증 -> 견적 찾기 -> 채팅방 찾기 -> 주소 찾기 순서대로 동작이 되었는지 확인
        InOrder calls = inOrder(chatRoomService, quoteRepository, userAddressService, orderConfirmationRepository);
        calls.verify(chatRoomService).getOwnedChatRoom(ROOM_ID, USER_ID);
        calls.verify(quoteRepository).findByRoomId(ROOM_ID);
        calls.verify(userAddressService).getUserAddresses(USER_ID);
        calls.verify(orderConfirmationRepository).save(
                result.confirmationId(), USER_ID, ROOM_ID, QUOTE_ID, EXPIRES_AT);
        calls.verifyNoMoreInteractions();

        // 목이 한 번도 호출되지 않았음을 확인한다. 확인 정보 발급은 재고를 건드리면 안 된다 (재고는 실제 주문할 때 예약한다)
        verifyNoInteractions(inventoryService);
        assertOnlyLookedUpExistingOrder();
    }

    @Test
    void 같은_견적으로_다시_발급해도_서로_다른_UUID를_사용한다() {
        // given
        stubQuoteAndAddresses(List.of(address("집", "서울특별시 강남구 테헤란로 123", true)));

        // when
        CreateOrderConfirmationResponse first = orderCommandService.createConfirmation(USER_ID, REQUEST);
        CreateOrderConfirmationResponse second = orderCommandService.createConfirmation(USER_ID, REQUEST);

        // then
        // 다르게 만드는 로직은 테스트가 아니라 운영 코드(createConfirmation의 UUID.randomUUID())에 있다. 여기서는 그 결과가 다른지만 본다
        assertThat(first.confirmationId()).isNotEqualTo(second.confirmationId());
        // times(2): save가 정확히 2번 호출됐는지. eq(...): 그 인자 값이 같은지. capture(): 이 자리에 넘어간 값을 captor에 담는다
        then(orderConfirmationRepository).should(times(2)).save(
                confirmationIdCaptor.capture(), eq(USER_ID), eq(ROOM_ID), eq(QUOTE_ID), eq(EXPIRES_AT));
        // 저장에 넘어간 값이 응답으로 돌려준 값과 같고 호출 순서도 같은지
        assertThat(confirmationIdCaptor.getAllValues()).containsExactly(first.confirmationId(), second.confirmationId());
        // 담긴 값 전부가 조건(올바른 UUID 형식)을 만족하는지
        assertThat(confirmationIdCaptor.getAllValues()).allSatisfy(id ->
                assertThat(UUID.fromString(id).toString()).isEqualTo(id));
        verifyNoInteractions(inventoryService);
        assertOnlyLookedUpExistingOrder();
    }

    // @ParameterizedTest: 같은 테스트를 입력값만 바꿔 여러 번 실행한다. 입력은 @MethodSource, @EnumSource, @CsvSource 중 하나로 준다
    @ParameterizedTest
    // @MethodSource: 이름으로 지정한 static 메서드가 돌려주는 값마다 한 번씩 실행한다 (아래 addressesWithoutDefault, 케이스 2개 -> 2번 실행)
    @MethodSource("addressesWithoutDefault")
    void 기본_배송지가_없으면_INVALID_INPUT이며_확인_정보를_저장하지_않는다(List<GetUserAddressResponse> addresses) {
        // given
        stubQuoteAndAddresses(addresses);

        // when
        // then
        // assertThatThrownBy: 예외가 나는지 확인한다. isInstanceOfSatisfying: 예외 종류가 BusinessException이면 그 안의 에러 코드까지 확인한다
        assertThatThrownBy(() -> orderCommandService.createConfirmation(USER_ID, REQUEST))
                .isInstanceOfSatisfying(BusinessException.class, exception ->
                        assertThat(exception.getErrorCode()).isEqualTo(ErrorCode.INVALID_INPUT));
        verifyNoInteractions(orderConfirmationRepository, inventoryService);
        assertOnlyLookedUpExistingOrder();
    }

    // @EnumSource: enum 값마다 한 번씩 실행한다. names로 쓸 값만 고른다 (여기서는 2번 실행)
    @ParameterizedTest
    @EnumSource(value = ErrorCode.class, names = {"CHAT_ROOM_NOT_FOUND", "CHAT_ROOM_ACCESS_DENIED"})
    void 채팅방_검증에_실패하면_견적과_배송지를_조회하거나_확인_정보를_저장하지_않는다(ErrorCode code) {
        // given
        BusinessException failure = new BusinessException(code);
        given(chatRoomService.getOwnedChatRoom(ROOM_ID, USER_ID)).willThrow(failure);

        // when
        // then
        // isSameAs: 내용이 같은 예외가 아니라 목이 던진 바로 그 예외 객체가 그대로 올라왔는지 확인한다 (중간에 바꿔 던지지 않는다는 뜻)
        assertThatThrownBy(() -> orderCommandService.createConfirmation(USER_ID, REQUEST)).isSameAs(failure);
        then(chatRoomService).should().getOwnedChatRoom(ROOM_ID, USER_ID);
        verifyNoInteractions(quoteRepository, userAddressService, orderConfirmationRepository, orderRepository, inventoryService);
    }

    // name = "{0}": 테스트 결과에 첫 번째 값(시나리오 설명)을 이름으로 보여준다. 실패했을 때 어느 케이스인지 바로 알 수 있다
    @ParameterizedTest(name = "{0}")
    // stream 개수만큼 테스트가 수행되고  Arguments.of("타인 견적", quote, errorCode) 가 들어와서 수행됨, scenario는 n번 수행될 때 테스트의 이름이 됨
    @MethodSource("invalidQuotes")
    void 견적_검증에_실패하면_해당_예외를_반환하고_배송지_조회와_발급을_진행하지_않는다(
            String scenario, Optional<Quote> currentQuote, ErrorCode expectedCode) {
        // given
        given(chatRoomService.getOwnedChatRoom(ROOM_ID, USER_ID)).willReturn(ChatRoom.of(USER_ID));
        given(quoteRepository.findByRoomId(ROOM_ID)).willReturn(currentQuote);

        // when
        // then
        assertThatThrownBy(() -> orderCommandService.createConfirmation(USER_ID, REQUEST))
                .isInstanceOfSatisfying(BusinessException.class, exception ->
                        assertThat(exception.getErrorCode()).isEqualTo(expectedCode));
        InOrder calls = inOrder(chatRoomService, quoteRepository);
        calls.verify(chatRoomService).getOwnedChatRoom(ROOM_ID, USER_ID);
        calls.verify(quoteRepository).findByRoomId(ROOM_ID);
        calls.verifyNoMoreInteractions();
        verifyNoInteractions(userAddressService, orderConfirmationRepository, orderRepository, inventoryService);
    }

    // @CsvSource: 입력값을 쉼표로 구분한 문자열로 직접 적는다. 한 줄이 한 케이스이고 쉼표 앞뒤가 메서드 파라미터 순서대로 들어간다 (2번 실행)
    @ParameterizedTest
    @CsvSource({
            "부산광역시 해운대구 센텀로 1, 집 · 부산광역시 해운대구",
            "세종특별자치시, 집 · 세종특별자치시"
    })
    void 주소_요약은_장소명과_앞의_지역명으로_구성한다(String address, String expectedSummary) {
        // given
        stubQuoteAndAddresses(List.of(address("집", address, true)));

        // when
        CreateOrderConfirmationResponse result = orderCommandService.createConfirmation(USER_ID, REQUEST);

        // then
        assertThat(result.addressSummary()).isEqualTo(expectedSummary);
    }

    @Test
    void 확인_정보_저장에_실패하면_성공_응답을_반환하지_않는다() {
        // given
        stubQuoteAndAddresses(List.of(address("집", "서울특별시 강남구 테헤란로 123", true)));
        RedisConnectionFailureException failure = new RedisConnectionFailureException("테스트 연결 실패");
        // 값을 돌려주는 메서드는 given(...).willThrow(...)로 쓰고, 이처럼 한 문장으로 쓰면 예외를 던지게 정한다.
        // anyString(): 어떤 문자열이든 일치한다 (UUID는 호출마다 달라 값을 못 정해서)
        willThrow(failure).given(orderConfirmationRepository).save(
                anyString(), eq(USER_ID), eq(ROOM_ID), eq(QUOTE_ID), eq(EXPIRES_AT));

        // when
        // then
        assertThatThrownBy(() -> orderCommandService.createConfirmation(USER_ID, REQUEST)).isSameAs(failure);
        verifyNoInteractions(inventoryService);
        assertOnlyLookedUpExistingOrder();
    }

    @ParameterizedTest
    @EnumSource(value = OrderStatus.class, names = {"CANCELED", "PAYMENT_FAILED"})
    void 이미_끝난_주문의_견적이면_확인_정보를_발급하지_않는다(OrderStatus status) {
        // given
        given(chatRoomService.getOwnedChatRoom(ROOM_ID, USER_ID)).willReturn(ChatRoom.of(USER_ID));
        given(quoteRepository.findByRoomId(ROOM_ID)).willReturn(Optional.of(quote(USER_ID, QUOTE_ID)));
        given(orderRepository.findByQuoteId(QUOTE_ID)).willReturn(Optional.of(closedOrder(status)));

        // when
        // then
        assertThatThrownBy(() -> orderCommandService.createConfirmation(USER_ID, REQUEST))
                .isInstanceOfSatisfying(BusinessException.class, exception ->
                        assertThat(exception.getErrorCode()).isEqualTo(ErrorCode.ORDER_ALREADY_CLOSED));
        verifyNoInteractions(userAddressService, orderConfirmationRepository, inventoryService);
    }

    // 확인 정보 발급은 이미 주문된 견적인지만 조회하고 주문을 만들거나 바꾸지 않음
    private void assertOnlyLookedUpExistingOrder() {
        then(orderRepository).should(atLeastOnce()).findByQuoteId(QUOTE_ID);
        then(orderRepository).shouldHaveNoMoreInteractions();
    }

    private static Order closedOrder(OrderStatus status) {
        User user = User.of("closed@test.dev", "password", "취소 테스트", "01012345678");
        // id는 DB가 저장할 때 정해지고 setter가 없어서, 테스트에서는 리플렉션으로 직접 넣는다
        ReflectionTestUtils.setField(user, "id", USER_ID);
        Order order = Order.of(user, QUOTE_ID, "기존 주문", ActorType.USER, null, 10_500L,
                ShippingAddress.of("홍길동", "01012345678", "12345", "서울 주소"));
        if (status == OrderStatus.CANCELED) {
            order.cancel();
        } else {
            order.failPayment();
        }
        return order;
    }

    private void stubQuoteAndAddresses(List<GetUserAddressResponse> addresses) {
        given(chatRoomService.getOwnedChatRoom(ROOM_ID, USER_ID)).willReturn(ChatRoom.of(USER_ID));
        given(quoteRepository.findByRoomId(ROOM_ID)).willReturn(Optional.of(quote(USER_ID, QUOTE_ID)));
        given(userAddressService.getUserAddresses(USER_ID)).willReturn(addresses);
    }

    // 상품 2개(4,500 + 6,000)의 합계가 총액 10,500원인 견적
    private static Quote quote(Long userId, String quoteId) {
        return new Quote(
                quoteId, userId, ROOM_ID, "김치볶음밥 재료",
                List.of(
                        new QuoteItem(1L, "P-001", "신선 달걀", "10구", 4_500L, 1, 4_500L),
                        new QuoteItem(2L, "P-002", "볶음김치", "500g", 6_000L, 1, 6_000L)),
                List.of(), 10_500L, CREATED_AT, EXPIRES_AT);
    }

    // @MethodSource용 입력. Arguments.of(...) 한 줄이 한 케이스이고, 값들이 테스트 메서드 파라미터에 순서대로 들어간다 (4번 실행)
    // Stream은 JUnit이 요구하는 반환 형식일 뿐이고, 여기서는 케이스 목록이라고 보면 된다
    private static Stream<Arguments> invalidQuotes() {
        return Stream.of(
                Arguments.of("견적이 없거나 Redis에서 만료됨", Optional.<Quote>empty(), ErrorCode.QUOTE_EXPIRED),
                Arguments.of("타인 견적", Optional.of(quote(999L, QUOTE_ID)), ErrorCode.NO_AUTHORITY),
                Arguments.of("현재 견적 ID와 불일치", Optional.of(quote(USER_ID, "QUOTE-NEW")), ErrorCode.QUOTE_NOT_CURRENT),
                Arguments.of("소유권과 견적 ID가 모두 불일치", Optional.of(quote(999L, "QUOTE-NEW")), ErrorCode.NO_AUTHORITY)
        );
    }

    // 파라미터가 하나뿐이면 Arguments로 감싸지 않고 값을 바로 넘긴다. 케이스: 배송지가 없음 / 있지만 기본 배송지가 아님
    private static Stream<List<GetUserAddressResponse>> addressesWithoutDefault() {
        return Stream.of(List.<GetUserAddressResponse>of(),
                List.of(address("회사", "서울특별시 강남구 테헤란로 123", false)));
    }

    private static GetUserAddressResponse address(String place, String address, boolean isDefault) {
        return new GetUserAddressResponse(1L, place, "테스트 사용자", "01012345678", "12345", address, isDefault);
    }
}
