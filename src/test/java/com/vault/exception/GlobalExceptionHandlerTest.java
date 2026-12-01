package com.vault.exception;

import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class GlobalExceptionHandlerTest {

    private final GlobalExceptionHandler handler = new GlobalExceptionHandler();

    /**
     * error ของ booking เดิมตอบ {"error": "..."} — แอปที่อ่าน key นี้อยู่ต้องยังได้ข้อความ
     * พร้อมกับ code ใหม่ที่ใช้ตัดสินใจ
     */
    @Test
    void codedErrorsKeepTheOldErrorKey() {
        ResponseEntity<Map<String, Object>> res = handler.handleApiCode(
                ApiCodeException.conflict("COPY_ALREADY_BOOKED", "Copy already booked: serial=X", "serialNumber"));

        assertThat(res.getStatusCode().value()).isEqualTo(409);
        assertThat(res.getBody()).containsEntry("code", "COPY_ALREADY_BOOKED")
                .containsEntry("message", "Copy already booked: serial=X")
                .containsEntry("error", "Copy already booked: serial=X")
                .containsEntry("field", "serialNumber");
    }
}
