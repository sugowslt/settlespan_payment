package com.sugowslt.paymentcoreapi.repository

import com.sugowslt.paymentcoreapi.entity.PaymentWebhookEvent
import jakarta.persistence.LockModeType
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Lock
import org.springframework.data.jpa.repository.Query
import org.springframework.stereotype.Repository

@Repository
interface PaymentWebhookEventRepository : JpaRepository<PaymentWebhookEvent, Long> {
    fun findByTransmissionId(transmissionId: String): PaymentWebhookEvent?

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    fun findLockedByTransmissionId(transmissionId: String): PaymentWebhookEvent?

    @Query("select e.outcome as outcome, count(e) as total from PaymentWebhookEvent e group by e.outcome")
    fun countByOutcome(): List<WebhookOutcomeCount>
}

interface WebhookOutcomeCount {
    val outcome: String
    val total: Long
}
