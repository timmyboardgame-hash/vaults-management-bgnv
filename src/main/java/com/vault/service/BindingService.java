package com.vault.service;

import com.vault.dto.BindingResponse;
import com.vault.dto.UnbindVaultResponse;
import com.vault.dto.VaultUsageResponse;
import com.vault.entity.Agent;
import com.vault.entity.Binding;
import com.vault.entity.Booking;
import com.vault.entity.Vault;
import com.vault.entity.VaultItem;
import com.vault.exception.ApiCodeException;
import com.vault.repository.AgentRepository;
import com.vault.repository.BindingRepository;
import com.vault.repository.BookingRepository;
import com.vault.repository.VaultItemRepository;
import com.vault.repository.VaultRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * ผูก / ถอด ร้านกับตู้ — เป็นเรื่องฝั่ง backend ล้วน ตู้ไม่ต้องรู้ว่าตัวเองสังกัดร้านไหน
 *
 * สัญญา MQTT (doc/mqtt_backend_contract.md) มีคำสั่งถึงตู้ 9 ตัว คือ booking create/cancel/extend,
 * system force_unlock/request_status/clear_lockdown และ inventory sync/write_tag/enqueue
 * ไม่มีคำสั่ง bind หรือ unbind และทั้งเอกสารไม่มีคำว่า agent เลย — payload ของ booking ก็ไม่มีข้อมูลร้าน
 * ถ้าดันส่งไป ตู้จะตอบกลับเป็น error unknown_command (§4.10) โดยไม่ได้อะไรเพิ่ม
 *
 * สิทธิ์การจองถูกบังคับที่ชั้น API อยู่แล้ว: BookingService เช็ก findActiveByAgentAndVault ก่อนทุกครั้ง
 * ร้านที่ไม่ได้ผูกกับตู้จึงจองไม่ผ่านตั้งแต่ต้น ไม่ต้องให้ตู้ช่วยตรวจซ้ำ
 *
 * (เดิมมีหมายเหตุค้างไว้ว่าให้ส่ง BIND_VAULT ซึ่งเป็นของตกค้างจากดีไซน์เดิมที่ใช้ Huawei IoT
 *  ยืนยันแล้วเมื่อ 28 ต.ค. 2569 ว่าตู้ไม่จำเป็นต้องรู้ จึงเอาออก)
 *
 * ตู้ที่ร้านถอดไปแล้วแต่กล่องยังอยู่เป็น CLEARING จนกว่าจะเก็บออก (ดู VaultClearingService)
 *
 * กติกา (ตกลงเมื่อ 1–2 ธ.ค. 2569) — 1 ตู้ผูกได้ 1 ร้าน และห้ามผูกตู้ที่ยังมีกล่องของร้านอื่นค้างอยู่
 * สองข้อนี้ใช้ทั้งแอปและหน้า admin · ตู้ที่ผูกหลายร้านไว้ก่อนมีกติกายังใช้งานต่อได้ แค่ผูกเพิ่มไม่ได้
 */
@Service
public class BindingService {

    private static final Logger log = LoggerFactory.getLogger(BindingService.class);

    private final BindingRepository bindingRepository;
    private final AgentRepository agentRepository;
    private final VaultRepository vaultRepository;
    private final VaultItemRepository vaultItemRepository;
    private final BookingRepository bookingRepository;
    private final BookingService bookingService;
    private final VaultStatusService vaultStatusService;
    private final VaultSlotService vaultSlotService;
    private final List<String> sessionItemIds;

    public BindingService(BindingRepository bindingRepository,
                          AgentRepository agentRepository,
                          VaultRepository vaultRepository,
                          VaultItemRepository vaultItemRepository,
                          BookingRepository bookingRepository,
                          BookingService bookingService,
                          VaultStatusService vaultStatusService,
                          VaultSlotService vaultSlotService,
                          @Value("${session.item-ids:}") List<String> sessionItemIds) {
        this.bindingRepository = bindingRepository;
        this.agentRepository = agentRepository;
        this.vaultRepository = vaultRepository;
        this.vaultItemRepository = vaultItemRepository;
        this.bookingRepository = bookingRepository;
        this.bookingService = bookingService;
        this.vaultStatusService = vaultStatusService;
        this.vaultSlotService = vaultSlotService;
        this.sessionItemIds = sessionItemIds;
    }

