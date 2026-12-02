package com.vault.controller;

import com.vault.dto.CloseShopResponse;
import com.vault.dto.CreateShopRequest;
import com.vault.dto.ShopResponse;
import com.vault.dto.UnbindVaultResponse;
import com.vault.dto.UpdateShopRequest;
import com.vault.dto.VaultUsageResponse;
import com.vault.service.AgentService;
import com.vault.service.BindingService;
import com.vault.service.ShopClosingService;
import jakarta.validation.Valid;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;

/**
 * ร้านและการผูกตู้ สำหรับแอป — shopId เป็นรหัสที่แอปออกเอง (ภายในระบบเราคือ agentId)
 *
 * สร้างร้านใช้ POST เหมือน endpoint สร้างอื่นของระบบ · แก้ร้าน ผูก และถอดตู้ใช้ PUT/DELETE ส่งซ้ำได้ผลเท่าเดิม
 * booking ของร้านอยู่ใน BookingController · กล่องเกมอยู่ใน GameCopyController
 */
@RestController
@RequestMapping("/api/v1/shops")
public class ShopController {

    private final AgentService agentService;
    private final BindingService bindingService;
    private final ShopClosingService shopClosingService;

    public ShopController(AgentService agentService, BindingService bindingService,
                          ShopClosingService shopClosingService) {
        this.agentService = agentService;
        this.bindingService = bindingService;
        this.shopClosingService = shopClosingService;
    }

    @GetMapping("/{shopId}")
    public ShopResponse get(@PathVariable String shopId) {
        return agentService.getShop(shopId);
    }

    @PostMapping
    public ResponseEntity<ShopResponse> create(@Valid @RequestBody CreateShopRequest req) {
        return ResponseEntity.status(201).body(agentService.createShop(req));
    }

    @PutMapping("/{shopId}")
    public ShopResponse update(@PathVariable String shopId, @Valid @RequestBody UpdateShopRequest req) {
        return agentService.updateShop(shopId, req);
    }

    /** ปิดร้าน — 409 SHOP_HAS_ITEMS_OUT ถ้าลูกค้ายังถือของอยู่ */
    @DeleteMapping("/{shopId}")
    public CloseShopResponse close(@PathVariable String shopId) {
        return shopClosingService.close(shopId);
    }

    @GetMapping("/{shopId}/vaults")
    public List<VaultUsageResponse> vaults(@PathVariable String shopId) {
        return bindingService.listShopVaults(shopId);
    }

    @PutMapping("/{shopId}/vaults/{vaultId}")
    public VaultUsageResponse bind(@PathVariable String shopId, @PathVariable String vaultId) {
        return bindingService.bindFromApi(shopId, vaultId);
    }

    @DeleteMapping("/{shopId}/vaults/{vaultId}")
    public UnbindVaultResponse unbind(@PathVariable String shopId, @PathVariable String vaultId) {
        return bindingService.unbindFromApi(shopId, vaultId);
    }
}
