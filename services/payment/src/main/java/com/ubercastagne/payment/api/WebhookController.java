package com.ubercastagne.payment.api;

import com.ubercastagne.payment.service.WebhookService;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class WebhookController {

    private final WebhookService webhooks;

    public WebhookController(WebhookService webhooks) {
        this.webhooks = webhooks;
    }

    /** The raw bytes are required: the signature covers the body exactly as it was sent. */
    @PostMapping("/webhooks/provider")
    ResponseEntity<Void> receive(@RequestHeader(name = WebhookService.SIGNATURE_HEADER, required = false) String signature,
            @RequestBody byte[] body) {
        webhooks.receive(signature, body);
        return ResponseEntity.ok().build();
    }
}