    public List<BindingResponse> listByAgent(String agentId) {
        return bindingRepository.findActiveByAgentId(agentId)
                .stream().map(this::toResponse).toList();
    }

    public List<BindingResponse> listByVault(String vaultId) {
        return bindingRepository.findActiveByVaultId(vaultId)
                .stream().map(this::toResponse).toList();
    }

    public List<BindingResponse> listAll() {
        return bindingRepository.findAllByDeletedAtIsNullOrderByCreatedAtDesc()
                .stream().map(this::toResponse).toList();
    }

    @Transactional
    public BindingResponse bindAgentToVault(String agentId, String vaultId) {
        log.info("[BINDING] Binding agent={} to vault={}", agentId, vaultId);

        Agent agent = agentRepository.findByAgentIdAndDeletedAtIsNull(agentId)
                .orElseThrow(() -> new IllegalArgumentException("Agent not found: " + agentId));

        Vault vault = vaultRepository.findByVaultIdAndDeletedAtIsNull(vaultId)
                .orElseThrow(() -> new IllegalArgumentException("Vault not found: " + vaultId));

        // ป้องกัน duplicate binding
        List<Binding> active = activeBindings(vaultId);
        if (active.stream().anyMatch(b -> agentId.equals(b.getAgent().getAgentId()))) {
            throw new IllegalArgumentException("Agent " + agentId + " is already bound to vault " + vaultId);
        }
        return toResponse(bind(agent, vault, active));
    }

    /** ผูกจริง — คนเรียกเช็คแล้วว่าร้านนี้ยังไม่ได้ผูกตู้นี้ */
    private Binding bind(Agent shop, Vault vault, List<Binding> active) {
        String vaultId = vault.getVaultId();
        if (!active.isEmpty()) {
            throw ApiCodeException.conflict("VAULT_ALREADY_BOUND",
                    "Vault " + vaultId + " is already bound to shop " + active.get(0).getAgent().getAgentId(), "vaultId");
        }
        requireNoOtherShopCopies(shop.getAgentId(), vaultId);

        // ร้านที่ถูกลบไม่เคยถอด binding ให้ — ปิดทิ้งตอนนี้ ไม่งั้นถ้าร้านรหัสเดิมถูกสร้างใหม่
        // findActiveByAgentAndVault จะเจอสองแถวแล้วพังทุกครั้งที่จอง
        for (Binding ghost : bindingRepository.findActiveByVaultId(vaultId)) close(ghost);

        Binding binding = new Binding();
        binding.setAgent(shop);
        binding.setVault(vault);
        binding.setStatus("ACTIVE");

        // ไม่ต้องแจ้งตู้ — binding เป็นเรื่องฝั่ง backend ล้วน (ดูหมายเหตุหัวคลาส)
        return bindingRepository.save(binding);
    }

    /** binding ที่ยังมีผล — ไม่นับของร้านที่ถูกลบไปแล้ว ไม่งั้นตู้จะค้างเป็น "ผูกแล้ว" กับร้านที่ไม่มีอยู่ */
    private List<Binding> activeBindings(String vaultId) {
        return bindingRepository.findActiveByVaultId(vaultId).stream()
                .filter(b -> b.getAgent().getDeletedAt() == null)
                .toList();
    }

    /**
     * กล่องของร้านเดิมยังอยู่ในตู้ ร้านใหม่ผูกไม่ได้ — ไม่งั้นร้านใหม่เปิดจองของคนอื่นได้ทันที
     * (booking เช็คแค่ว่าร้านผูกกับตู้ ไม่ได้เช็คว่ากล่องเป็นของร้านไหน)
     *
     * กล่องที่ admin ใส่จากหน้าหลังบ้านไม่มีเจ้าของบันทึกไว้ — ถือเป็นของร้านที่ผูกตู้นี้ล่าสุด
     * ตู้ที่ไม่เคยผูกร้านไหนเลย กล่องไม่มีเจ้าของไม่ขวาง (admin เตรียมของไว้ก่อนส่งมอบตู้)
     * บัตรเหมา session เป็นของประจำตู้ ไม่ใช่ของร้าน ไม่นับ
     */
    private void requireNoOtherShopCopies(String shopId, String vaultId) {
        List<String> foreign = ownedCopies(vaultId).stream()
                .filter(c -> !c.shopId().equals(shopId))
                .map(c -> Objects.toString(c.copy().getSerialNumber(), "(no serial)"))
                .toList();
        if (!foreign.isEmpty()) {
            throw ApiCodeException.conflict("VAULT_HAS_OTHER_SHOP_ITEMS",
                    "Vault " + vaultId + " still holds " + foreign.size() + " copies of another shop: "
                            + String.join(", ", foreign), "vaultId");
        }
    }

