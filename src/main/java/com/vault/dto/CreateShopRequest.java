package com.vault.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * POST /api/v1/shops — แอปสร้างร้านด้วยรหัสของแอปเอง
 *
 * @param shopId รหัสร้านของฝั่งแอป ใช้อ้างอิงทุก endpoint หลังจากนี้และเปลี่ยนไม่ได้
 */
public record CreateShopRequest(
    @NotBlank String shopId,
    @NotBlank @Size(max = 255) String shopName,
    @Size(max = 50) String phone,
    @Size(max = 1000) String address,
    @Size(max = 20) String provinceCode,
    @Size(max = 1000) String mapUrl,
    Double latitude,
    Double longitude,
    @Size(max = 1000) String promotion
) {}
