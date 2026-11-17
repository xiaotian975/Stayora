package com.stayora.marketing;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.util.Collections;
import java.util.Map;

@RestController
class DrawController {
    private final DrawService draws;

    DrawController(DrawService draws) {
        this.draws = draws;
    }

    @PostMapping("/orders/{no}/draw")
    public ResponseEntity<DrawService.DrawView> draw(@PathVariable String no, @AuthenticationPrincipal Jwt jwt) {
        DrawService.DrawView result = draws.draw(orderNumber(no), userId(jwt));
        return ResponseEntity.status("PROCESSING".equals(result.result) ? HttpStatus.ACCEPTED : HttpStatus.OK)
                .body(result);
    }

    @GetMapping("/orders/{no}/draw")
    public DrawService.DrawView result(@PathVariable String no, @AuthenticationPrincipal Jwt jwt) {
        return draws.view(orderNumber(no), userId(jwt));
    }

    @PostMapping("/operator/prizes/rebuild")
    public Map<String, Integer> rebuild() {
        return Collections.singletonMap("available", draws.rebuild());
    }

    private String orderNumber(String number) {
        if (!number.matches("[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}")) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "DRAW_ORDER_NOT_FOUND");
        }
        return number;
    }

    private long userId(Jwt jwt) {
        try {
            return Long.parseLong(jwt.getSubject());
        } catch (NumberFormatException failure) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "INVALID_SUBJECT");
        }
    }
}
