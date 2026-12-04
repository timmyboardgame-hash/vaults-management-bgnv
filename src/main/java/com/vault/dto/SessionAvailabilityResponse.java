package com.vault.dto;

import java.time.OffsetDateTime;
import java.util.List;

/**
 * บัตรเหมาแต่ละใบของตู้ว่างช่วงไหน — GET /api/v1/vaults/{vaultId}/session-availability
 *
 * แยกตามใบ ไม่ใช่ตามตู้: ตู้หนึ่งมีบัตรได้หลายใบและเปิดหลายรอบพร้อมกันได้
 *
 * @param boundShopId ร้านที่จองตู้นี้ได้ · null = ยังไม่ผูกร้าน ช่วงที่ว่างก็ยังจองไม่ได้
 * @param health      OFFLINE / LOCKDOWN = จองไม่ได้จนกว่าตู้จะกลับมา แม้ช่วงเวลาจะว่าง
 * @param usage       DISABLED = ทีมตู้ปิดไว้ จองไม่ได้ · ค่าเดียวกับ GET /vaults
 * @param from        ต้นช่วงที่คำนวณจริง — ถ้าขอมาเป็นอดีตจะถูกเลื่อนเป็นเวลาปัจจุบัน
 */
public record SessionAvailabilityResponse(
    String vaultId,
    String boundShopId,
    VaultHealth health,
    String usage,
    OffsetDateTime from,
    OffsetDateTime to,
    List<Pass> passes
) {
    /** @param available ช่วงที่จองได้ เรียงตามเวลา · ว่างเปล่า = ใบนี้เต็มทั้งช่วง หรือของรอบก่อนยังคืนไม่ครบ */
    public record Pass(String serialNumber, String itemId, List<Window> available) {}

    public record Window(OffsetDateTime start, OffsetDateTime end) {}
}
