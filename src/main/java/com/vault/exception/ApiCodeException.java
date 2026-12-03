package com.vault.exception;

import org.springframework.http.HttpStatus;

/**
 * error ที่มีรหัสตายตัว — ใช้กับ API ที่แอปภายนอกเรียก
 *
 * แอปฝั่ง boardgame ต้องเขียนเงื่อนไขจาก code ไม่ใช่จากข้อความ
 * เพราะข้อความไทยแก้คำได้ตลอด แต่ code เป็นสัญญา
 *
 * extends IllegalArgumentException — โค้ดเดิมที่ throw/คาดหวัง IllegalArgumentException
 * (หน้า admin, test) ยังทำงานเหมือนเดิมเมื่อเปลี่ยนมาใช้ตัวนี้ ส่วน REST ได้ handler ที่เจาะจงกว่า
 */
public class ApiCodeException extends IllegalArgumentException {

    private final String code;
    private final HttpStatus status;
    private final String field;

    public ApiCodeException(String code, HttpStatus status, String message, String field) {
        super(message);
        this.code = code;
        this.status = status;
        this.field = field;
    }

    public String getCode() { return code; }
    public HttpStatus getStatus() { return status; }
    public String getField() { return field; }

    public static ApiCodeException badRequest(String code, String message, String field) {
        return new ApiCodeException(code, HttpStatus.BAD_REQUEST, message, field);
    }

    public static ApiCodeException notFound(String code, String message, String field) {
        return new ApiCodeException(code, HttpStatus.NOT_FOUND, message, field);
    }

    /** ลองใหม่ภายหลังได้ — ปัญหาอยู่ที่ตู้ตอนนี้ ไม่ใช่ที่ request */
    public static ApiCodeException unavailable(String code, String message, String field) {
        return new ApiCodeException(code, HttpStatus.SERVICE_UNAVAILABLE, message, field);
    }

    public static ApiCodeException conflict(String code, String message, String field) {
        return new ApiCodeException(code, HttpStatus.CONFLICT, message, field);
    }
}