    /** กล่องในตู้กับร้านที่เป็นเจ้าของ (บันทึกไว้ หรืออนุมานจากร้านที่ผูกล่าสุด) */
    public record OwnedCopy(VaultItem copy, String shopId) {}

    /**
     * กล่องเกมในตู้ที่รู้ว่าเป็นของร้านไหน — ตัวคำนวณเดียวที่ใช้ทั้งห้ามผูก, สถานะ CLEARING และหน้าเก็บของ
     *
     * กล่องไม่มีเจ้าของที่ใส่เข้ามาหลังร้านล่าสุดถอดตู้ไปแล้ว ไม่นับเป็นของร้านนั้น
     * (admin เตรียมกล่องให้ร้านถัดไป) ไม่งั้นตู้ที่เพิ่งเก็บเสร็จจะกลับไปเป็น CLEARING เอง
     */
    private List<OwnedCopy> ownedCopies(String vaultId) {
        Binding last = bindingRepository.findHistoryByVaultId(vaultId).stream().findFirst().orElse(null);
        return vaultItemRepository.findByVaultId(vaultId).stream()
                .filter(c -> !sessionItemIds.contains(c.getItem().getItemId()))
                .map(c -> {
                    if (c.ownerAgentId() != null) return new OwnedCopy(c, c.ownerAgentId());
                    if (last == null) return null;
                    boolean addedAfter = last.getDeletedAt() != null && c.getCreatedAt() != null
                            && c.getCreatedAt().isAfter(last.getDeletedAt());
                    return addedAfter ? null : new OwnedCopy(c, last.getAgent().getAgentId());
                })
                .filter(Objects::nonNull)
                .toList();
    }

    /** กล่องของร้านเดิมที่ค้างในตู้ซึ่งไม่มีร้านผูกแล้ว · ตู้ที่ยังผูกอยู่คืนลิสต์ว่าง */
    @Transactional(readOnly = true)
    public List<OwnedCopy> leftovers(String vaultId) {
        return activeBindings(vaultId).isEmpty() ? ownedCopies(vaultId) : List.of();
    }

    private void close(Binding binding) {
        binding.setStatus("INACTIVE");
        binding.setDeletedAt(LocalDateTime.now());
        bindingRepository.save(binding);
    }

    // ───────────────────────────── REST API (แอป) ─────────────────────────────

    /** ผูกตู้จากแอป — ผูกอยู่แล้วตอบสำเร็จเหมือนเดิม ส่งซ้ำหลัง timeout ได้ */
    @Transactional
    public VaultUsageResponse bindFromApi(String shopId, String vaultId) {
        Agent shop = requireShop(shopId);
        Vault vault = requireVault(vaultId);
        List<Binding> active = activeBindings(vaultId);
        if (active.stream().noneMatch(b -> shopId.equals(b.getAgent().getAgentId()))) {
            if (active.isEmpty() && !vault.isEnabled()) {
                throw ApiCodeException.conflict("VAULT_DISABLED", "Vault " + vaultId + " is disabled", "vaultId");
            }
            bind(shop, vault, active);
            log.info("[BINDING] Shop {} bound to vault {} (API)", shopId, vaultId);
        }
        return toUsage(vault, shopId);
    }

