package com.vault.service;

import com.vault.entity.Item;
import com.vault.entity.Vault;
import com.vault.entity.VaultItem;
import com.vault.exception.ApiCodeException;
import com.vault.repository.VaultItemRepository;
import com.vault.repository.VaultRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

/**
 * จำนวนช่องคือเพดานว่าตู้หนึ่งมีกล่องเกมได้กี่ใบ (ตกลงเมื่อ 4 ธ.ค. 2569)
 *
 * นับกล่องที่ลงทะเบียนอยู่กับตู้ รวมใบที่ลูกค้าถืออยู่ (ต้องมีที่ให้คืน) และใบที่รอเก็บออก (ยังกินที่จริง)
 * ไม่นับบัตรเหมา session — เป็นสิทธิ์ ไม่มีของวางในตู้
 *
 * ตู้ที่เกินเพดานอยู่ก่อนแล้วใช้งานต่อได้ปกติ แค่เพิ่มกล่องไม่ได้จนกว่าจะลดลงหรือเพิ่มจำนวนช่อง
 */
@Service
public class VaultSlotService {

    private static final Logger log = LoggerFactory.getLogger(VaultSlotService.class);

    /** กันพิมพ์ผิด เช่น 120 แทน 12 — ไม่ใช่ข้อจำกัดของตู้ ตู้ใหญ่กว่านี้เพิ่มเลขได้เลย */
    public static final int MAX_SLOTS = 100;

    private final VaultItemRepository copies;
    private final VaultRepository vaults;
    private final List<String> sessionItemIds;

    public VaultSlotService(VaultItemRepository copies, VaultRepository vaults,
                            @Value("${session.item-ids:}") List<String> sessionItemIds) {
        this.copies = copies;
        this.vaults = vaults;
        this.sessionItemIds = sessionItemIds;
    }

    public boolean takesASlot(Item item) {
        return !sessionItemIds.contains(item.getItemId());
    }

    public int used(String vaultId) {
        return (int) copies.findByVaultId(vaultId).stream().filter(c -> takesASlot(c.getItem())).count();
    }

    /** เกินเพดานอยู่ = 0 ไม่ใช่ติดลบ */
    public int free(Vault vault) {
        return vault.getVaultSlot() == null ? Integer.MAX_VALUE : Math.max(0, vault.getVaultSlot() - used(vault.getVaultId()));
    }

    /** เรียกก่อนใส่กล่องเข้าตู้ทุกทาง — กล่องที่จะใส่ต้องยังไม่อยู่ในตู้นี้ */
    public void requireRoom(Vault vault, Item item) {
        if (!takesASlot(item) || free(vault) > 0) return;
        throw ApiCodeException.conflict("VAULT_FULL", "Vault " + vault.getVaultId() + " is full: "
                + used(vault.getVaultId()) + " copies in " + vault.getVaultSlot() + " slots", "vaultId");
    }

    /** ตู้แต่ละรุ่นใส่ได้ไม่เท่ากัน จึงรับเลขอะไรก็ได้ในช่วงนี้ ใช้ทั้งตอนสร้างตู้และแก้ตู้ */
    static void requireValid(Integer slots) {
        if (slots == null || slots < 1 || slots > MAX_SLOTS) {
            throw ApiCodeException.badRequest("INVALID_SLOTS", "จำนวนช่องต้องเป็น 1 ถึง " + MAX_SLOTS, "vaultSlot");
        }
    }

    /** แก้จำนวนช่อง — ลดต่ำกว่ากล่องที่มีอยู่ไม่ได้ แต่ตู้ที่เกินอยู่เพิ่มช่องได้แม้ยังไม่พอกับกล่อง */
    @Transactional
    public void changeSlots(String vaultId, int slots) {
        Vault vault = vaults.findByVaultIdAndDeletedAtIsNull(vaultId)
                .orElseThrow(() -> ApiCodeException.notFound("VAULT_NOT_FOUND", "Vault not found: " + vaultId, "vaultId"));
        if (vault.getVaultSlot() != null && vault.getVaultSlot() == slots) return;   // แก้ช่องอื่นของตู้ที่เกินอยู่ต้องยังทำได้
        requireValid(slots);
        int used = used(vaultId);
        boolean reducing = vault.getVaultSlot() == null || slots < vault.getVaultSlot();
        if (reducing && slots < used) {
            throw ApiCodeException.conflict("VAULT_FULL",
                    "Vault " + vaultId + " holds " + used + " copies, cannot reduce to " + slots + " slots", "vaultSlot");
        }
        log.info("[VAULT] vault={} slots {} -> {}", vaultId, vault.getVaultSlot(), slots);
        vault.setVaultSlot(slots);
        vaults.save(vault);
    }
}
