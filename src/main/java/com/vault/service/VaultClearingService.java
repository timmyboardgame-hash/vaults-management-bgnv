package com.vault.service;

import com.vault.entity.Agent;
import com.vault.entity.Binding;
import com.vault.entity.Booking;
import com.vault.entity.Vault;
import com.vault.entity.VaultItem;
import com.vault.event.VaultInventoryChanged;
import com.vault.exception.ApiCodeException;
import com.vault.repository.AgentRepository;
import com.vault.repository.BindingRepository;
import com.vault.repository.BookingRepository;
import com.vault.repository.VaultItemRepository;
import com.vault.repository.VaultRepository;
import com.vault.service.BindingService.OwnedCopy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * เก็บกล่องของร้านเดิมออกจากตู้ที่ถูกถอดแล้ว และลบตู้ — ทีมตู้ทำจากหน้า admin (ตกลงเมื่อ 4 ธ.ค. 2569)
 *
 * ตู้ไม่รู้เองว่ากล่องไหนถูกหยิบออกตอนเปิดประตูแบบไม่มี booking (force_unlock แจ้งแค่ว่าประตูเปิด)
 * ระบบจึงต้องให้คนยืนยันว่าเก็บกล่องไหนแล้ว · เก็บหมดเมื่อไรตู้กลับเป็น AVAILABLE เอง เพราะ usage คำนวณสด
 */
@Service
public class VaultClearingService {

    private static final Logger log = LoggerFactory.getLogger(VaultClearingService.class);

    private final BindingService bindingService;
    private final BookingService bookingService;
    private final VaultStatusService vaultStatusService;
    private final VaultService vaultService;
    private final VaultRepository vaults;
    private final VaultItemRepository copies;
    private final AgentRepository agents;
    private final BindingRepository bindings;
    private final BookingRepository bookings;
    private final ApplicationEventPublisher events;
    private final List<String> sessionItemIds;

    public VaultClearingService(BindingService bindingService, BookingService bookingService,
                                VaultStatusService vaultStatusService, VaultService vaultService,
                                VaultRepository vaults, VaultItemRepository copies, AgentRepository agents,
                                BindingRepository bindings, BookingRepository bookings,
                                ApplicationEventPublisher events,
                                @Value("${session.item-ids:}") List<String> sessionItemIds) {
        this.bindingService = bindingService;
        this.bookingService = bookingService;
        this.vaultStatusService = vaultStatusService;
        this.vaultService = vaultService;
        this.vaults = vaults;
        this.copies = copies;
        this.agents = agents;
        this.bindings = bindings;
        this.bookings = bookings;
        this.events = events;
        this.sessionItemIds = sessionItemIds;
    }

    /**
     * แถวหนึ่งในหน้าเก็บของ
     *
     * @param withCustomer กล่องไม่ได้อยู่ในตู้ตอนนี้ (ถูกบังคับถอดตู้ทั้งที่ยังไม่คืน) เก็บไม่ได้จนกว่าจะคืน
     * @param shopClosed   ร้านปิดไปแล้ว เก็บแล้วกล่องจะถูกลบออกจากระบบ ไม่ใช่รอเข้าตู้ใหม่
     */
    public record Leftover(String id, String serialNumber, String itemName, String shopId,
                           boolean withCustomer, boolean shopClosed) {}

    @Transactional(readOnly = true)
    public List<Leftover> list(String vaultId) {
        List<OwnedCopy> left = bindingService.leftovers(vaultId);
        Set<String> out = bookingService.copyIdsWithCustomers(vaultId, left.stream().map(OwnedCopy::copy).toList());
        return left.stream()
                .map(c -> new Leftover(c.copy().getId(), c.copy().getSerialNumber(), c.copy().getItem().getItemNameEn(),
                        c.shopId(), out.contains(c.copy().getId()),
                        agents.findByAgentIdAndDeletedAtIsNull(c.shopId()).isEmpty()))
                .toList();
    }

    /**
     * เปิดประตูให้เก็บของ — เฉพาะตู้ที่ไม่มีร้านผูกและมีกล่องค้าง
     * ตู้มีประตูเดียว เปิดแล้วเข้าถึงของทุกกล่อง จึงไม่ใช่ปุ่มเปิดตู้ทั่วไปที่กดกับตู้ที่ร้านใช้งานอยู่ได้
     */
    @Transactional(readOnly = true)
    public void openDoor(String vaultId) {
        requireVault(vaultId);
        List<OwnedCopy> left = requireLeftovers(vaultId);
        vaultStatusService.requireOnline(vaultId);
        vaultService.forceUnlock(vaultId, "collect " + left.size() + " copies left by shop "
                + String.join(", ", new java.util.TreeSet<>(left.stream().map(OwnedCopy::shopId).toList())));
    }