    /**
     * ถอดตู้จากแอป — ได้เมื่อของคืนครบ · ใบที่ยังไม่มีคนมารับถูกยกเลิกพร้อมถอนสิทธิ์ที่ตู้
     *
     * เช็คของค้างให้ครบก่อนแล้วค่อยยกเลิก — คำสั่งที่ส่งไปตู้แล้วเรียกคืนไม่ได้
     * ไม่ได้ผูกอยู่แล้วตอบสำเร็จ ส่งซ้ำได้
     */
    @Transactional
    public UnbindVaultResponse unbindFromApi(String shopId, String vaultId) {
        requireShop(shopId);
        requireVault(vaultId);
        List<Binding> mine = activeBindings(vaultId).stream()
                .filter(b -> shopId.equals(b.getAgent().getAgentId())).toList();
        if (mine.isEmpty()) return new UnbindVaultResponse(shopId, vaultId, List.of());

        return new UnbindVaultResponse(shopId, vaultId, unbind(mine, shopId, vaultId, false));
    }

    /** ถอดจริง ใช้ร่วมกันทั้งแอป admin และตอนลบตู้ · คืนเลขใบที่ถูกยกเลิก */
    @Transactional
    public List<String> unbind(List<Binding> mine, String shopId, String vaultId, boolean force) {
        List<Booking> open = bookingRepository.findOpenByShopAndVault(shopId, vaultId);
        Set<String> waitingStatuses = Set.of("PENDING", "CONFIRMED");
        List<Booking> waiting = open.stream().filter(b -> waitingStatuses.contains(b.getBookingStatus())).toList();
        if (!force) {
            List<String> out = open.stream()
                    .filter(b -> !waitingStatuses.contains(b.getBookingStatus()))
                    .map(b -> b.getBookingId() + " (" + b.getBookingStatus() + " serial=" + b.getSerialNumber() + ")")
                    .toList();
            if (!out.isEmpty()) {
                throw ApiCodeException.conflict("VAULT_HAS_ITEMS_OUT",
                        "Cannot unbind vault " + vaultId + " while customers hold items: " + String.join(", ", out),
                        "vaultId");
            }
            // มีใบต้องถอนสิทธิ์ที่ตู้ ตู้ต้องรับคำสั่งได้ ไม่งั้น PIN/QR ที่ยกเลิกแล้วยังเปิดตู้ได้
            if (!waiting.isEmpty()) vaultStatusService.requireOnline(vaultId);
        }

        mine.forEach(this::close);
        List<String> cancelled = waiting.stream().map(Booking::getBookingId).toList();
        cancelled.forEach(id -> bookingService.cancelWithReason(id, "Shop unbound from vault " + vaultId));
        log.info("[BINDING] Shop {} unbound from vault {} force={} cancelled={}", shopId, vaultId, force, cancelled);
        return cancelled;
    }

    /** ตู้ทั้งหมดพร้อมสถานะการใช้งานและสุขภาพ · usage / health = null ไม่กรอง */
    @Transactional(readOnly = true)
    public List<VaultUsageResponse> listVaults(String usage, String health) {
        String wanted = usage == null || usage.isBlank() ? null : usage.trim().toUpperCase(Locale.ROOT);
        if (wanted != null && !Set.of("AVAILABLE", "BOUND", "CLEARING", "DISABLED").contains(wanted)) {
            throw ApiCodeException.badRequest("INVALID_USAGE",
                    "Unknown usage: " + usage + " (allowed: AVAILABLE, BOUND, CLEARING, DISABLED)", "usage");
        }
        String wantedHealth = health == null || health.isBlank() ? null : health.trim().toUpperCase(Locale.ROOT);
        if (wantedHealth != null && java.util.Arrays.stream(com.vault.dto.VaultHealth.values())
                .noneMatch(h -> h.name().equals(wantedHealth))) {
            throw ApiCodeException.badRequest("INVALID_HEALTH",
                    "Unknown health: " + health + " (allowed: ONLINE, OFFLINE, LOCKDOWN, UNKNOWN)", "health");
        }
        // โหลด binding ทั้งชุดครั้งเดียว · เรียงใหม่สุดก่อน ตู้ที่ผูกหลายร้าน (ข้อมูลเก่า) แสดงร้านล่าสุด
        Map<String, String> shopByVault = new HashMap<>();
        for (Binding b : bindingRepository.findAllByDeletedAtIsNullOrderByCreatedAtDesc()) {
            if (b.getAgent().getDeletedAt() == null) {
                shopByVault.putIfAbsent(b.getVault().getVaultId(), b.getAgent().getAgentId());
            }
        }
        return vaultRepository.findAllByDeletedAtIsNullOrderByCreatedAtDesc().stream()
                .map(v -> toUsage(v, shopByVault.get(v.getVaultId())))
                .filter(v -> wanted == null || wanted.equals(v.usage()))
                .filter(v -> wantedHealth == null || wantedHealth.equals(v.health().name()))
                .toList();
    }

