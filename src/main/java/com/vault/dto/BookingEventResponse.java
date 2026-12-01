package com.vault.dto;

import java.time.OffsetDateTime;

/**
 * หนึ่งแถวใน timeline ของ booking — GET /api/v1/bookings/{bookingId}/events
 *
 * @param status     สถานะที่เข้า (PENDING, CONFIRMED, ACTIVE, …) หรือเหตุการณ์ที่ไม่เปลี่ยนสถานะ
 *                   เช่น MOVE:PICKED_UP / MOVE:RETURNED (หยิบคืนระหว่าง session), ANOMALY:&lt;type&gt;,
 *                   LATE_EVENT:&lt;event&gt;, END_ACK
 * @param note       รายละเอียดเพิ่มเติม · ไม่มี PIN
 * @param occurredAt เวลาที่เกิด (+07:00)
 */
public record BookingEventResponse(
    String status,
    String note,
    OffsetDateTime occurredAt
) {}
