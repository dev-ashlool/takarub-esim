package com.takarub.esim.commerce.application.usecase;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import com.takarub.esim.commerce.application.command.HandlePaymentNotificationCommand;
import com.takarub.esim.commerce.application.port.PaymentVerifier;
import com.takarub.esim.commerce.application.port.VerifiedPaymentOutcome;
import com.takarub.esim.commerce.application.port.VerifiedPaymentResult;
import com.takarub.esim.commerce.application.result.PaymentVerificationDisposition;
import com.takarub.esim.commerce.application.result.PaymentVerificationView;
import com.takarub.esim.commerce.domain.cart.CartId;
import com.takarub.esim.commerce.domain.cart.CartStatus;
import com.takarub.esim.commerce.domain.fulfillment.FulfillmentId;
import com.takarub.esim.commerce.domain.fulfillment.FulfillmentWork;
import com.takarub.esim.commerce.domain.fulfillment.FulfillmentWorkRepository;
import com.takarub.esim.commerce.domain.order.CheckoutRequestId;
import com.takarub.esim.commerce.domain.order.Order;
import com.takarub.esim.commerce.domain.order.OrderId;
import com.takarub.esim.commerce.domain.order.OrderItemSnapshot;
import com.takarub.esim.commerce.domain.order.OrderRepository;
import com.takarub.esim.commerce.domain.payment.PaymentAttempt;
import com.takarub.esim.commerce.domain.payment.PaymentAttemptRepository;
import com.takarub.esim.commerce.infrastructure.persistence.adapter.FulfillmentWorkRepositoryAdapter;
import com.takarub.esim.commerce.infrastructure.persistence.adapter.OrderRepositoryAdapter;
import com.takarub.esim.commerce.infrastructure.persistence.adapter.PaymentAttemptRepositoryAdapter;
import com.takarub.esim.commerce.infrastructure.persistence.entity.CartJpaEntity;
import com.takarub.esim.commerce.infrastructure.persistence.mapper.FulfillmentWorkPersistenceMapper;
import com.takarub.esim.commerce.infrastructure.persistence.mapper.OrderPersistenceMapper;
import com.takarub.esim.commerce.infrastructure.persistence.mapper.PaymentAttemptPersistenceMapper;
import com.takarub.esim.identity.application.port.TransactionRunner;
import com.takarub.esim.identity.domain.user.Role;
import com.takarub.esim.identity.domain.user.UserId;
import com.takarub.esim.identity.domain.user.UserStatus;
import com.takarub.esim.identity.infrastructure.persistence.SpringTransactionRunner;
import com.takarub.esim.identity.infrastructure.persistence.entity.UserJpaEntity;
import com.takarub.esim.identity.shared.id.UuidIdGenerator;
import com.takarub.esim.identity.shared.time.ClockProvider;
import com.takarub.esim.identity.shared.time.SystemClockProvider;
import com.takarub.esim.supplier.domain.model.DataUnit;
import com.takarub.esim.supplier.domain.model.LocationType;

import jakarta.persistence.EntityManager;