    @Transactional(readOnly = true)
    public Optional<VaultUsageResponse> getVault(String vaultId) {
        return vaultRepository.findByVaultIdAndDeletedAtIsNull(vaultId)
                .map(v -> toUsage(v, activeBindings(vaultId).stream().findFirst()
                        .map(b -> b.getAgent().getAgentId()).orElse(null)));
    }

    /** ตู้ที่ร้านนี้ผูกอยู่ */
    @Transactional(readOnly = true)
    public List<VaultUsageResponse> listShopVaults(String shopId) {
        requireShop(shopId);
        return bindingRepository.findActiveByAgentId(shopId).stream()
                .filter(b -> b.getAgent().getDeletedAt() == null && b.getVault().getDeletedAt() == null)
                .map(b -> toUsage(b.getVault(), shopId))
                .toList();
    }

    private Agent requireShop(String shopId) {
        return agentRepository.findByAgentIdAndDeletedAtIsNull(shopId)
                .orElseThrow(() -> ApiCodeException.notFound("SHOP_NOT_FOUND", "Shop not found: " + shopId, "shopId"));
    }

    private Vault requireVault(String vaultId) {
        return vaultRepository.findByVaultIdAndDeletedAtIsNull(vaultId)
                .orElseThrow(() -> ApiCodeException.notFound("VAULT_NOT_FOUND", "Vault not found: " + vaultId, "vaultId"));
    }

    /** ตู้ที่ทีมตู้ปิดไว้เป็น DISABLED เสมอ แม้ยังผูกร้านอยู่ — boundShopId ยังบอกว่าเป็นของใคร */
    private VaultUsageResponse toUsage(Vault v, String boundShopId) {
        String usage = !v.isEnabled() ? "DISABLED"
                : boundShopId != null ? "BOUND"
                : leftovers(v.getVaultId()).isEmpty() ? "AVAILABLE" : "CLEARING";
        return new VaultUsageResponse(v.getVaultId(), v.getThingName(), v.getVaultName(), v.getVaultStatus(),
                v.getVaultSlot(), vaultSlotService.used(v.getVaultId()), vaultSlotService.free(v),
                v.getDescription(), usage, boundShopId,
                vaultStatusService.health(v.getVaultId()), v.getCreatedAt());
    }

    /**
     * ถอดจากหน้า admin — กติกาเดียวกับแอป (ของต้องคืนครบ ตู้ต้องรับคำสั่งได้ถ้ามีใบต้องยกเลิก)
     *
     * force = admin ยืนยันว่าจะถอดทั้งที่ไม่ผ่าน (ตู้พัง ของหาย) ใบที่รอรับยังถูกยกเลิกเหมือนกัน
     * ส่วนใบที่ลูกค้าถือของอยู่ปล่อยไว้ตามเดิม จะได้ยังตามของคืนได้
     */
    @Transactional
    public void unbindAgentFromVault(String bindingId, boolean force) {
        Binding binding = bindingRepository.findById(bindingId)
                .orElseThrow(() -> new IllegalArgumentException("Binding not found: " + bindingId));
        log.info("[BINDING] Unbinding {} force={}", bindingId, force);
        unbind(List.of(binding), binding.getAgent().getAgentId(), binding.getVault().getVaultId(), force);
    }

    private BindingResponse toResponse(Binding b) {
        return new BindingResponse(
                b.getId(),
                b.getAgent().getAgentId(),
                b.getAgent().getAgentName(),
                b.getVault().getVaultId(),
                b.getVault().getVaultName(),
                b.getStatus(),
                b.getCreatedAt()
        );
    }
}
