package com.vault.dto;

import java.time.LocalDateTime;

public record BindingResponse(
    // key ภายใน — หน้า admin ใช้อยู่ แต่ห้ามออกไปกับ REST API (แอปอ้างอิงด้วยรหัสร้าน/ตู้เท่านั้น)
    @com.fasterxml.jackson.annotation.JsonIgnore String id,
    String agentId,
    String agentName,
    String vaultId,
    String vaultName,
    String status,
    LocalDateTime createdAt
) {}
