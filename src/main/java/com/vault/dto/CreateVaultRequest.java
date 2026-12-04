package com.vault.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;

public record CreateVaultRequest(
    @NotBlank String vaultId,
    @NotBlank String vaultName,
    @NotNull Integer vaultSlot,    // 1 ถึง VaultSlotService.MAX_SLOTS
    String description
) {}
