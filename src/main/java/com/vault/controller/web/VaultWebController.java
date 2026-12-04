package com.vault.controller.web;

import com.vault.dto.CreateVaultRequest;
import com.vault.service.BindingService;
import com.vault.service.BookingService;
import com.vault.service.ItemService;
import com.vault.service.VaultClearingService;
import com.vault.service.VaultItemService;
import com.vault.service.VaultService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@Controller
@RequestMapping("/vaults")
public class VaultWebController {

    private static final Logger log = LoggerFactory.getLogger(VaultWebController.class);

    private final VaultService vaultService;
    private final VaultItemService vaultItemService;
    private final ItemService itemService;
    private final BindingService bindingService;
    private final com.vault.service.VaultStatusService vaultStatusService;
    private final com.vault.service.VaultInventoryService vaultInventoryService;
    private final VaultClearingService vaultClearingService;
    private final BookingService bookingService;
    private final com.vault.service.VaultSlotService vaultSlotService;

    public VaultWebController(VaultService vaultService, VaultItemService vaultItemService,
                              ItemService itemService, BindingService bindingService,
                              com.vault.service.VaultStatusService vaultStatusService,
                              com.vault.service.VaultInventoryService vaultInventoryService,
                              VaultClearingService vaultClearingService, BookingService bookingService,
                              com.vault.service.VaultSlotService vaultSlotService) {
        this.vaultSlotService = vaultSlotService;
        this.vaultClearingService = vaultClearingService;
        this.bookingService = bookingService;
        this.vaultInventoryService = vaultInventoryService;
        this.vaultService = vaultService;
        this.vaultItemService = vaultItemService;
        this.itemService = itemService;
        this.bindingService = bindingService;
        this.vaultStatusService = vaultStatusService;
    }

    @GetMapping
    public String list(Model model,
                       @RequestParam(required = false) String search,
                       @RequestParam(required = false) String binding,
                       @RequestHeader(value = "HX-Request", required = false) String htmx) {
        var usageById = bindingService.listVaults(null, null).stream()
                .collect(java.util.stream.Collectors.toMap(v -> v.vaultId(), v -> v));

        var vaults = vaultService.searchVaults(search).stream()
                .filter(v -> usageById.containsKey(v.vaultId()))
                .filter(v -> binding == null || binding.isBlank() || binding.equals(usageById.get(v.vaultId()).usage()))
                .toList();

        model.addAttribute("vaults", vaults);
        model.addAttribute("usageById", usageById);
        model.addAttribute("currentBinding", binding != null ? binding : "");
        return htmx != null ? "vaults/list :: vaults-tbody" : "vaults/list";
    }

    @GetMapping("/{vaultId}")
    public String detail(@PathVariable String vaultId, Model model) {
        return vaultService.getVault(vaultId).map(vault -> {
            var vaultItems = vaultItemService.listByVault(vaultId);
            model.addAttribute("vault", vault);
            model.addAttribute("vaultItems", vaultItems);
            model.addAttribute("boundAgents", bindingService.listByVault(vaultId));
            model.addAttribute("deviceStatus", vaultStatusService.view(vaultId));
            model.addAttribute("usage", bindingService.getVault(vaultId).orElseThrow());
            model.addAttribute("leftovers", vaultClearingService.list(vaultId));
            model.addAttribute("openBookings", bookingService.openBookingsOfVault(vaultId));

            // เฉพาะ item ที่ยังไม่มี active VaultItem เลย — นับกล่องที่ลงทะเบียนไว้แต่ยังไม่เข้าตู้ด้วย
            // ของที่ลงทะเบียนมาแล้วควรเอากล่องนั้นเข้าตู้ ไม่ใช่สร้างกล่องใหม่ซ้อนเข้าไปอีกใบ
            var allBoundItemIds = vaultItemService.listAllActive().stream()
                    .map(vi -> vi.itemId())
                    .collect(java.util.stream.Collectors.toSet());
            var availableItems = itemService.listItems().stream()
                    .filter(i -> !allBoundItemIds.contains(i.itemId()))
                    .toList();
            // ตู้รู้จักกล่องจากแท็ก กล่องที่ไม่มีแท็กตู้ชี้ไม่ได้ — ต้องเห็นตัวเลขนี้ก่อนจะไปงงหน้าตู้
            model.addAttribute("syncableTags", vaultInventoryService.countSyncable(vaultId).orElse(0));
            model.addAttribute("untaggedCopies", vaultItems.stream()
                    .filter(vi -> "ACTIVE".equals(vi.status()))
                    .filter(vi -> vi.rfidTag() == null || vi.rfidTag().isBlank())
                    .count());

            model.addAttribute("allItems", availableItems);
            return "vaults/detail";
        }).orElse("redirect:/vaults");
    }

