package com.sugowslt.paymentcoreapi.gateway

import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.annotation.JsonInclude
import org.springframework.http.MediaType
import org.springframework.web.client.ResourceAccessException
import org.springframework.web.client.RestClient
import org.springframework.web.client.RestClientResponseException

class HttpPaymentGateway(
    properties: HttpPaymentGatewayProperties,
    private val restClient: RestClient,
) : PaymentGateway {

    private val maxRetries = properties.maxRetries.coerceIn(0, 3)

    override fun approve(request: PaymentGatewayApprovalRequest): PaymentGatewayApprovalResult {
        val paymentKey = request.paymentKey?.takeUnless { it.isBlank() }
            ?: throw PaymentGatewayRequestException("Payment-Key header is required for the payment gateway")

        var retryCount = 0
        while (true) {
            try {
                val response = restClient.post()
                    .uri("/v1/payments/confirm")
                    .contentType(MediaType.APPLICATION_JSON)
                    .header("Idempotency-Key", request.approvalIdempotencyKey)
                    .body(
                        ProviderConfirmRequest(
                            paymentKey = paymentKey,
                            orderId = request.orderId.toString(),
                            amount = request.amount,
                        ),
                    )
                    .retrieve()
                    .body(ProviderConfirmResponse::class.java)
                    ?: throw PaymentGatewayUnavailableException("Payment gateway returned an empty response")

                if (response.status != "DONE") {
                    throw PaymentGatewayRejectedException(
                        "Payment gateway did not complete payment. status=${response.status}",
                    )
                }

                return PaymentGatewayApprovalResult(response.paymentKey)
            } catch (ex: PaymentGatewayRejectedException) {
                throw ex
            } catch (ex: PaymentGatewayRequestException) {
                throw ex
            } catch (ex: RestClientResponseException) {
                if (ex.statusCode.is4xxClientError) {
                    throw PaymentGatewayRejectedException("Payment gateway rejected payment: ${ex.statusCode.value()}")
                }
                if (retryCount >= maxRetries) {
                    throw PaymentGatewayUnavailableException(
                        "Payment gateway server error after retries: ${ex.statusCode.value()}",
                        ex,
                    )
                }
                retryCount++
            } catch (ex: ResourceAccessException) {
                if (retryCount >= maxRetries) {
                    throw PaymentGatewayUnavailableException("Payment gateway request timed out after retries", ex)
                }
                retryCount++
            }
        }
    }

    override fun cancel(request: PaymentGatewayCancellationRequest): PaymentGatewayCancellationResult {
        val paymentKey = request.providerTransactionId?.trim()?.takeUnless { it.isNullOrBlank() }
            ?: throw PaymentGatewayRequestException("provider transaction id is required for provider cancellation")
        val cancelReason = request.cancelReason.trim()
        if (cancelReason.isBlank()) {
            throw PaymentGatewayRequestException("cancel reason is required for provider cancellation")
        }

        var retryCount = 0
        while (true) {
            try {
                val response = restClient.post()
                    .uri("/v1/payments/{paymentKey}/cancel", paymentKey)
                    .contentType(MediaType.APPLICATION_JSON)
                    .header("Idempotency-Key", request.cancellationIdempotencyKey)
                    .body(
                        ProviderCancelRequest(
                            cancelReason = cancelReason,
                            cancelAmount = request.cancelAmount,
                        ),
                    )
                    .retrieve()
                    .body(ProviderCancelResponse::class.java)
                    ?: throw PaymentGatewayUnavailableException("Payment gateway returned an empty cancellation response")

                return PaymentGatewayCancellationResult(
                    providerCancellationId = response.cancels?.lastOrNull()?.transactionKey,
                )
            } catch (ex: PaymentGatewayRejectedException) {
                throw ex
            } catch (ex: PaymentGatewayRequestException) {
                throw ex
            } catch (ex: RestClientResponseException) {
                if (ex.statusCode.is4xxClientError) {
                    throw PaymentGatewayRejectedException("Payment gateway rejected cancellation: ${ex.statusCode.value()}")
                }
                if (retryCount >= maxRetries) {
                    throw PaymentGatewayUnavailableException(
                        "Payment gateway cancellation failed after retries: ${ex.statusCode.value()}",
                        ex,
                    )
                }
                retryCount++
            } catch (ex: ResourceAccessException) {
                if (retryCount >= maxRetries) {
                    throw PaymentGatewayUnavailableException("Payment gateway cancellation timed out after retries", ex)
                }
                retryCount++
            }
        }
    }

    private data class ProviderConfirmRequest(
        val paymentKey: String,
        val orderId: String,
        val amount: java.math.BigDecimal,
    )

    private data class ProviderConfirmResponse(
        val paymentKey: String,
        val status: String,
        @JsonProperty("approvedAt") val approvedAt: String? = null,
    )

    @JsonInclude(JsonInclude.Include.NON_NULL)
    private data class ProviderCancelRequest(
        val cancelReason: String,
        val cancelAmount: java.math.BigDecimal? = null,
    )

    private data class ProviderCancelResponse(
        val paymentKey: String? = null,
        val status: String? = null,
        val cancels: List<ProviderCancel>? = null,
    )

    private data class ProviderCancel(
        val transactionKey: String? = null,
    )
}