/**
 * One delivery per order, proven on a real MySQL 8 with the real migrations: payment-service may send the same
 * "payment succeeded" twice, also at the same moment. Needs Docker.
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Transactional(propagation = Propagation.NOT_SUPPORTED) // each notification needs its own, committed transaction
@Testcontainers
@Import({
        PaymentAttemptRepositoryAdapter.class, PaymentAttemptPersistenceMapper.class,
        OrderRepositoryAdapter.class, OrderPersistenceMapper.class,
        FulfillmentWorkRepositoryAdapter.class, FulfillmentWorkPersistenceMapper.class,
        SpringTransactionRunner.class
})
class PaymentNotificationOneDeliveryMySqlTest {

    @Container
    static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.0")
            // Same collation as the CREATE DATABASE line in the README; V18 fails on MySQL's default one.
            .withCommand("--character-set-server=utf8mb4", "--collation-server=utf8mb4_unicode_ci");

    @DynamicPropertySource
    static void realMySql(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", MYSQL::getJdbcUrl);
        registry.add("spring.datasource.username", MYSQL::getUsername);
        registry.add("spring.datasource.password", MYSQL::getPassword);
        registry.add("spring.datasource.driver-class-name", () -> "com.mysql.cj.jdbc.Driver");
    }

    @Autowired
    private PaymentAttemptRepository attempts;
    @Autowired
    private OrderRepository orders;
    @Autowired
    private FulfillmentWorkRepository works;
    @Autowired
    private TransactionRunner transactions;
    @Autowired
    private EntityManager entityManager;
    @Autowired
    private JdbcTemplate jdbc;

    private final UuidIdGenerator ids = new UuidIdGenerator();
    private final ClockProvider clock = new SystemClockProvider(Clock.systemUTC());

    @Test
    void twoNotificationsAtTheSameMomentCreateOneDelivery() throws Exception {
        PaymentAttempt attempt = orderWaitingForPayment();
        // Both transactions stop here after reading "not paid yet", so they always overlap.
        CyclicBarrier bothHaveRead = new CyclicBarrier(2);
        HandlePaymentNotificationUseCase racing = useCase(new WaitBeforeSave(works, bothHaveRead));

        ExecutorService pool = Executors.newFixedThreadPool(2);
        List<Future<PaymentVerificationView>> calls = new ArrayList<>();
        for (int i = 0; i < 2; i++) {
            calls.add(pool.submit(() -> racing.execute(notification(attempt))));
        }
        int applied = 0;
        for (Future<PaymentVerificationView> call : calls) {
            try {
                assertThat(call.get(60, TimeUnit.SECONDS).disposition())
                        .isEqualTo(PaymentVerificationDisposition.APPLIED);
                applied++;
            } catch (ExecutionException refusedByTheDatabase) {
                // UNIQUE (order_id), or the deadlock MySQL may report instead: this transaction rolled back
            }
        }
        pool.shutdown();

        assertThat(applied).isEqualTo(1);
        assertOneDelivery(attempt);

        // payment-service sends the refused one again
        assertThat(useCase(works).execute(notification(attempt)).disposition())
                .isEqualTo(PaymentVerificationDisposition.IDEMPOTENT);
        assertOneDelivery(attempt);
    }

    private void assertOneDelivery(PaymentAttempt attempt) {
        String orderId = attempt.orderId().value().toString();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM fulfillment_works WHERE order_id = ?", Integer.class,
                orderId)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT status FROM orders WHERE id = ?", String.class, orderId))
                .isEqualTo("PAID");
    }

    private HandlePaymentNotificationUseCase useCase(FulfillmentWorkRepository fulfillmentWorks) {
        PaymentVerifier paid = request -> new VerifiedPaymentResult(VerifiedPaymentOutcome.SUCCEEDED,
                request.expectedAmount(), request.expectedCurrency(), null, null);
        return new HandlePaymentNotificationUseCase(transactions, attempts, orders, fulfillmentWorks, paid, ids, clock);
    }

    private static HandlePaymentNotificationCommand notification(PaymentAttempt attempt) {
        return new HandlePaymentNotificationCommand(attempt.id().value().toString(), "payment.succeeded");
    }

    private PaymentAttempt orderWaitingForPayment() {
        return transactions.execute(() -> {
            String userId = UUID.randomUUID().toString();
            String cartId = UUID.randomUUID().toString();
            Instant now = clock.now();
            entityManager.persist(new UserJpaEntity(userId, "pay-" + userId + "@example.com", "$2a$10$hash",
                    UserStatus.ACTIVE, EnumSet.of(Role.CUSTOMER), now, now));
            entityManager.flush();
            entityManager.persist(new CartJpaEntity(cartId, userId, CartStatus.CHECKED_OUT, now, now));
            entityManager.flush();
            Order order = Order.create(ids, clock, CartId.of(cartId), UserId.of(userId),
                    CheckoutRequestId.of(UUID.randomUUID().toString()), List.of(new OrderItemSnapshot("pkg-1", "TR",
                            "تركيا", "Turkey", LocationType.COUNTRY, 5, DataUnit.GB, 7, new BigDecimal("12.50"), "USD",
                            1, "LIKE_CARD", "5653", new BigDecimal("4.7100"), "USD")));
            order.startPayment(clock);
            orders.save(order);
            entityManager.flush();
            return attempts.save(PaymentAttempt.create(ids, clock, order.id(), order.totalAmount(), order.currency()));
        });
    }

    /** The real repository, but {@code save} waits until the other notification is about to save too. */
    private record WaitBeforeSave(FulfillmentWorkRepository real, CyclicBarrier barrier)
            implements FulfillmentWorkRepository {

        @Override
        public FulfillmentWork save(FulfillmentWork work) {
            try {
                barrier.await(30, TimeUnit.SECONDS);
            } catch (Exception e) {
                throw new IllegalStateException("the two notifications did not overlap", e);
            }
            return real.save(work);
        }

        @Override
        public Optional<FulfillmentWork> findByOrderId(OrderId orderId) {
            return real.findByOrderId(orderId);
        }

        @Override
        public Optional<FulfillmentWork> findById(FulfillmentId id) {
            return real.findById(id);
        }

        @Override
        public Optional<FulfillmentWork> claimNextPending(ClockProvider clock) {
            return real.claimNextPending(clock);
        }

        @Override
        public List<FulfillmentId> findStaleProcessingIds(Instant claimedBefore, int limit) {
            return real.findStaleProcessingIds(claimedBefore, limit);
        }

        @Override
        public Optional<FulfillmentWork> tryMarkStaleProcessingUnknown(FulfillmentId id, Instant claimedBefore,
                ClockProvider clock) {
            return real.tryMarkStaleProcessingUnknown(id, claimedBefore, clock);
        }
    }
}
