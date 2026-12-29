package com.sugowslt.paymentcoreapi.gateway

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.http.client.SimpleClientHttpRequestFactory
import org.springframework.web.client.RestClient
import java.net.URI

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = ["payment.gateway.provider"], havingValue = "http")
class HttpPaymentGatewayConfiguration {

    @Bean
    fun httpPaymentGateway(
        properties: HttpPaymentGatewayProperties,
        restClientBuilder: RestClient.Builder,
    ): PaymentGateway {
        val endpoint = URI.create(properties.baseUrl)
        require(endpoint.scheme.equals("https", ignoreCase = true) && endpoint.host != null && endpoint.userInfo == null) {
            "PAYMENT_GATEWAY_BASE_URL must be an HTTPS URL without credentials"
        }
        require(properties.secretKey.isNotBlank()) {
            "PAYMENT_GATEWAY_SECRET_KEY must not be blank for the HTTP payment gateway"
        }

        val requestFactory = SimpleClientHttpRequestFactory().apply {
            setConnectTimeout(properties.connectTimeoutMs)
            setReadTimeout(properties.readTimeoutMs)
        }
        val restClient = restClientBuilder
            .baseUrl(properties.baseUrl)
            .requestFactory(requestFactory)
            .defaultHeaders { headers -> headers.setBasicAuth(properties.secretKey, "") }
            .build()

        return HttpPaymentGateway(properties, restClient)
    }
}
