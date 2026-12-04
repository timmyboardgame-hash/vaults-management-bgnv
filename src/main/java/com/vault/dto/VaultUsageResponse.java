package com.vault.dto;

import java.time.LocalDateTime;

/**
 * ตู้พร้อมสถานะการใช้งาน — field เดิมของ GET /vaults ยังอยู่ครบ (ยกเว้น DB id)
 *
 * usage คนละแกนกับสุขภาพตู้ (online/offline): ตู้ที่ว่างอาจดับอยู่ก็ได้
 *
 * @param usage       AVAILABLE = ว่าง ผูกได้ · BOUND = ผูกแล้ว · CLEARING = ไม่มีร้านผูกแล้วแต่กล่องของร้านเดิมยังอยู่
 *                    ร้านอื่นผูกไม่ได้จนกว่าจะเก็บออก (ร้านเดิมผูกกลับได้) · DISABLED = ทีมตู้ปิดไว้ ผูกและจองไม่ได้
 * @param boundShopId ร้านที่ผูกอยู่ · null ถ้าไม่มี
 * @param health      ONLINE · OFFLINE (จองไม่ได้) · LOCKDOWN (จองไม่ได้) · UNKNOWN = ยังไม่เคยรายงาน
 */
public record VaultUsageResponse(
    String vaultId,
    String thingName,
    String vaultName,
    String vaultStatus,
    Integer vaultSlot,
    String description,
    String usage,
    String boundShopId,
    VaultHealth health,
    LocalDateTime createdAt
) {}
