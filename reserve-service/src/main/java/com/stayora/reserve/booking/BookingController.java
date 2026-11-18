package com.stayora.reserve.booking;

import com.stayora.common.traffic.TrafficControl;
import java.util.LinkedHashMap;
import java.util.Map;
import javax.servlet.http.HttpServletResponse;
import org.slf4j.MDC;
import org.springframework.dao.DataAccessException;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.transaction.TransactionException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class BookingController {
    private final BookingService service;
    private final TrafficControl traffic;

    public BookingController(BookingService service, TrafficControl traffic) {
        this.service = service;
        this.traffic = traffic;
    }

    @PostMapping("/reservations")
    public ResponseEntity<?> submit(@AuthenticationPrincipal Jwt jwt,
                                    @RequestHeader(value = "Idempotency-Key", required = false) String key,
                                    @RequestBody BookingInput input) {
        BookingService.Result result = traffic.request(TrafficControl.BOOKING, input.hotelId + ":" + input.roomTypeId,
                () -> service.submit(userId(jwt), key, input));
        if (result.order != null) {
            return ResponseEntity.status(result.httpStatus).body(result.order);
        }
        return resultResponse(key, result, result.httpStatus);
    }

    @GetMapping("/reservation-requests/{key}")
    public ResponseEntity<?> result(@AuthenticationPrincipal Jwt jwt, @PathVariable String key) {
        return resultResponse(key, service.lookup(userId(jwt), key), 200);
    }

    @GetMapping("/orders/{no}")
    public BookingStore.OrderView order(@AuthenticationPrincipal Jwt jwt, @PathVariable String no) {
        return service.order(userId(jwt), no);
    }

    private static ResponseEntity<Map<String, Object>> resultResponse(String key, BookingService.Result result, int status) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("status", result.status);
        if (result.order != null) {
            body.put("orderNo", result.order.orderNo);
        }
        if (result.failureCode != null) {
            body.put("code", result.failureCode);
        }
        if ("PROCESSING".equals(result.status)) {
            String path = "/reservation-requests/" + key;
            body.put("statusUrl", path);
            body.put("traceId", MDC.get("requestId"));
            return ResponseEntity.status(status).header("Location", path).body(body);
        }
        body.put("traceId", MDC.get("requestId"));
        return ResponseEntity.status(status).body(body);
    }

    @ExceptionHandler(BookingFailure.class)
    public ResponseEntity<Map<String, Object>> expected(BookingFailure failure) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", failure.code);
        body.put("traceId", MDC.get("requestId"));
        return ResponseEntity.status(failure.status).body(body);
    }

    @ExceptionHandler({DataAccessException.class, TransactionException.class})
    public ResponseEntity<Map<String, Object>> unavailable(RuntimeException failure) {
        return expected(new BookingFailure(503, "DEPENDENCY_UNAVAILABLE"));
    }

    static long userId(Jwt token) {
        try {
            return Long.parseLong(token.getSubject());
        } catch (NumberFormatException failure) {
            throw new BookingFailure(401, "INVALID_SUBJECT");
        }
    }
}
