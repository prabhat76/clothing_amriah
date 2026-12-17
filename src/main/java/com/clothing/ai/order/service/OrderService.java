package com.clothing.ai.order.service;

import com.clothing.ai.cart.dto.CartDtos.CartResponse;
import com.clothing.ai.cart.service.CartService;
import com.clothing.ai.catalog.entity.ProductVariant;
import com.clothing.ai.catalog.repository.ProductVariantRepository;
import com.clothing.ai.common.exception.*;
import com.clothing.ai.common.response.PageResponse;
import com.clothing.ai.notification.service.NotificationService;
import com.clothing.ai.order.dto.OrderDtos.*;
import com.clothing.ai.order.entity.Order;
import com.clothing.ai.order.entity.Order.OrderStatus;
import com.clothing.ai.order.entity.Order.PaymentStatus;
import com.clothing.ai.order.entity.OrderItem;
import com.clothing.ai.order.repository.OrderRepository;
import com.clothing.ai.payment.service.PaymentService;
import com.clothing.ai.user.entity.Address;
import com.clothing.ai.user.entity.User;
import com.clothing.ai.user.repository.AddressRepository;
import com.clothing.ai.user.repository.UserRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.UUID;

@Service
@RequiredArgsConstructor
@Slf4j
public class OrderService {

    private final OrderRepository orderRepository;
    private final UserRepository userRepository;
    private final AddressRepository addressRepository;
    private final ProductVariantRepository variantRepository;
    private final CartService cartService;
    private final PaymentService paymentService;
    private final NotificationService notificationService;

    @Transactional(noRollbackFor = {BadRequestException.class, ForbiddenException.class})
    public OrderResponse checkout(UUID userId, CheckoutRequest req) {
        User user = userRepository.findById(userId).orElseThrow(() -> new ResourceNotFoundException("User","id",userId));
        Address shipping = addressRepository.findById(req.shippingAddressId())
                .orElseThrow(() -> new ResourceNotFoundException("Address","id",req.shippingAddressId()));
        if (!shipping.getUser().getId().equals(userId)) throw new ForbiddenException("Not your address");
        Address billing = req.billingAddressId() != null ? addressRepository.findById(req.billingAddressId()).orElse(shipping) : shipping;

        CartResponse cart = cartService.getOrCreateCart(userId);
        if (cart.items().isEmpty()) throw new BadRequestException("Cart is empty");

        // Resolve all variants first — throw BadRequestException for missing/invalid IDs
        // so the transaction doesn't get poisoned by NoSuchElementException
        java.util.Map<UUID, ProductVariant> variantMap = new java.util.LinkedHashMap<>();
        for (var i : cart.items()) {
            ProductVariant v = variantRepository.findById(i.variantId())
                    .orElseThrow(() -> new BadRequestException(
                            "Variant not found: " + i.variantId() + " — cart may contain stale items, please refresh"));
            if (!v.isActive() || !v.getProduct().isActive())
                throw new BadRequestException("A product variant in your cart is no longer available.");
            if (v.getStockQuantity() < i.quantity())
                throw new BadRequestException("Insufficient stock for SKU " + v.getSku());
            variantMap.put(i.variantId(), v);
        }

        Order order = Order.builder()
                .orderNumber(generateOrderNumber())
                .user(user).shippingAddress(shipping).billingAddress(billing)
                .status(OrderStatus.PENDING).paymentStatus(PaymentStatus.PENDING)
                .subtotal(cart.subtotal()).discount(cart.discount()).shippingCost(cart.shipping())
                .tax(cart.tax()).total(cart.total()).currency("USD")
                .couponCode(req.couponCode()).notes(req.notes())
                .build();

        for (var ci : cart.items()) {
            ProductVariant v = variantMap.get(ci.variantId());
            OrderItem item = OrderItem.builder()
                    .order(order).variant(v)
                    .productName(ci.productName()).size(ci.size()).color(ci.color()).sku(ci.sku())
                    .imageUrl(ci.imageUrl()).unitPrice(ci.unitPrice())
                    .quantity(ci.quantity()).lineTotal(ci.lineTotal())
                    .build();
            order.getItems().add(item);
            v.setStockQuantity(v.getStockQuantity() - ci.quantity());
        }

        order = orderRepository.save(order);

        // Payment runs in REQUIRES_NEW — its failure never marks this transaction rollback-only
        String paymentToken = null;
        try {
            paymentToken = paymentService.createPaymentIntent(order, req.paymentMethod());
            order.setPaymentStatus(PaymentStatus.AUTHORIZED);
            orderRepository.save(order);
        } catch (Exception e) {
            String method = req.paymentMethod() != null ? req.paymentMethod().toUpperCase() : "";
            // COD/offline methods: silently proceed without a token
            // Online methods (PAYPAL, STRIPE): propagate the failure — don't place the order silently
            if (method.equals("COD") || method.equals("APPLE_PAY") || method.equals("GOOGLE_PAY")) {
                log.warn("Payment init failed for {} (continuing): {}", method, e.getMessage());
            } else {
                // Roll back stock and order — re-throw as 400 so frontend shows the error
                log.warn("Payment init failed for {} — aborting checkout: {}", method, e.getMessage());
                throw new BadRequestException("Payment failed: " + e.getMessage());
            }
        }

        cartService.clearCart(userId);
        notificationService.sendOrderConfirmation(order);
        return toResponse(order, paymentToken);
    }

