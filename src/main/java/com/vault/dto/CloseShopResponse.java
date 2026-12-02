package com.vault.dto;

import java.util.List;

/**
 * สิ่งที่เกิดขึ้นตอนปิดร้าน
 *
 * @param cancelledBookingIds ใบที่ยังไม่มีคนมารับ ถูกยกเลิก
 * @param unboundVaultIds     ตู้ที่ถูกถอดออกจากร้าน
 * @param copiesLeftInVault   กล่องที่ยังวางอยู่ในตู้จริง ต้องมีคนไปเอาออก แล้วลบด้วย DELETE /game-copies/{serial}
 *                            ก่อนร้านอื่นจะผูกตู้นั้นได้
 */
public record CloseShopResponse(
    String shopId,
    List<String> cancelledBookingIds,
    List<String> unboundVaultIds,
    List<LeftCopy> copiesLeftInVault
) {
    public record LeftCopy(String serialNumber, String vaultId) {}
}
