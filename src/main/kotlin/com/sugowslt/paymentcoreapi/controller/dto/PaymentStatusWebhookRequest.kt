package com.sugowslt.paymentcoreapi.controller.dto

import com.fasterxml.jackson.annotation.JsonIgnoreProperties

@JsonIgnoreProperties(ignoreUnknown = true)
data class PaymentStatusWebhookRequest(
    val eventType: String,
    val createdAt: String,
    val data: PaymentStatusWebhookData,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class PaymentStatusWebhookData(
    val paymentKey: String? = null,
    val orderId: String? = null,
    val status: String,
)
