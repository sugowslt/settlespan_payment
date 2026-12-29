package com.sugowslt.paymentcoreapi.gateway

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.web.client.RestClient
import java.util.function.Supplier

class HttpPaymentGatewayConfigurationTest {
    @EnableConfigurationProperties(HttpPaymentGatewayProperties::class)
    private class GatewayBinding

    private val context = ApplicationContextRunner()
        .withInitializer(ConfigDataApplicationContextInitializer())
        .withUserConfiguration(GatewayBinding::class.java, HttpPaymentGatewayConfiguration::class.java)
        .withBean(RestClient.Builder::class.java, Supplier { RestClient.builder() })
        .withPropertyValues("PAYMENT_GATEWAY_PROVIDER=http")

    @Test
    fun `http gateway requires an explicit HTTPS endpoint`() {
        for (url in listOf("", "http://example.invalid", "https://user@example.invalid")) {
            context.withPropertyValues("PAYMENT_GATEWAY_BASE_URL=$url", "PAYMENT_GATEWAY_SECRET_KEY=test-key")
                .run { app ->
                    assertThat(app.startupFailure).hasRootCauseInstanceOf(IllegalArgumentException::class.java)
                        .hasStackTraceContaining("PAYMENT_GATEWAY_BASE_URL")
                }
        }
    }

    @Test
    fun `http gateway requires a secret`() {
        context.withPropertyValues("PAYMENT_GATEWAY_BASE_URL=https://example.invalid", "PAYMENT_GATEWAY_SECRET_KEY=")
            .run { app ->
                assertThat(app.startupFailure).hasRootCauseInstanceOf(IllegalArgumentException::class.java)
                    .hasStackTraceContaining("PAYMENT_GATEWAY_SECRET_KEY")
            }
    }

    @Test
    fun `explicit endpoint and secret enable the HTTP adapter`() {
        context.withPropertyValues("PAYMENT_GATEWAY_BASE_URL=https://example.invalid", "PAYMENT_GATEWAY_SECRET_KEY=test-key")
            .run { app -> assertThat(app).hasSingleBean(HttpPaymentGateway::class.java) }
    }
}
