package com.sugowslt.paymentcoreapi

import com.sugowslt.paymentcoreapi.controller.dto.CancelPaymentRequest
import com.sugowslt.paymentcoreapi.controller.dto.CreatePaymentRequest
import com.sugowslt.paymentcoreapi.controller.dto.TossPaymentStatusWebhookData
import com.sugowslt.paymentcoreapi.controller.dto.TossPaymentStatusWebhookRequest
import com.sugowslt.paymentcoreapi.entity.Payment
import com.sugowslt.paymentcoreapi.entity.PaymentMethod
import com.sugowslt.paymentcoreapi.entity.PaymentStatus
import com.sugowslt.paymentcoreapi.exception.PaymentNotFoundException
import com.sugowslt.paymentcoreapi.repository.PaymentCancellationRepository
import com.sugowslt.paymentcoreapi.repository.PaymentOutboxEventRepository
import com.sugowslt.paymentcoreapi.repository.PaymentRepository
import com.sugowslt.paymentcoreapi.repository.PaymentSettlementRepository
import com.sugowslt.paymentcoreapi.repository.PaymentWebhookEventRepository
import com.sugowslt.paymentcoreapi.service.PaymentService
import com.sugowslt.paymentcoreapi.service.PaymentWebhookService
import com.sugowslt.paymentcoreapi.settlement.CancellationSettlementRepository
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.TransactionTemplate
import java.math.BigDecimal
import java.util.UUID
import java.util.concurrent.ThreadLocalRandom

