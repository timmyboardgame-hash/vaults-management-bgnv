package com.vault.dto;

import java.util.List;

/** @param cancelledBookingIds ใบที่ยังไม่มีคนมารับ ซึ่งถูกยกเลิกไปพร้อมการถอดตู้ */
public record UnbindVaultResponse(
    String shopId,
    String vaultId,
    List<String> cancelledBookingIds
) {}