    @Transactional(readOnly = true)
    public PageResponse<OrderResponse> myOrders(UUID userId, int page, int size) {
        List<Order> all = orderRepository.findByUserIdFetched(userId);
        int total = all.size();
        int totalPages = size > 0 ? (int) Math.ceil((double) total / size) : 1;
        int from = Math.min(page * size, total);
        int to = Math.min(from + size, total);
        List<OrderResponse> content = all.subList(from, to).stream()
                .map(o -> toResponse(o, null)).toList();
        return new PageResponse<>(content, page, size, total, totalPages, page == 0, to >= total);
    }

    @Transactional(readOnly = true)
    public OrderResponse getByNumber(String orderNumber) {
        Order o = orderRepository.findByOrderNumber(orderNumber).orElseThrow(() -> new ResourceNotFoundException("Order","number",orderNumber));
        return toResponse(o, null);
    }

    @Transactional
    public OrderResponse cancel(UUID userId, String orderNumber) {
        Order o = orderRepository.findByOrderNumber(orderNumber).orElseThrow(() -> new ResourceNotFoundException("Order","number",orderNumber));
        if (!o.getUser().getId().equals(userId)) throw new ForbiddenException("Not your order");
        if (o.getStatus() == OrderStatus.SHIPPED || o.getStatus() == OrderStatus.DELIVERED)
            throw new BadRequestException("Order cannot be cancelled in status " + o.getStatus());
        o.setStatus(OrderStatus.CANCELLED);
        o.setCancelledAt(Instant.now());
        // restore stock
        for (OrderItem item : o.getItems()) {
            ProductVariant v = item.getVariant();
            v.setStockQuantity(v.getStockQuantity() + item.getQuantity());
        }
        return toResponse(o, null);
    }

    @Transactional
    public OrderResponse updateStatus(String orderNumber, String status, String tracking, String carrier) {
        Order o = orderRepository.findByOrderNumber(orderNumber)
                .orElseThrow(() -> new ResourceNotFoundException("Order","number",orderNumber));
        OrderStatus newStatus = OrderStatus.valueOf(status.toUpperCase());
        o.setStatus(newStatus);
        if (newStatus == OrderStatus.SHIPPED) {
            o.setShippedAt(Instant.now());
            if (tracking != null) o.setTrackingNumber(tracking);
            if (carrier != null) o.setShippingCarrier(carrier);
        } else if (newStatus == OrderStatus.DELIVERED) {
            o.setDeliveredAt(Instant.now());
        } else if (newStatus == OrderStatus.CONFIRMED) {
            o.setPaymentStatus(PaymentStatus.PAID);
        } else if (newStatus == OrderStatus.CANCELLED) {
            o.setCancelledAt(Instant.now());
        }
        notificationService.sendOrderStatusUpdate(o);
        return toResponse(o, null);
    }

    @Transactional(readOnly = true)
    public List<OrderResponse> findByStatus(OrderStatus status) {
        return orderRepository.findByStatusFetched(status).stream()
                .map(o -> toResponse(o, null)).toList();
    }

    @Transactional(readOnly = true)
    public PageResponse<OrderResponse> findByStatusPaged(OrderStatus status, int page, int size) {
        return PageResponse.from(
                orderRepository.findByStatus(status, PageRequest.of(page, size)), o -> toResponse(o, null));
    }

    @Transactional(readOnly = true)
    public OrderTrackingResponse trackOrder(UUID userId, String orderNumber) {
        Order o = orderRepository.findByOrderNumber(orderNumber)
                .orElseThrow(() -> new ResourceNotFoundException("Order","number",orderNumber));
        if (!o.getUser().getId().equals(userId)) throw new ForbiddenException("Not your order");
        return new OrderTrackingResponse(
                o.getOrderNumber(), o.getStatus().name(),
                o.getTrackingNumber(), o.getShippingCarrier(),
                o.getShippedAt(), o.getDeliveredAt(), null);
    }

    private String generateOrderNumber() {
        String ts = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMddHHmmss"));
        return "CL-" + ts + "-" + (int)(Math.random() * 9000 + 1000);
    }

    public OrderResponse toResponse(Order o, String paymentToken) {
        List<OrderItemResponse> items = o.getItems().stream().map(i -> new OrderItemResponse(
                i.getId(), i.getVariant().getId(), i.getVariant().getProduct().getId(),
                i.getProductName(), i.getSize(), i.getColor(), i.getSku(), i.getImageUrl(),
                i.getUnitPrice(), i.getQuantity(), i.getLineTotal()
        )).toList();
        Address a = o.getShippingAddress();
        AddressSnapshot addr = a == null ? null : new AddressSnapshot(a.getFullName(), a.getPhone(),
                a.getLine1(), a.getLine2(), a.getCity(), a.getStateProvince(), a.getPostalCode(), a.getCountry());
        return new OrderResponse(o.getId(), o.getOrderNumber(), o.getStatus().name(), o.getPaymentStatus().name(),
                items, addr, o.getSubtotal(), o.getDiscount(), o.getShippingCost(), o.getTax(),
                o.getTotal(), o.getCurrency(), o.getTrackingNumber(), o.getShippingCarrier(),
                o.getCreatedAt(), o.getShippedAt(), o.getDeliveredAt(), o.getCancelledAt(), paymentToken);
    }
}