@SpringBootTest(properties = ["payment.gateway.provider=local", "payment.idempotency.redis.enabled=false"])
class PaymentLifecycleConsistencyTest(
    @Autowired private val service: PaymentService,
    @Autowired private val webhooks: PaymentWebhookService,
    @Autowired private val receipts: PaymentWebhookEventRepository,
    @Autowired private val outbox: PaymentOutboxEventRepository,
    @Autowired private val payments: PaymentRepository,
    @Autowired private val settlements: PaymentSettlementRepository,
    @Autowired private val cancellations: PaymentCancellationRepository,
    @Autowired private val adjustments: CancellationSettlementRepository,
    @Autowired manager: PlatformTransactionManager,
) {
    private val transaction = TransactionTemplate(manager)
    private val independent = TransactionTemplate(manager).apply {
        propagationBehavior = TransactionDefinition.PROPAGATION_REQUIRES_NEW
    }

    @Test
    fun `soft delete must not overwrite an approval committed after a stale read`() {
        val orderId = nextOrderId()
        val id = create(orderId)
        transaction.executeWithoutResult {
            assertThat(payments.findByIdAndDeletedFalse(id)?.status).isEqualTo(PaymentStatus.PENDING)
            independent.executeWithoutResult { service.approvePayment(id, "approve-$orderId") }
            service.deletePayment(id)
        }

        val deleted = payments.findById(id).orElseThrow()
        assertThat(deleted.deleted).isTrue()
        assertThat(deleted.status).isEqualTo(PaymentStatus.APPROVED)
        assertThat(deleted.approvalIdempotencyKey).isEqualTo("approve-$orderId")
        assertThat(deleted.providerTransactionId).isNotBlank()
        assertThat(settlements.findByPaymentId(id)).isNotNull()
        assertThrows<PaymentNotFoundException> { service.deletePayment(id) }
    }

    @Test
    fun `a cancellation sees the approval committed after the webhook snapshot began`() {
        val orderId = nextOrderId()
        val id = create(orderId)
        val receipt = "snapshot-$orderId"
        transaction.executeWithoutResult {
            // On MySQL REPEATABLE READ the first ordinary SELECT fixes the read view.
            assertThat(receipts.findByTransmissionId(receipt)).isNull()
            independent.executeWithoutResult { service.approvePayment(id, "approve-$orderId") }
            assertThat(cancelByWebhook(orderId, receipt)).isEqualTo("PROCESSED_CANCELED")
        }

        assertReversed(id, receipt)
        assertThat(service.getPayment(id).status).isEqualTo(PaymentStatus.CANCELED)
    }

    @Test
    fun `legacy approval with no settlement records history but does not invent a snapshot`() {
        val payment = payments.save(
            Payment(
                orderId = nextOrderId(),
                idempotencyKey = UUID.randomUUID().toString(),
                amount = BigDecimal("100.00"),
                method = PaymentMethod.CARD,
                status = PaymentStatus.APPROVED,
            ),
        )
        assertThat(cancelByWebhook(payment.orderId, "legacy-${payment.orderId}")).isEqualTo("PROCESSED_CANCELED")
        val cancellation = checkNotNull(cancellations.findByCancellationIdempotencyKey("webhook-legacy-${payment.orderId}"))
        assertThat(cancellation.paymentId).isEqualTo(payment.id)
        assertThat(cancellation.cancelAmount).isEqualByComparingTo("100.00")
        assertThat(settlements.findByPaymentId(payment.id)).isNull()
        assertThat(adjustments.findById(cancellation.id)).isEmpty
    }

    @Test
    fun `replay stays retryable while the order is missing or the payment is pending`() {
        val orderId = nextOrderId()
        val receipt = "early-$orderId"
        val before = webhooks.metrics()
        val ignored = before.copy(totalEvents = before.totalEvents + 1, ignoredEvents = before.ignoredEvents + 1)

        assertThat(cancelByWebhook(orderId, receipt)).isEqualTo("IGNORED")
        assertThat(webhooks.replay(receipt).result).isEqualTo("IGNORED")
        assertThat(receipts.findByTransmissionId(receipt)?.outcome).isEqualTo("IGNORED_PAYMENT_NOT_FOUND")
        assertThat(webhooks.metrics()).isEqualTo(ignored)

        val id = create(orderId)
        assertThat(webhooks.replay(receipt).result).isEqualTo("IGNORED_STATUS")
        assertThat(webhooks.metrics()).isEqualTo(ignored)

        service.approvePayment(id, "approve-$orderId")
        assertThat(webhooks.replay(receipt).result).isEqualTo("REPROCESSED_CANCELED")
        assertThat(webhooks.replay(receipt).result).isEqualTo("ALREADY_PROCESSED")
        assertThat(webhooks.metrics()).isEqualTo(
            before.copy(totalEvents = before.totalEvents + 1, reprocessedEvents = before.reprocessedEvents + 1),
        )
        assertReversed(id, receipt)
    }

    @Test
    fun `a legacy ignored replay is recoverable and a competing replay cannot overwrite success`() {
        val orderId = nextOrderId()
        val receipt = "competing-$orderId"
        val before = webhooks.metrics()
        assertThat(cancelByWebhook(orderId, receipt)).isEqualTo("IGNORED")
        val legacy = checkNotNull(receipts.findByTransmissionId(receipt))
        legacy.outcome = "REPROCESSED_IGNORED_PAYMENT_NOT_FOUND"
        receipts.save(legacy)
        assertThat(webhooks.metrics()).isEqualTo(
            before.copy(totalEvents = before.totalEvents + 1, ignoredEvents = before.ignoredEvents + 1),
        )

        val id = create(orderId)
        service.approvePayment(id, "approve-$orderId")
        transaction.executeWithoutResult {
            // Establish an old read view without caching the receipt in the persistence context.
            receipts.count()
            independent.executeWithoutResult {
                assertThat(webhooks.replay(receipt).result).isEqualTo("REPROCESSED_CANCELED")
            }
            assertThat(webhooks.replay(receipt).result).isEqualTo("ALREADY_PROCESSED")
        }

        assertThat(receipts.findByTransmissionId(receipt)?.outcome).isEqualTo("REPROCESSED_CANCELED")
        assertReversed(id, receipt)
    }

    @Test
    fun `a stale payment key cannot cancel the remaining balance of a different approval`() {
        val orderId = nextOrderId()
        val id = create(orderId)
        service.approvePayment(id, "approve-$orderId")
        val currentKey = checkNotNull(payments.findById(id).orElseThrow().providerTransactionId)
        service.cancelPayment(id, "partial-$orderId", CancelPaymentRequest(cancelAmount = BigDecimal("30.00")))
        val partial = service.getPayment(id)
        val partialCancellation = checkNotNull(cancellations.findByCancellationIdempotencyKey("partial-$orderId"))
        val partialEntry = adjustments.findById(partialCancellation.id).orElseThrow().entry()
        val historyBefore = cancellations.count()
        val adjustmentsBefore = adjustments.count()
        val outboxBefore = outbox.count()

        val stale = "stale-$orderId"
        assertThat(cancelByWebhook(orderId, stale, "previous-$orderId")).isEqualTo("IGNORED_PAYMENT_KEY_MISMATCH")
        assertThat(cancelByWebhook(orderId, stale, currentKey)).isEqualTo("DUPLICATE")
        assertThat(webhooks.replay(stale).result).isEqualTo("IGNORED_PAYMENT_KEY_MISMATCH")
        assertThat(service.getPayment(id)).isEqualTo(partial)
        assertThat(adjustments.findById(partialCancellation.id).orElseThrow().entry()).isEqualTo(partialEntry)
        assertThat(cancellations.count()).isEqualTo(historyBefore)
        assertThat(adjustments.count()).isEqualTo(adjustmentsBefore)
        assertThat(outbox.count()).isEqualTo(outboxBefore)

        val current = "current-$orderId"
        assertThat(cancelByWebhook(orderId, current, currentKey)).isEqualTo("PROCESSED_CANCELED")
        assertThat(cancelByWebhook(orderId, current, currentKey)).isEqualTo("DUPLICATE")
        assertThat(webhooks.replay(current).result).isEqualTo("ALREADY_PROCESSED")
        val last = checkNotNull(cancellations.findByCancellationIdempotencyKey("webhook-$current"))
        assertThat(last.cancelAmount).isEqualByComparingTo("70.00")
        assertThat(adjustments.findById(last.id).orElseThrow().settlementAmount).isEqualByComparingTo("-67.90")
        assertThat(checkNotNull(settlements.findByPaymentId(id)).settlementAmount).isEqualByComparingTo("97.00")
        assertThat(service.getPayment(id).status).isEqualTo(PaymentStatus.CANCELED)
        assertThat(cancellations.count()).isEqualTo(historyBefore + 1)
        assertThat(adjustments.count()).isEqualTo(adjustmentsBefore + 1)
        assertThat(outbox.count()).isEqualTo(outboxBefore + 2)
    }

    @Test
    fun `replay checks the stored webhook key against the approval created after receipt`() {
        val orderId = nextOrderId()
        val receipt = "before-order-$orderId"
        val before = webhooks.metrics()
        assertThat(cancelByWebhook(orderId, receipt, "previous-$orderId")).isEqualTo("IGNORED")
        val id = create(orderId)
        assertThat(webhooks.replay(receipt).result).isEqualTo("IGNORED_STATUS")
        service.approvePayment(id, "approve-$orderId")
        val approved = service.getPayment(id)
        val outboxBefore = outbox.count()

        repeat(2) {
            assertThat(webhooks.replay(receipt).result).isEqualTo("IGNORED_PAYMENT_KEY_MISMATCH")
        }
        assertThat(webhooks.metrics()).isEqualTo(
            before.copy(totalEvents = before.totalEvents + 1, ignoredEvents = before.ignoredEvents + 1),
        )
        assertThat(service.getPayment(id)).isEqualTo(approved)
        assertThat(cancellations.findByCancellationIdempotencyKey("webhook-$receipt")).isNull()
        assertThat(outbox.count()).isEqualTo(outboxBefore)
    }

    private fun assertReversed(id: Long, receipt: String) {
        val cancellation = checkNotNull(cancellations.findByCancellationIdempotencyKey("webhook-$receipt"))
        assertThat(cancellation.paymentId).isEqualTo(id)
        val adjustment = adjustments.findById(cancellation.id)
        assertThat(adjustment).describedAs("adjustment for cancellation %s", cancellation.id).isPresent
        assertThat(adjustment.orElseThrow().settlementAmount).isEqualByComparingTo("-97.00")
    }

    private fun nextOrderId(): Long = ThreadLocalRandom.current().nextLong(100_000L, Long.MAX_VALUE)

    private fun create(orderId: Long): Long = service.createPayment(
        CreatePaymentRequest(orderId, UUID.randomUUID().toString(), BigDecimal("100.00"), PaymentMethod.CARD),
    ).id

    private fun cancelByWebhook(orderId: Long, transmissionId: String, paymentKey: String? = null) =
        webhooks.handleTossPaymentStatusChanged(
            transmissionId,
            TossPaymentStatusWebhookRequest(
                eventType = "PAYMENT_STATUS_CHANGED",
                createdAt = "2026-12-10T10:00:00Z",
                data = TossPaymentStatusWebhookData(
                    paymentKey = paymentKey,
                    orderId = orderId.toString(),
                    status = "CANCELED",
                ),
            ),
        ).result
}
