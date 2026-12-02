package com.vault.controller;

import com.vault.dto.AgentResponse;
import com.vault.dto.CreateAgentRequest;
import com.vault.exception.ApiCodeException;
import com.vault.service.AgentService;
import com.vault.service.ShopClosingService;
import jakarta.validation.Valid;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/api/v1/agents")
public class AgentController {

    private final AgentService agentService;
    private final ShopClosingService shopClosingService;

    public AgentController(AgentService agentService, ShopClosingService shopClosingService) {
        this.agentService = agentService;
        this.shopClosingService = shopClosingService;
    }

    @GetMapping
    public ResponseEntity<List<AgentResponse>> list() {
        return ResponseEntity.ok(agentService.listAgents());
    }

    @GetMapping("/{agentId}")
    public ResponseEntity<AgentResponse> get(@PathVariable String agentId) {
        return agentService.getAgent(agentId)
            .map(ResponseEntity::ok)
            .orElse(ResponseEntity.notFound().build());
    }

    @PostMapping
    public ResponseEntity<AgentResponse> create(@Valid @RequestBody CreateAgentRequest req) {
        return ResponseEntity.ok(agentService.createAgent(req));
    }

    // path เดิมของ DELETE /shops/{shopId} — กติกาเดียวกัน ไม่งั้นเป็นทางลัดปิดร้านทั้งที่ของยังอยู่กับลูกค้า
    @DeleteMapping("/{agentId}")
    public ResponseEntity<AgentResponse> delete(@PathVariable String agentId) {
        AgentResponse before = agentService.getAgent(agentId)
            .orElseThrow(() -> ApiCodeException.notFound("SHOP_NOT_FOUND", "Agent not found: " + agentId, "shopId"));
        shopClosingService.close(agentId);
        return ResponseEntity.ok(before);
    }
}
