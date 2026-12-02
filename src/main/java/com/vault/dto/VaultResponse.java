package com.vault.dto;

import java.time.LocalDateTime;

public record VaultResponse(
    // key ภายใน — หน้า admin ใช้อยู่ แต่ห้ามออกไปกับ REST API (แอปอ้างอิงด้วยรหัสร้าน/ตู้เท่านั้น)
    @com.fasterxml.jackson.annotation.JsonIgnore String id,
    String vaultId,
    String thingName,
    String vaultName,
    String vaultStatus,
    Integer vaultSlot,
    String description,
    LocalDateTime createdAt
) {}
