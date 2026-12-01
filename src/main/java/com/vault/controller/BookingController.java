package com.vault.controller;

import com.vault.dto.BookingEventResponse;
import com.vault.dto.BookingResponse;
import com.vault.exception.ApiCodeException;
import org.springframework.format.annotation.DateTimeFormat;
import java.time.OffsetDateTime;
import com.vault.dto.CreateBookingRequest;
import com.vault.dto.ExtendBookingRequest;
import com.vault.dto.IotEventRequest;
import com.vault.service.BookingService;
import jakarta.validation.Valid;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/v1")
public class BookingController {

    private static final Logger log = LoggerFactory.getLogger(BookingController.class);

    private final BookingService bookingService;

    @Value("${iot.callback.secret:dev-iot-secret}")
    private String iotCallbackSecret;

    public BookingController(BookingService bookingService) {
        this.bookingService = bookingService;
    }

    // GET /api/v1/bookings?agentId=xxx
    @GetMapping("/bookings")
    public ResponseEntity<List<BookingResponse>> getAllBookings(
        @RequestParam(required = false) String agentId
    ) {
        if (agentId != null) {
            return ResponseEntity.ok(bookingService.getBookingsByAgent(agentId));
        }
        return ResponseEntity.ok(bookingService.getAllBookings());
    }

    // GET /api/v1/bookings/{bookingId} — รวมใบที่ยกเลิกแล้ว
    @GetMapping("/bookings/{bookingId}")
    public ResponseEntity<?> getBooking(@PathVariable String bookingId) {
        return bookingService.getBooking(bookingId)
            .<ResponseEntity<?>>map(ResponseEntity::ok)
            .orElseThrow(() -> ApiCodeException.notFound("BOOKING_NOT_FOUND",
                "Booking not found: " + bookingId, "bookingId"));
    }

    // GET /api/v1/bookings/{bookingId}/events — timeline (ไม่มี PIN)
    @GetMapping("/bookings/{bookingId}/events")
    public ResponseEntity<List<BookingEventResponse>> getBookingEvents(@PathVariable String bookingId) {
        return ResponseEntity.ok(bookingService.getBookingEvents(bookingId));
    }

    // GET /api/v1/shops/{shopId}/bookings?status=ACTIVE,OVERDUE&from=...&to=...
    // status ส่งได้ทั้งแบบคั่นจุลภาคและแบบซ้ำ key · from/to เป็น ISO-8601 พร้อม offset
    @GetMapping("/shops/{shopId}/bookings")
    public ResponseEntity<List<BookingResponse>> getShopBookings(
        @PathVariable String shopId,
        @RequestParam(required = false) List<String> status,
        @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) OffsetDateTime from,
        @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) OffsetDateTime to
    ) {
        return ResponseEntity.ok(bookingService.findShopBookings(shopId, status, from, to));
    }

    // POST /api/v1/shops/{shopId}/bookings
    // path เดิม /agents/{agentId}/bookings คงไว้เป็น alias — caller เก่ายังใช้ได้ระหว่าง migrate
    @PostMapping({"/shops/{shopId}/bookings", "/agents/{shopId}/bookings"})
    public ResponseEntity<BookingResponse> createBooking(
        @PathVariable String shopId,
        @Valid @RequestBody CreateBookingRequest request
    ) {
        return ResponseEntity.status(201).body(bookingService.createBooking(shopId, request));
    }

    // PATCH /api/v1/bookings/{bookingId}/extend
    @PatchMapping("/bookings/{bookingId}/extend")
    public ResponseEntity<BookingResponse> extendBooking(
        @PathVariable String bookingId,
        @RequestBody ExtendBookingRequest request
    ) {
        return ResponseEntity.ok(bookingService.extendBooking(bookingId, request.validUntil()));
    }

    // DELETE /api/v1/bookings/{bookingId}  (soft delete + CANCELLED)
    @DeleteMapping("/bookings/{bookingId}")
    public ResponseEntity<BookingResponse> cancelBooking(@PathVariable String bookingId) {
        return ResponseEntity.ok(bookingService.cancelBookingFromApi(bookingId));
    }

    // PATCH /api/v1/bookings/{bookingId}/iot-event — Lambda callback จาก IoT Rules
    @PatchMapping("/bookings/{bookingId}/iot-event")
    public ResponseEntity<Void> handleIotEvent(
        @PathVariable String bookingId,
        @RequestBody IotEventRequest request,
        @RequestHeader(value = "x-iot-secret", required = false) String secret
    ) {
        if (!iotCallbackSecret.equals(secret)) {
            log.warn("[IoT] Unauthorized iot-event callback for booking={}", bookingId);
            return ResponseEntity.status(401).build();
        }
        bookingService.handleIotEvent(bookingId, request);
        return ResponseEntity.ok().build();
    }
}
