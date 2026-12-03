package com.vault.service;

import com.vault.dto.CloseShopResponse;
import com.vault.dto.CloseShopResponse.LeftCopy;
import com.vault.entity.Agent;
import com.vault.entity.Binding;
import com.vault.entity.Booking;
import com.vault.entity.VaultItem;
import com.vault.exception.ApiCodeException;
import com.vault.repository.AgentRepository;
import com.vault.repository.BindingRepository;
import com.vault.repository.BookingRepository;
import com.vault.repository.VaultItemRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * ปิดร้านจาก API — ได้เมื่อของคืนครบเท่านั้น (ตกลงเมื่อ 1 ธ.ค. 2569)
 *
 * เดิม DELETE /agents/{id} แค่ตั้ง deleted_at: ใบจองค้าง PIN ยังเปิดตู้ได้ ตู้ยังผูกกับร้านที่ไม่มีแล้ว
 * หน้า admin ยังลบร้านแบบเดิม (AgentService.deleteAgent) ไว้ใช้ตอนต้องปิดทั้งที่ของยังไม่ครบ
 */
@Service
public class ShopClosingService {

    private static final Logger log = LoggerFactory.getLogger(ShopClosingService.class);

    private final AgentRepository agents;
    private final BindingRepository bindings;
    private final BookingRepository bookings;
    private final VaultItemRepository copies;
    private final BookingService bookingService;
    private final VaultStatusService vaultStatusService;
    private final List<String> sessionItemIds;

    public ShopClosingService(AgentRepository agents, BindingRepository bindings, BookingRepository bookings,
                              VaultItemRepository copies, BookingService bookingService,
                              VaultStatusService vaultStatusService,
                              @Value("${session.item-ids:}") List<String> sessionItemIds) {
        this.agents = agents;
        this.bindings = bindings;
        this.bookings = bookings;
        this.copies = copies;
        this.bookingService = bookingService;
        this.vaultStatusService = vaultStatusService;
        this.sessionItemIds = sessionItemIds;
    }

    @Transactional
    public CloseShopResponse close(String shopId) {
        Agent shop = agents.findByAgentIdAndDeletedAtIsNull(shopId)
                .orElseThrow(() -> ApiCodeException.notFound("SHOP_NOT_FOUND", "Shop not found: " + shopId, "shopId"));

        // เช็คให้ครบก่อนแตะอะไร — คำสั่งยกเลิกที่ส่งไปตู้แล้วเรียกคืนไม่ได้
        List<Booking> open = bookings.findOpenByShop(shopId);
        List<String> out = open.stream()
                .filter(b -> !Set.of("PENDING", "CONFIRMED").contains(b.getBookingStatus()))
                .map(b -> b.getBookingId() + " (" + b.getBookingStatus() + " serial=" + b.getSerialNumber() + ")")
                .toList();
        if (!out.isEmpty()) {
            throw ApiCodeException.conflict("SHOP_HAS_ITEMS_OUT",
                    "Cannot close shop " + shopId + " while customers hold items: " + String.join(", ", out), "shopId");
        }

        // ทุกตู้ที่มีใบต้องถอนสิทธิ์ ต้องรับคำสั่งได้ก่อน — เช็คให้ครบทุกตู้ก่อนส่งคำสั่งแรก
        open.stream().filter(b -> b.getVault() != null).map(b -> b.getVault().getVaultId()).distinct()
                .forEach(vaultStatusService::requireOnline);

        List<Binding> active = bindings.findActiveByAgentId(shopId);
        List<String> vaultIds = active.stream().map(b -> b.getVault().getVaultId()).distinct().toList();
        List<LeftCopy> left = deactivateCopies(shopId, vaultIds);

        for (Binding b : active) {
            b.setStatus("INACTIVE");
            b.setDeletedAt(LocalDateTime.now());
            bindings.save(b);
        }
        shop.setDeletedAt(LocalDateTime.now());
        agents.save(shop);

        List<String> cancelled = open.stream().map(Booking::getBookingId).toList();
        cancelled.forEach(id -> bookingService.cancelWithReason(id, "Shop closed"));

        log.info("[SHOP] Closed shop={} cancelled={} unbound={} copiesLeft={}", shopId, cancelled, vaultIds, left.size());
        return new CloseShopResponse(shopId, cancelled, vaultIds, left);
    }

    /**
     * กล่องของร้านจองไม่ได้อีก — คืนรายการที่ยังวางอยู่ในตู้จริงให้คนไปเก็บ
     *
     * รวมกล่องไม่มีเจ้าของในตู้ที่ร้านผูกอยู่ (admin ใส่จากหน้าหลังบ้าน) แต่ไม่แตะของร้านอื่นและบัตรเหมาประจำตู้
     * ตู้ที่ผูกร้านอื่นร่วมอยู่ (ข้อมูลเก่า) กล่องไม่มีเจ้าของบอกไม่ได้ว่าเป็นของใคร จึงไม่แตะ
     *
     * ไม่สั่ง sync รายการแท็กไปตู้ตรงนี้ — กล่องยังอยู่ในตู้ ถ้าตู้ลืมแท็กไปก่อน คนที่มาเก็บของแตะแล้วตู้จะล็อกตัวเอง
     * ตู้จะได้รายการใหม่ตอนลบกล่องออกจากระบบ
     */
    private List<LeftCopy> deactivateCopies(String shopId, List<String> vaultIds) {
        Map<String, VaultItem> mine = new LinkedHashMap<>();
        copies.findByOwner(shopId).stream().filter(this::isGameCopy).forEach(c -> mine.put(c.getId(), c));
        for (String vaultId : vaultIds) {
            boolean shared = bindings.findActiveByVaultId(vaultId).stream()
                    .anyMatch(b -> b.getAgent().getDeletedAt() == null && !shopId.equals(b.getAgent().getAgentId()));
            if (shared) continue;
            copies.findByVaultId(vaultId).stream()
                    .filter(c -> c.getOwnerAgent() == null && isGameCopy(c))
                    .forEach(c -> mine.put(c.getId(), c));
        }
        mine.values().forEach(c -> {
            c.setStatus("INACTIVE");
            copies.save(c);
        });
        return mine.values().stream()
                .filter(VaultItem::isInVault)
                .map(c -> new LeftCopy(c.getSerialNumber(), c.getVault().getVaultId()))
                .toList();
    }

    /** บัตรเหมาเป็นของประจำตู้ แม้ร้านจะเป็นคนลงทะเบียน — ร้านถัดไปต้องใช้ต่อได้ */
    private boolean isGameCopy(VaultItem c) {
        return !sessionItemIds.contains(c.getItem().getItemId());
    }
}
