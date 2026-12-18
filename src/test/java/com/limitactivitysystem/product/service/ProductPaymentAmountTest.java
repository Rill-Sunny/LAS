package com.limitactivitysystem.product.service;

import com.limitactivitysystem.product.exception.ProductException;
import com.limitactivitysystem.product.model.ProductOrder;
import com.limitactivitysystem.product.model.ProductOrderItem;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;

import static org.assertj.core.api.Assertions.*;

class ProductPaymentAmountTest {
    @Test void comparesNumericValuesAndRejectsDuplicatesAndRoundingLoss() {
        var order = new ProductOrder();
        order.setOrderId(1L);
        order.setTotalAmount(new BigDecimal("19.9"));
        var item = new ProductOrderItem();
        item.setOrderId(1L);
        item.setProductId(2L);
        item.setSkuId(3L);
        item.setActivityIdSnapshot(4L);
        item.setQuantity(2);
        item.setUnitPrice(new BigDecimal("9.950"));
        assertThat(ProductPaymentTransactionService.validateItems(order, List.of(item))).containsEntry(3L, item);
        order.setTotalAmount(new BigDecimal("39.80"));
        assertThatThrownBy(() -> ProductPaymentTransactionService.validateItems(order, List.of(item, item)))
                .isInstanceOf(ProductException.class);
        order.setTotalAmount(new BigDecimal("19.901"));
        assertThatThrownBy(() -> ProductPaymentTransactionService.validateItems(order, List.of(item)))
                .isInstanceOf(ProductException.class);
    }
}