    /**
     * ยืนยันว่าเก็บกล่องเหล่านี้ออกจากตู้แล้ว
     *
     * ร้านยังเปิดอยู่ → กล่องรอเข้าตู้ใหม่ และบันทึกเจ้าของไว้เลย เพราะพอไม่มีตู้แล้วอนุมานเจ้าของไม่ได้อีก
     * ร้านปิดไปแล้ว → ลบกล่องออกจากระบบ (soft delete ประวัติการยืมยังอยู่)
     */
    @Transactional
    public int collect(String vaultId, List<String> copyIds) {
        requireVault(vaultId);
        Map<String, OwnedCopy> left = new LinkedHashMap<>();
        requireLeftovers(vaultId).forEach(c -> left.put(c.copy().getId(), c));
        Set<String> wanted = new HashSet<>(copyIds == null ? List.of() : copyIds);
        if (wanted.isEmpty()) {
            throw ApiCodeException.badRequest("COPIES_REQUIRED", "เลือกกล่องที่เก็บแล้วอย่างน้อยหนึ่งกล่อง", "copyIds");
        }
        if (!left.keySet().containsAll(wanted)) {
            throw ApiCodeException.conflict("COPY_NOT_FOUND", "รายการกล่องในตู้เปลี่ยนไปแล้ว รีเฟรชหน้าแล้วลองใหม่", "copyIds");
        }
        List<OwnedCopy> chosen = wanted.stream().map(left::get).toList();
        Set<String> out = bookingService.copyIdsWithCustomers(vaultId, chosen.stream().map(OwnedCopy::copy).toList());
        if (!out.isEmpty()) {
            throw ApiCodeException.conflict("COPY_HAS_ACTIVE_BOOKING", "กล่องนี้ยังอยู่กับลูกค้า ไม่ได้อยู่ในตู้: "
                    + String.join(", ", out.stream().map(id -> Objects.toString(left.get(id).copy().getSerialNumber())).toList()), "copyIds");
        }

        for (OwnedCopy c : chosen) takeOut(c.copy(), c.shopId());
        // ของออกจากตู้แล้วจริง ตู้ค่อยเลิกรู้จักแท็ก — ส่งครั้งเดียวทั้งชุดหลัง commit
        events.publishEvent(new VaultInventoryChanged(vaultId, "copies-collected"));
        log.info("[CLEARING] vault={} collected={} remaining={}", vaultId, chosen.size(), left.size() - chosen.size());
        return left.size() - chosen.size();
    }

    private void takeOut(VaultItem copy, String shopId) {
        Agent shop = agents.findByAgentIdAndDeletedAtIsNull(shopId).orElse(null);
        if (shop != null) {
            copy.setOwnerAgent(shop);
            copy.setVault(null);
            copy.setSlotId(null);
            copy.setStatus("ACTIVE");
        } else {
            copy.setStatus("INACTIVE");
            copy.setDeletedAt(LocalDateTime.now());
        }
        copies.save(copy);
    }

    /**
     * ลบตู้ออกจากระบบ — ต้องไม่มีร้านผูก ไม่มีใบค้าง และไม่มีกล่องเกมอยู่ในตู้
     *
     * force (admin ยืนยัน เช่น ตู้พังทิ้ง) = ถอดร้าน ยกเลิกใบที่รอรับ และเอากล่องออกจากตู้ให้
     * ใบที่ลูกค้าถือของอยู่ปล่อยไว้ · บัตรเหมาเป็นของประจำตู้ ลบไปพร้อมตู้เสมอ
     */
    @Transactional
    public void deleteVault(String vaultId, boolean force) {
        requireVault(vaultId);
        List<Binding> active = bindings.findActiveByVaultId(vaultId).stream()
                .filter(b -> b.getAgent().getDeletedAt() == null).toList();
        List<Booking> open = bookings.findOpenByVault(vaultId);
        List<VaultItem> inside = copies.findByVaultId(vaultId);
        List<VaultItem> games = inside.stream().filter(c -> !sessionItemIds.contains(c.getItem().getItemId())).toList();

        if (!force) {
            List<String> why = new ArrayList<>();
            if (!active.isEmpty()) why.add("bound to shop " + active.get(0).getAgent().getAgentId());
            if (!open.isEmpty()) why.add(open.size() + " open bookings");
            if (!games.isEmpty()) why.add(games.size() + " game copies inside");
            if (!why.isEmpty()) {
                throw ApiCodeException.conflict("VAULT_IN_USE",
                        "Cannot delete vault " + vaultId + ": " + String.join(", ", why), "vaultId");
            }
        }

        // อนุมานเจ้าของก่อนถอดร้าน — หลังถอดแล้วกล่องที่ไม่มีเจ้าของจะหาที่มาไม่ได้
        Map<String, String> ownerOf = new LinkedHashMap<>();
        String boundShop = active.isEmpty() ? null : active.get(0).getAgent().getAgentId();
        bindingService.leftovers(vaultId).forEach(c -> ownerOf.put(c.copy().getId(), c.shopId()));
        for (VaultItem c : games) {
            if (c.ownerAgentId() != null) ownerOf.put(c.getId(), c.ownerAgentId());
            else if (boundShop != null) ownerOf.put(c.getId(), boundShop);
        }

        for (Binding b : active) bindingService.unbind(List.of(b), b.getAgent().getAgentId(), vaultId, true);
        for (VaultItem c : inside) {
            if (games.contains(c) && ownerOf.containsKey(c.getId())) takeOut(c, ownerOf.get(c.getId()));
            else {
                c.setStatus("INACTIVE");
                c.setDeletedAt(LocalDateTime.now());
                copies.save(c);
            }
        }
        vaultService.deleteVault(vaultId);
        log.warn("[VAULT] Deleted vault={} force={} unbound={} copiesInside={}", vaultId, force, active.size(), inside.size());
    }

    private Vault requireVault(String vaultId) {
        return vaults.findByVaultIdAndDeletedAtIsNull(vaultId)
                .orElseThrow(() -> ApiCodeException.notFound("VAULT_NOT_FOUND", "Vault not found: " + vaultId, "vaultId"));
    }

    private List<OwnedCopy> requireLeftovers(String vaultId) {
        List<OwnedCopy> left = bindingService.leftovers(vaultId);
        if (left.isEmpty()) {
            throw ApiCodeException.conflict("NOTHING_TO_CLEAR",
                    "ตู้ " + vaultId + " ไม่มีกล่องค้าง หรือยังมีร้านผูกอยู่", "vaultId");
        }
        return left;
    }
}
