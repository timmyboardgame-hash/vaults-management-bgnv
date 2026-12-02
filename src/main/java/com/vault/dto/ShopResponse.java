package com.vault.dto;

import java.time.OffsetDateTime;

/** ร้านในมุมของแอป — shopId คือรหัสที่แอปเป็นคนออก ไม่มี DB id */
public record ShopResponse(
    String shopId,
    String shopName,
    String status,
    String phone,
    String address,
    String provinceCode,
    String mapUrl,
    Double latitude,
    Double longitude,
    String promotion,
    OffsetDateTime createdAt
) {}
