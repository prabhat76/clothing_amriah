package com.clothing.ai.payment.service;

import com.clothing.ai.config.AppProperties;
import com.clothing.ai.order.entity.Order;
import com.clothing.ai.order.entity.Order.OrderStatus;
import com.clothing.ai.order.entity.Order.PaymentStatus;
import com.clothing.ai.order.repository.OrderRepository;
import com.clothing.ai.payment.repository.PaymentRepository;
import com.clothing.ai.user.entity.Address;
import com.clothing.ai.user.entity.User;
import com.clothing.ai.user.repository.AddressRepository;
import com.clothing.ai.user.repository.UserRepository;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.assertEquals;

@DataJpaTest
@ActiveProfiles("test")
@Import({PaymentService.class, AppProperties.class})
class PaymentServiceTransactionTest {

    @Autowired private PaymentService paymentService;
    @Autowired private UserRepository userRepository;
    @Autowired private AddressRepository addressRepository;
    @Autowired private OrderRepository orderRepository;
    @Autowired private PaymentRepository paymentRepository;
    @Autowired private EntityManager entityManager;

    @Test
    void createsPaymentInTheSameTransactionAsItsPendingOrder() {
        User user = new User();
        user.setEmail("payment-transaction-test@example.com");
        user = userRepository.saveAndFlush(user);

        Address address = new Address();
        address.setUser(user);
        address.setFullName("Test Buyer");
        address.setLine1("1 Test Street");
        address.setCity("Test City");
        address.setPostalCode("00000");
        address.setCountry("US");
        address = addressRepository.saveAndFlush(address);

        Order order = new Order();
        order.setOrderNumber("TEST-PAYMENT-TRANSACTION");
        order.setUser(user);
        order.setShippingAddress(address);
        order.setBillingAddress(address);
        order.setStatus(OrderStatus.PENDING);
        order.setPaymentStatus(PaymentStatus.PENDING);
        order.setSubtotal(new BigDecimal("12.00"));
        order.setDiscount(BigDecimal.ZERO);
        order.setShippingCost(BigDecimal.ZERO);
        order.setTax(BigDecimal.ZERO);
        order.setTotal(new BigDecimal("12.00"));
        order.setCurrency("USD");
        orderRepository.save(order);

        assertEquals("PENDING_TEST-PAYMENT-TRANSACTION",
                paymentService.createPaymentIntent(order, "COD"));
        entityManager.flush();

        assertEquals(1, paymentRepository.count());
    }
}