    // ── VaultItem endpoints ──────────────────────────────────────────────────

    @PostMapping("/{vaultId}/items")
    @ResponseBody
    public ResponseEntity<String> bindItem(
            @PathVariable String vaultId,
            @RequestParam String itemId,
            @RequestParam String serialNumber,
            @RequestParam(required = false) String rfidTag) {
        try {
            vaultItemService.bindItemToVault(vaultId, itemId, serialNumber, rfidTag);
            return ResponseEntity.ok().header("HX-Redirect", "/vaults/" + vaultId).build();
        } catch (Exception e) {
            return ResponseEntity.badRequest().body(e.getMessage());
        }
    }

    @DeleteMapping("/{vaultId}/items/{vaultItemId}")
    @ResponseBody
    public ResponseEntity<Void> unbindItem(
            @PathVariable String vaultId,
            @PathVariable String vaultItemId) {
        try {
            vaultItemService.unbindItem(vaultItemId);
        } catch (Exception e) {
            log.warn("[VAULT] Operation failed vaultItemId={} reason={}", vaultItemId, e.getMessage());
        }
        return ResponseEntity.ok().header("HX-Redirect", "/vaults/" + vaultId).build();
    }

    @PostMapping
    @ResponseBody
    public ResponseEntity<String> create(
            @RequestParam String vaultId,
            @RequestParam String vaultName,
            @RequestParam Integer vaultSlot,
            @RequestParam(required = false) String description) {
        try {
            vaultService.createVault(new CreateVaultRequest(vaultId, vaultName, vaultSlot, description));
            return ResponseEntity.ok().header("HX-Redirect", "/vaults").build();
        } catch (Exception e) {
            return ResponseEntity.badRequest().body(e.getMessage());
        }
    }

    /** เปิดประตูให้เก็บกล่องของร้านเดิม — เฉพาะตู้ที่ไม่มีร้านผูกแล้ว */
    @PostMapping("/{vaultId}/clearing/open-door")
    @ResponseBody
    public ResponseEntity<String> openDoorForClearing(@PathVariable String vaultId) {
        try {
            vaultClearingService.openDoor(vaultId);
            return ResponseEntity.ok("ส่งคำสั่งเปิดประตูแล้ว ปิดประตูภายใน 60 วินาที ถ้าเก็บไม่ทันกดเปิดใหม่ได้");
        } catch (Exception e) {
            return ResponseEntity.status(409).body(e.getMessage());
        }
    }

    /** ยืนยันว่าเก็บกล่องที่เลือกออกจากตู้แล้ว */
    @PostMapping("/{vaultId}/clearing/collect")
    @ResponseBody
    public ResponseEntity<String> collect(@PathVariable String vaultId, @RequestParam List<String> copyIds) {
        try {
            vaultClearingService.collect(vaultId, copyIds);
            return ResponseEntity.ok("ok");
        } catch (Exception e) {
            return ResponseEntity.status(409).body(e.getMessage());
        }
    }

