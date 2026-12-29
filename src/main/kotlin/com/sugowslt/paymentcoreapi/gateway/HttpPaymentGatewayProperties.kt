package com.sugowslt.paymentcoreapi.gateway

import org.springframework.boot.context.properties.ConfigurationProperties

@ConfigurationProperties(prefix = "payment.gateway.http")
data class HttpPaymentGatewayProperties(
    val baseUrl: String = "",
    val secretKey: String = "",
    val connectTimeoutMs: Int = 1_000,
    val readTimeoutMs: Int = 3_000,
    val maxRetries: Int = 1,
)
