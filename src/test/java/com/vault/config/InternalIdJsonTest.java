package com.vault.config;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.vault.dto.AgentResponse;
import com.vault.dto.BindingResponse;
import com.vault.dto.VaultResponse;
import org.junit.jupiter.api.Test;
import org.springframework.http.converter.json.Jackson2ObjectMapperBuilder;

import static org.assertj.core.api.Assertions.assertThat;

/** DB id ใช้ได้แค่ในหน้า admin (Thymeleaf อ่านจาก record ตรง ๆ) ห้ามออกไปกับ JSON */
class InternalIdJsonTest {

    private final ObjectMapper mapper = Jackson2ObjectMapperBuilder.json().build();

    @Test
    void agentVaultAndBindingHideTheDatabaseId() {
        AgentResponse agent = new AgentResponse("db-id", "shop-1", "ร้าน", "ENABLE", null, null, null, null, null,
                null, null, null, null, null, null, null, null);
        VaultResponse vault = new VaultResponse("db-id", "vault-1", null, "ตู้", "ENABLE", 8, null, null);
        BindingResponse binding = new BindingResponse("db-id", "shop-1", "ร้าน", "vault-1", "ตู้", "ACTIVE", null);

        assertThat(binding.id()).isEqualTo("db-id");
        for (Object dto : new Object[]{agent, vault, binding}) {
            JsonNode json = mapper.valueToTree(dto);
            assertThat(json.has("id")).as(dto.getClass().getSimpleName()).isFalse();
            assertThat(json.size()).isGreaterThan(5);
        }
    }
}
