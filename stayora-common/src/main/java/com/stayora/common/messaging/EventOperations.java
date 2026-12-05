package com.stayora.common.messaging;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.Map;

@RestController
@ConditionalOnProperty(name = "STAYORA_MQ_ENABLED", havingValue = "true")
@RequestMapping("/operator/events")
class EventOperations {
    private final Outbox outbox;
    private final EventResultReconciler results;

    EventOperations(Outbox outbox, EventResultReconciler results) {
        this.outbox = outbox;
        this.results = results;
    }

    @GetMapping("/results/{id}")
    Object results(@PathVariable String id) { return results.results(id); }

    @PostMapping("/reconcile")
    Object reconcile() { return results.run(); }

    @GetMapping("/aggregate/{id}")
    List<Map<String, Object>> history(@PathVariable String id) {
        return outbox.history(id);
    }

    @GetMapping("/failures/{id}")
    List<Map<String, Object>> failures(@PathVariable String id) {
        return outbox.failures(id);
    }

    @PostMapping("/{id}/replay")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void replay(@PathVariable String id) {
        if (!outbox.replay(id)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "EVENT_NOT_REPLAYABLE");
        }
    }
}
