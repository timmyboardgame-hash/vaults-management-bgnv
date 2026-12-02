package com.vault.controller;

import com.vault.dto.SessionAvailabilityResponse;
import com.vault.service.SessionAvailabilityService;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.OffsetDateTime;

@RestController
public class SessionAvailabilityController {

    private final SessionAvailabilityService service;

    public SessionAvailabilityController(SessionAvailabilityService service) {
        this.service = service;
    }

    // GET /api/v1/vaults/{vaultId}/session-availability?from=&to= — from/to เป็น ISO-8601 พร้อม offset
    @GetMapping("/api/v1/vaults/{vaultId}/session-availability")
    public SessionAvailabilityResponse find(
            @PathVariable String vaultId,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) OffsetDateTime from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) OffsetDateTime to) {
        return service.find(vaultId, from, to);
    }
}