    /** ขอสถานะเดี๋ยวนี้ — ตู้จะตอบกลับทาง topic status ในไม่กี่วินาที ไม่ได้ตอบกลับมาที่คำขอนี้ */
    @PostMapping("/{vaultId}/request-status")
    @ResponseBody
    public ResponseEntity<String> requestStatus(@PathVariable String vaultId) {
        try {
            vaultService.requestStatus(vaultId);
            return ResponseEntity.ok("sent");
        } catch (Exception e) {
            return ResponseEntity.badRequest().body(e.getMessage());
        }
    }

    /**
     * ส่งรายการแท็กทั้งชุดของตู้นี้ไปให้ตู้อีกครั้ง
     *
     * ปกติ sync เองทุกครั้งที่ของในตู้เปลี่ยน · ปุ่มนี้ไว้ซ่อมตอนที่ตู้ offline ไปตอนนั้น
     * แล้วพลาดคำสั่งไป — ตู้ไม่มี ack ให้เรารู้ เลยต้องมีทางสั่งซ้ำด้วยมือ
     */
    @PostMapping("/{vaultId}/sync-inventory")
    @ResponseBody
    public ResponseEntity<String> syncInventory(@PathVariable String vaultId) {
        try {
            var r = vaultInventoryService.syncVault(vaultId);
            if (!r.published()) {
                return ResponseEntity.badRequest().body("ยังไม่ได้ตั้งค่า AWS IoT — คำสั่งไม่ได้ถูกส่งออกไป");
            }
            String msg = "ส่งรายการ " + r.sent() + " แท็กไปให้ตู้แล้ว";
            if (r.skippedNoTag() > 0) msg += " · ข้าม " + r.skippedNoTag() + " กล่องที่ยังไม่ได้แปะแท็ก";
            if (r.skippedBadTag() > 0) msg += " · ข้าม " + r.skippedBadTag() + " กล่องที่แท็กผิดรูปแบบ";
            return ResponseEntity.ok(msg);
        } catch (Exception e) {
            return ResponseEntity.badRequest().body(e.getMessage());
        }
    }

    /** ปลด lockdown จากหน้า vault — ตู้ออกจาก lockdown เองไม่ได้ ต้องสั่งจากที่นี่ */
    @PostMapping("/{vaultId}/clear-lockdown")
    @ResponseBody
    public ResponseEntity<String> clearLockdown(@PathVariable String vaultId,
                                                @RequestParam(required = false) String reason) {
        try {
            vaultService.clearLockdown(vaultId, reason);
            return ResponseEntity.ok().header("HX-Redirect", "/vaults/" + vaultId).build();
        } catch (Exception e) {
            return ResponseEntity.badRequest().body(e.getMessage());
        }
    }

    @PatchMapping("/{vaultId}")
    @ResponseBody
    public ResponseEntity<String> update(
            @PathVariable String vaultId,
            @RequestParam(required = false) String vaultName,
            @RequestParam(required = false) String vaultStatus,
            @RequestParam(required = false) String description,
            @RequestParam(required = false) String thingName,
            @RequestParam(required = false) Integer vaultSlot) {
        try {
            if (vaultSlot != null) vaultSlotService.changeSlots(vaultId, vaultSlot);
            vaultService.updateVault(vaultId, vaultName, vaultStatus, description, thingName);
            return ResponseEntity.ok().header("HX-Redirect", "/vaults/" + vaultId).build();
        } catch (Exception e) {
            return ResponseEntity.badRequest().body(e.getMessage());
        }
    }

    @DeleteMapping("/{vaultId}")
    @ResponseBody
    public ResponseEntity<String> delete(@PathVariable String vaultId,
                                         @RequestParam(defaultValue = "false") boolean force) {
        try {
            vaultClearingService.deleteVault(vaultId, force);
        } catch (Exception e) {
            log.warn("[VAULT] Operation failed vaultId={} reason={}", vaultId, e.getMessage());
            return ResponseEntity.status(409).body(e.getMessage());
        }
        return ResponseEntity.ok("ok");
    }
}
