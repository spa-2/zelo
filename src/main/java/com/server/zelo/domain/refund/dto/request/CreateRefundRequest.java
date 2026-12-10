package com.server.zelo.domain.refund.dto.request;

import com.server.zelo.common.exception.BusinessException;
import com.server.zelo.common.exception.ErrorCode;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

// items가 비어 있으면 남은 상품 전부를 환불한다
public record CreateRefundRequest(
        @NotBlank
        @Size(max = 50)
        String reason,

        // List 자체가 비어있다면 전체 환불, 하나라도 있다면 부분환불이고 null이 들어갈 수 없게 막음
        List<@NotNull @Valid RefundItemRequest> items
) {

    public record RefundItemRequest(
            @NotNull
            Long orderItemId,

            @NotNull @Min(1)
            Integer quantity
    ) {
    }

    public Map<Long, Integer> toCancelQuantities() {
        if (items == null) {
            return Map.of();
        }
        return items.stream().collect(Collectors.toMap(
                RefundItemRequest::orderItemId,
                RefundItemRequest::quantity,
                (first, second) -> {
                    throw new BusinessException(ErrorCode.INVALID_INPUT, "한 요청에 같은 주문 상품을 두 번 넣을 수 없습니다.");
                }));
    }
}