package com.sugowslt.paymentcoreapi.controller

import com.sugowslt.paymentcoreapi.controller.dto.PaymentWebhookResponse
import com.sugowslt.paymentcoreapi.controller.dto.PaymentStatusWebhookRequest
import com.sugowslt.paymentcoreapi.service.PaymentWebhookService
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.tags.Tag
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RestController

@RestController
@Tag(name = "Payment Webhooks", description = "결제 상태 웹훅 수신 API")
class PaymentWebhookController(
    private val paymentWebhookService: PaymentWebhookService,
) {

    @PostMapping("\${payment.webhook.path}")
    @Operation(summary = "결제 상태 웹훅 수신", description = "transmission ID 중복을 보정하며 결제 상태 변경을 반영합니다.")
    fun receivePaymentStatusChanged(
        @RequestHeader(name = "\${payment.webhook.transmission-header}", required = false)
        transmissionId: String?,
        @RequestBody request: PaymentStatusWebhookRequest,
    ): ResponseEntity<PaymentWebhookResponse> {
        val result = paymentWebhookService.handlePaymentStatusChanged(transmissionId.orEmpty(), request)
        return ResponseEntity.ok(result)
    }
}
