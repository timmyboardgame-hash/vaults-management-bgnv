package com.vault.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * PUT /api/v1/shops/{shopId} — แก้ข้อมูลร้านที่มีอยู่แล้ว (สร้างใช้ POST /api/v1/shops)
 *
 * field ที่ไม่ส่ง (null) = คงค่าเดิม · ส่ง "" = ล้างค่า
 * ไม่ใช้กติกา "ไม่ส่ง = ล้าง" แบบ PUT แท้ ๆ เพราะร้านเดิมมีข้อมูลที่ admin กรอกไว้
 * แอปที่ส่งมาแค่ชื่อจะลบเบอร์กับที่อยู่ทิ้งทั้งหมดโดยไม่รู้ตัว
 */
public record UpdateShopRequest(
    @NotBlank @Size(max = 255) String shopName,
    @Size(max = 50) String phone,
    @Size(max = 1000) String address,
    @Size(max = 20) String provinceCode,
    @Size(max = 1000) String mapUrl,
    Double latitude,
    Double longitude,
    @Size(max = 1000) String promotion
) {}
