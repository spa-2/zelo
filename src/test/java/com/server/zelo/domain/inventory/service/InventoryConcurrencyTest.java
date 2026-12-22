package com.server.zelo.domain.inventory.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.server.zelo.common.exception.ErrorCode;
import com.server.zelo.domain.inventory.entity.Inventory;
import com.server.zelo.domain.inventory.repository.InventoryRepository;
import com.server.zelo.domain.order.service.OrderCommandService;
import com.server.zelo.support.Concurrency;
import com.server.zelo.support.Concurrency.PlacedOrder;
import com.server.zelo.support.Concurrency.Result;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;

// 주문 생성 분산 락은 사용자별 키라 서로 다른 사용자의 주문은 재고 행 잠금만으로 줄을 선다
@SpringBootTest
@ActiveProfiles("test")
@Import(Concurrency.class)
class InventoryConcurrencyTest {

    private static final int BUYER_COUNT = 30;
    private static final int REPEAT_COUNT = 20;

    @Autowired
    private Concurrency fixture;

    @Autowired
    private InventoryService inventoryService;

    @Autowired
    private OrderCommandService orderCommandService;

    @Autowired
    private InventoryRepository inventoryRepository;

    private Concurrency.Stock stock;
    private Concurrency.Stock otherStock;
    private final List<PlacedOrder> placedOrders = new ArrayList<>();

    @AfterEach
    void tearDown() {
        placedOrders.forEach(fixture::delete);
        placedOrders.clear();
        if (stock != null) {
            fixture.delete(stock);
        }
        if (otherStock != null) {
            fixture.delete(otherStock);
        }
    }

    @Test
    void 재고보다_많은_주문이_동시에_와도_재고만큼만_선점된다() throws InterruptedException {
        // given
        stock = fixture.saveStock(10);

        // when
        Result result = fixture.runConcurrently(BUYER_COUNT,
                () -> inventoryService.reserve(stock.productId(), 1));

        // then
        Inventory inventory = inventoryRepository.findById(stock.inventoryId()).orElseThrow();
        assertThat(result.successCount()).isEqualTo(10);
        assertThat(result.errorCodes())
                .hasSize(BUYER_COUNT - 10)
                .containsOnly(ErrorCode.INSUFFICIENT_STOCK);
        assertThat(inventory.getReservedQuantity()).isEqualTo(10);
        assertThat(inventory.getAvailableQuantity()).isZero();
    }

    @Test
    void 재고가_충분하면_동시_주문이_충돌_없이_모두_선점된다() throws InterruptedException {
        // given
        stock = fixture.saveStock(BUYER_COUNT);

        // when
        Result result = fixture.runConcurrently(BUYER_COUNT,
                () -> inventoryService.reserve(stock.productId(), 1));

        // then
        Inventory inventory = inventoryRepository.findById(stock.inventoryId()).orElseThrow();
        assertThat(result.failures()).isEmpty();
        assertThat(inventory.getReservedQuantity()).isEqualTo(BUYER_COUNT);
    }

    // 한 주문의 재고 행을 잠그는 순서가 주문마다 다르면 서로를 기다리다 교착이 난다
    // 두 주문이 같은 두 상품을 반대 순서로 담아도 상품 ID 순으로 잠가서 모두 끝나야 한다
    @Test
    void 같은_상품을_반대_순서로_담은_주문이_동시에_처리돼도_교착_없이_끝난다() throws InterruptedException {
        // given
        stock = fixture.saveStock(10);
        otherStock = fixture.saveStock(10);

        for (int round = 0; round < REPEAT_COUNT; round++) {
            PlacedOrder forward = fixture.saveReservedOrder(stock, otherStock);
            PlacedOrder backward = fixture.saveReservedOrder(otherStock, stock);
            placedOrders.add(forward);
            placedOrders.add(backward);
            AtomicInteger turn = new AtomicInteger();

            // when
            Result result = fixture.runConcurrently(2, () -> orderCommandService.failPayment(
                    turn.getAndIncrement() == 0 ? forward.orderId() : backward.orderId()));

            // then
            assertThat(result.failures()).isEmpty();
            assertThat(result.successCount()).isEqualTo(2);
        }
        assertThat(inventoryRepository.findById(stock.inventoryId()).orElseThrow().getReservedQuantity()).isZero();
        assertThat(inventoryRepository.findById(otherStock.inventoryId()).orElseThrow().getReservedQuantity()).isZero();
    }
}
