package com.vault.service;

import com.vault.dto.BookingResponse;
import com.vault.dto.CreateBookingRequest;
import com.vault.dto.IotEventRequest;
import com.vault.entity.Agent;
import com.vault.entity.Booking;
import com.vault.entity.BookingStatusEvent;
import com.vault.entity.Item;
import com.vault.entity.VaultItem;
import com.vault.exception.ApiCodeException;
import com.vault.repository.AgentRepository;
import com.vault.repository.BindingRepository;
import com.vault.repository.BookingRepository;
import com.vault.repository.BookingStatusEventRepository;
import com.vault.repository.VaultItemRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.security.SecureRandom;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;



@Service
public class BookingService {

    private static final Logger log = LoggerFactory.getLogger(BookingService.class);
    private static final ZoneId BANGKOK = ZoneId.of("Asia/Bangkok");
    private static final ZoneOffset BANGKOK_OFFSET = ZoneOffset.ofHours(7);

    // anomaly ที่เป็น "สถานะต่อเนื่อง" — device ส่งย้ำทุก heartbeat (ทุก 15 นาที) ตราบใดที่ยังไม่คลี่คลาย
    // บันทึกซ้ำทุกครั้งจะทำให้ timeline บวม (ค้าง 1 วัน ≈ 96 rows) จึงเขียนเฉพาะครั้งแรกของช่วงนั้น
    // ส่วน wrong_tag / force_unlock / lockdown_cleared เป็นเหตุการณ์รายครั้ง — เก็บทุกครั้งตามเดิม
    private static final java.util.Set<String> CONTINUOUS_ANOMALIES =
        java.util.Set.of("late_return", "lockdown_triggered");

    /** ใบที่จบแล้ว — ห้าม event หรือคำสั่งใดเปลี่ยนต่อ */
    private static final java.util.Set<String> TERMINAL_STATUSES =
        java.util.Set.of("RETURNED", "CANCELLED", "FAILED", "EXPIRED");

    /** สถานะที่แอปกรองได้ใน GET /shops/{shopId}/bookings */
    public static final java.util.Set<String> ALL_STATUSES = java.util.Set.of(
        "PENDING", "CONFIRMED", "ACTIVE", "OVERDUE", "RETURNED", "CANCELLED", "FAILED", "EXPIRED");

    private final BookingRepository            bookingRepository;
    private final BookingStatusEventRepository bookingStatusEventRepository;
    private final AgentRepository      agentRepository;
    private final VaultItemRepository  vaultItemRepository;
    private final BindingRepository    bindingRepository;
    private final AwsIotService        awsIotService;
    private final BookingIdGenerator   bookingIdGenerator;
    private final VaultStatusService   vaultStatusService;

    // itemId พิเศษสำหรับ session booking — จองช่วงเวลา หยิบ/เปลี่ยนเกมไหนก็ได้จนหมดเวลา
    // booking ที่ชี้ item เหล่านี้จะไม่จบเมื่อคืนของ — จบเมื่อหมดเวลา (SessionBookingScheduler) หรือ cancel
    private final List<String> sessionItemIds;

    public BookingService(BookingRepository   bookingRepository,
                          BookingStatusEventRepository bookingStatusEventRepository,
                          AgentRepository     agentRepository,
                          VaultItemRepository vaultItemRepository,
                          BindingRepository   bindingRepository,
                          AwsIotService       awsIotService,
                          BookingIdGenerator  bookingIdGenerator,
                          VaultStatusService  vaultStatusService,
                          @org.springframework.beans.factory.annotation.Value("${session.item-ids:}") List<String> sessionItemIds) {
        this.bookingRepository   = bookingRepository;
        this.bookingStatusEventRepository = bookingStatusEventRepository;
        this.agentRepository     = agentRepository;
        this.vaultItemRepository = vaultItemRepository;
        this.bindingRepository   = bindingRepository;
        this.awsIotService       = awsIotService;
        this.bookingIdGenerator  = bookingIdGenerator;
        this.vaultStatusService  = vaultStatusService;
        this.sessionItemIds      = sessionItemIds;
    }

    /** booking นี้เป็น session booking (จองช่วงเวลา) หรือไม่ — ดูจาก itemId ที่ config ไว้ */
    public boolean isSessionBooking(Booking booking) {
        return booking.getItem() != null && sessionItemIds.contains(booking.getItem().getItemId());
    }

    /** บันทึก timeline event ของการเปลี่ยนสถานะ booking — ใช้สำหรับ booking-monitor detail page */
    private void recordStatusEvent(Booking booking, String status, String note) {
        BookingStatusEvent event = new BookingStatusEvent();
        event.setBooking(booking);
        event.setStatus(status);
        event.setNote(note);
        bookingStatusEventRepository.save(event);
    }

    public List<BookingResponse> getAllBookings() {
        return toResponses(bookingRepository.findAllByDeletedAtIsNullOrderByCreatedAtDesc());
    }

    public List<BookingResponse> getBookingsByAgent(String agentId) {
        return toResponses(bookingRepository.findByAgentBusinessId(agentId));
    }

    /**
     * booking ของร้าน กรองตามสถานะและช่วงเวลา — ให้แอปดึงไปแสดงหรือ poll สถานะ
     *
     * ช่วงเวลานับใบที่ "ทับ" กับช่วงที่ขอ (เริ่มก่อน to และจบหลัง from)
     * ไม่ใช่เฉพาะใบที่เริ่มในช่วง — ไม่งั้นใบข้ามคืนหายจากหน้า "วันนี้"
     * รวมใบที่ยกเลิกแล้วด้วย (ถูก soft-delete) แอปต้องเห็นว่าใบที่ตัวเองสร้างจบลงอย่างไร
     */
    public List<BookingResponse> findShopBookings(String shopId, java.util.Collection<String> statuses,
                                                  java.time.OffsetDateTime from, java.time.OffsetDateTime to) {
        agentRepository.findByAgentIdAndDeletedAtIsNull(shopId)
            .orElseThrow(() -> ApiCodeException.notFound("SHOP_NOT_FOUND", "Shop not found: " + shopId, "shopId"));

        java.util.Set<String> wanted = new java.util.LinkedHashSet<>();
        if (statuses != null) {
            for (String s : statuses) {
                if (s == null || s.isBlank()) continue;
                String up = s.trim().toUpperCase(java.util.Locale.ROOT);
                if (!ALL_STATUSES.contains(up)) {
                    throw ApiCodeException.badRequest("INVALID_STATUS",
                        "Unknown booking status: " + s + " (allowed: " + String.join(", ", new java.util.TreeSet<>(ALL_STATUSES)) + ")",
                        "status");
                }
                wanted.add(up);
            }
        }

        // ไม่ส่งมา = ไม่จำกัด · ใช้ค่าสุดขอบแทน null เพราะ JPQL เทียบ null กับเวลาไม่ได้ตรงไปตรงมา
        LocalDateTime fromLdt = from != null ? toBangkok(from) : LocalDateTime.of(1970, 1, 1, 0, 0);
        LocalDateTime toLdt   = to   != null ? toBangkok(to)   : LocalDateTime.of(9999, 12, 31, 0, 0);
        if (!toLdt.isAfter(fromLdt)) {
            throw ApiCodeException.badRequest("INVALID_TIME_WINDOW",
                "'to' must be after 'from': from=" + from + " to=" + to, "to");
        }

        return toResponses(bookingRepository.findShopBookings(
            shopId, wanted.isEmpty(), wanted.isEmpty() ? List.of("-") : List.copyOf(wanted), fromLdt, toLdt));
    }

    /**
     * timeline ของ booking ให้แอปดูว่าเกิดอะไรขึ้นเมื่อไร
     * ตัด PIN ออกจาก note — ตอนสร้างใบเราบันทึก "PIN: xxxx" ไว้ให้ admin ดู แต่ไม่ควรวิ่งออกไปกับ API นี้
     */
    public List<com.vault.dto.BookingEventResponse> getBookingEvents(String bookingId) {
        Booking booking = latestIncludingDeleted(bookingId).orElseThrow(() -> bookingNotFound(bookingId));
        return bookingStatusEventRepository.findByBookingIdOrderByOccurredAtAsc(booking.getId()).stream()
            .map(e -> new com.vault.dto.BookingEventResponse(
                e.getStatus(), publicNote(e.getNote()), toOffset(e.getOccurredAt())))
            .toList();
    }

    static String publicNote(String note) {
        if (note == null) return null;
        return note.startsWith("PIN:") ? null : note;
    }

    private Optional<Booking> latestIncludingDeleted(String bookingId) {
        return bookingRepository.findAllByBookingIdIncludingDeleted(bookingId).stream().findFirst();
    }

    private static ApiCodeException bookingNotFound(String bookingId) {
        return ApiCodeException.notFound("BOOKING_NOT_FOUND", "Booking not found: " + bookingId, "bookingId");
    }

    private static LocalDateTime toBangkok(java.time.OffsetDateTime t) {
        return t.atZoneSameInstant(BANGKOK).toLocalDateTime();
    }

    public List<BookingResponse> searchBookings(String search, String status) {
        List<Booking> all = bookingRepository.findAllByDeletedAtIsNullOrderByCreatedAtDesc();
        return all.stream().filter(b -> {
            boolean matchStatus = (status == null || status.isBlank()) || b.getBookingStatus().equals(status);
            if (!matchStatus) return false;
            if (search == null || search.isBlank()) return true;
            String q = search.toLowerCase();
            return b.getBookingId().toLowerCase().contains(q) ||
                   (b.getAgent() != null && b.getAgent().getAgentName() != null &&
                    b.getAgent().getAgentName().toLowerCase().contains(q));
        }).collect(java.util.stream.Collectors.collectingAndThen(
            java.util.stream.Collectors.toList(), this::toResponses));
    }

    /**
     * รวมใบที่ยกเลิกแล้ว (soft-delete) — แอป poll สถานะอยู่ ถ้าใบหายเป็น 404 ทันทีที่ยกเลิก
     * แอปแยกไม่ออกว่ายกเลิกสำเร็จหรือพิมพ์เลขผิด · bookingId ซ้ำกับใบเก่าที่ลบแล้วได้ เอาใบล่าสุด
     */
    public Optional<BookingResponse> getBooking(String bookingId) {
        return latestIncludingDeleted(bookingId).map(this::toResponse);
    }

    @Transactional
    public BookingResponse createBooking(String agentId, CreateBookingRequest req) {
        // ไม่ส่งเลขมา ระบบออกให้เป็น BK + yyyyMMddHHmmssSSS
        // ส่งมาเอง ใช้ของที่ส่งมา — เป็น external ID ของฝั่งที่เรียก ห้ามเปลี่ยนใต้มือเขา
        String bookingId = req.bookingId() != null && !req.bookingId().isBlank()
                ? req.bookingId().trim()
                : bookingIdGenerator.next();

        log.info("[BOOKING] Creating booking={} agent={} (id {})", bookingId, agentId,
                req.bookingId() != null && !req.bookingId().isBlank() ? "from caller" : "generated");

        if (bookingRepository.existsByBookingIdAndDeletedAtIsNull(bookingId)) {
            throw ApiCodeException.conflict("BOOKING_ID_EXISTS",
                "Booking ID already exists: " + bookingId, "bookingId");
        }

        // แปลง OffsetDateTime → LocalDateTime (เก็บเป็น Bangkok time ใน DB)
        // ต้องได้ก่อนเช็คจองซ้อน เพราะการเช็คดูจากช่วงเวลา
        LocalDateTime timeStart = req.bookingTimeStart().atZoneSameInstant(BANGKOK).toLocalDateTime();
        LocalDateTime timeEnd   = req.bookingTimeEnd().atZoneSameInstant(BANGKOK).toLocalDateTime();
        requireValidWindow(timeStart, timeEnd);

        String qrToken = req.qrToken() != null && !req.qrToken().isBlank() ? req.qrToken().trim() : null;
        requireQrTokenNotInUse(qrToken);

        Agent agent = agentRepository.findByAgentIdAndDeletedAtIsNull(agentId)
            .orElseThrow(() -> ApiCodeException.notFound("SHOP_NOT_FOUND",
                "Agent not found: " + agentId, "shopId"));

        // serial คือ identity ของกล่อง — resolve ด้วย serial เป็นหลัก
        // itemId เป็น soft check: ถ้าไม่ตรงกับ item จริงของกล่อง แค่ log warning แล้วใช้ item จริงแทน
        String serial = req.serialNumber().trim();
        VaultItem vaultItem = vaultItemRepository.findActiveBySerial(serial)
            .orElseThrow(() -> ApiCodeException.notFound("COPY_NOT_FOUND",
                "Item copy not found in any vault: serial=" + serial, "serialNumber"));

        Item item = vaultItem.getItem();
        if (!item.getItemId().equals(req.itemId())) {
            log.warn("[BOOKING] itemId mismatch booking={} requested={} actual={} serial={} — using copy's item",
                bookingId, req.itemId(), item.getItemId(), serial);
        }

        // กัน double-booking กล่องเดียวกัน — เฉพาะใบที่เวลาทับกัน (หรือใบ OVERDUE ที่ของยังไม่กลับ)
        // เดิมเช็คแค่ "มีใบค้างไหม" ไม่ดูเวลา ใบจองล่วงหน้าใบเดียวเลยล็อกกล่องทั้งหมดจนถึงวันนั้น
        requireNoConflict(item.getId(), serial, timeStart, timeEnd);

        // กล่องที่ร้านลงทะเบียนไว้แต่ยังไม่ได้เอาเข้าตู้ — จองไม่ได้ และต้องบอกให้ชัด
        // ไม่ใช่ปล่อยให้ระเบิดเป็น NPE ตรง getVault() ให้คนเรียก API เดาเอง
        if (!vaultItem.isInVault()) {
            throw ApiCodeException.conflict("COPY_NOT_IN_VAULT",
                "Item copy is not in a vault yet: serial=" + serial, "serialNumber");
        }

        String vaultId = vaultItem.getVault().getVaultId();
        String thingName = vaultItem.getVault().effectiveThingName();
        bindingRepository.findActiveByAgentAndVault(agentId, vaultId)
            .orElseThrow(() -> ApiCodeException.conflict("VAULT_NOT_BOUND_TO_SHOP",
                "Agent " + agentId + " is not bound to vault " + vaultId, null));

        // ทีมตู้ปิดตู้ไว้ (ซ่อม ย้าย) — ใบที่จองไว้ก่อนปิดยังใช้ได้ admin เลือกยกเลิกเองจากหน้าตู้
        if (!vaultItem.getVault().isEnabled()) {
            throw ApiCodeException.conflict("VAULT_DISABLED", "Vault " + vaultId + " is disabled", "vaultId");
        }

        // คำสั่งสร้างใบส่งไปตู้ตอนนี้เลย แม้จองล่วงหน้า — ตู้ดับอยู่คำสั่งไม่ถึง ลูกค้าไปถึงแล้วเปิดไม่ได้
        vaultStatusService.requireBookable(vaultId);

        boolean session = sessionItemIds.contains(item.getItemId());
        if (session) {
            warnIfCopiesAreOutOnOwnBookings(bookingId, vaultId);
        } else {
            requireCopyNotOutOnSession(vaultItem, vaultId);
        }

        // PIN priority: request → item defaultPin → random
        String pin = req.pin() != null && !req.pin().isBlank()
                ? req.pin()
                : (item.getDefaultPin() != null ? item.getDefaultPin() : generatePin());
        String requestId = UUID.randomUUID().toString();

        // Publish MQTT command ไปยัง kiosk (fire-and-forget)
        // Device ตอบกลับผ่าน events/booking/created → Lambda → PATCH /api/v1/bookings/{id}/iot-event
        awsIotService.publishBookingCreate(
            thingName,
            bookingId,
            requestId,
            pin,
            // ข้อมูลเก่าอาจเก็บเป็นตัวพิมพ์เล็ก — inventory/sync ส่งตัวใหญ่ ต้องให้ตรงกัน
            VaultItem.normaliseTag(vaultItem.getRfidTag()),
            item.getItemId(),
            item.getItemNameEn(),
            serial,
            timeStart,
            timeEnd,
            session,  // session → tags:[] + booking_mode=session
            qrToken
        );

        Booking booking = new Booking();
        booking.setBookingId(bookingId);
        booking.setAgent(agent);
        booking.setItem(item);
        booking.setVault(vaultItem.getVault());
        booking.setSlotId(vaultItem.getSlotId());
        booking.setRequestId(requestId);
        booking.setBookingStatus("PENDING");
        booking.setBookingTimeStart(timeStart);
        booking.setBookingTimeEnd(timeEnd);
        booking.setBookingName(req.bookingName());
        // bookingDate: ใช้ค่าที่ส่งมา หรือ derive จาก bookingTimeStart ถ้าไม่ได้ส่ง
        booking.setBookingDate(req.bookingDate() != null && !req.bookingDate().isBlank()
                ? req.bookingDate()
                : timeStart.toLocalDate().toString());
        booking.setPin(pin);
        booking.setSerialNumber(serial);
        booking.setQrToken(qrToken);

        Booking saved = bookingRepository.saveAndFlush(booking);
        log.info("[BOOKING] Created booking={} vault={} slot={} status=PENDING", saved.getBookingId(), vaultId, saved.getSlotId());
        recordStatusEvent(saved, "PENDING", pin != null ? "PIN: " + pin : null);
        // Reload เพื่อให้ได้ @CreationTimestamp ที่ Hibernate set ใน DB
        return bookingRepository.findById(saved.getId())
            .map(this::toResponse)
            .orElse(toResponse(saved));
    }

    @Transactional
    public BookingResponse extendBooking(String bookingId, java.time.OffsetDateTime validUntil) {
        log.info("[BOOKING] Extending booking={} until={}", bookingId, validUntil);
        Booking booking = bookingRepository.findByBookingIdAndDeletedAtIsNull(bookingId)
            .orElseThrow(() -> bookingNotFound(bookingId));

        String status = booking.getBookingStatus();
        if ("RETURNED".equals(status) || "CANCELLED".equals(status)
                || "FAILED".equals(status) || "EXPIRED".equals(status)) {
            throw ApiCodeException.conflict("BOOKING_FINISHED",
                "Cannot extend booking in status: " + status, null);
        }

        LocalDateTime newEnd = validUntil.atZoneSameInstant(BANGKOK).toLocalDateTime();
        requireValidWindow(booking.getBookingTimeStart(), newEnd);

        // กล่องหนึ่งมีหลายใบได้แล้ว — ขยายเวลาจนชนใบถัดไปไม่ได้ ไม่งั้นลูกค้าใบถัดไปมาแล้วไม่มีของ
        // ไม่นับตัวเอง (เทียบด้วย DB id) · ใบที่ไม่มี item/serial (ข้อมูลเก่า) ข้ามการเช็ค
        if (booking.getItem() != null && booking.getSerialNumber() != null) {
            bookingRepository.findConflicting(booking.getItem().getId(), booking.getSerialNumber(),
                    booking.getBookingTimeStart(), newEnd)
                .stream()
                .filter(other -> !other.getId().equals(booking.getId()))
                .findFirst()
                .ifPresent(other -> {
                    throw ApiCodeException.conflict("COPY_ALREADY_BOOKED",
                        "Cannot extend into another booking: serial=" + booking.getSerialNumber()
                            + " by " + other.getBookingId()
                            + " (" + other.getBookingTimeStart() + " to " + other.getBookingTimeEnd() + ")",
                        "validUntil");
                });
        }

        booking.setBookingTimeEnd(newEnd);
        Booking saved = bookingRepository.save(booking);

        String requestId = UUID.randomUUID().toString();
        if (booking.getVault() != null) {
            awsIotService.publishBookingExtend(
                booking.getVault().effectiveThingName(), bookingId, requestId, newEnd);
        } else {
            log.warn("[BOOKING] No vault on booking={} — skipping MQTT extend", bookingId);
        }

        recordStatusEvent(saved, status, "Extended until: " + validUntil);
        log.info("[BOOKING] Extended booking={} until={}", bookingId, newEnd);
        return toResponse(saved);
    }

    /**
     * ยกเลิกจากหน้า admin — ยกเลิกใบเกมปกติที่ลูกค้าถือของอยู่ได้
     * (เช่น ลูกค้าแจ้งของหาย admin ต้องปิดใบเอง) · ใบที่จบแล้วยังห้ามเหมือนกัน
     */
    @Transactional
    public BookingResponse cancelBooking(String bookingId) {
        return cancel(bookingId, true, null);
    }

    /**
     * ยกเลิกจาก REST API (แอป) — ใบเกมปกติที่ลูกค้าหยิบของไปแล้วยกเลิกไม่ได้
     *
     * เดิมยกเลิกได้ทุกสถานะ ใบ ACTIVE ที่ถูกยกเลิกจะหลุดจากด่านกันจองซ้อน
     * ระบบเลยเชื่อว่ากล่องกลับเข้าตู้แล้ว ทั้งที่ยังอยู่กับลูกค้า แล้วออก PIN ให้คนถัดไปมาเปิดตู้เจอช่องว่าง
     * session ยังจบรอบได้ — ตู้ได้ booking/end แล้วรับคืนของต่อเอง · ถ้าของยังไม่ครบใบจะเป็น OVERDUE (ดู cancel)
     */
    @Transactional
    public BookingResponse cancelBookingFromApi(String bookingId) {
        return cancel(bookingId, false, null);
    }

    /** ยกเลิกเพราะร้านถูกถอดจากตู้หรือปิดร้าน — เหตุผลลง timeline ไม่งั้นลูกค้าถามแล้วไม่มีใครตอบได้ว่าทำไมใบหาย */
    @Transactional
    public BookingResponse cancelWithReason(String bookingId, String reason) {
        return cancel(bookingId, false, reason);
    }

    private BookingResponse cancel(String bookingId, boolean allowItemOut, String reason) {
        log.info("[BOOKING] Cancelling booking={}", bookingId);
        Booking booking = bookingRepository.findByBookingIdAndDeletedAtIsNull(bookingId)
            .orElseThrow(() -> bookingNotFound(bookingId));

        String current = booking.getBookingStatus();
        // session ที่ยกเลิกแล้วไม่ถูก soft-delete จึงยังหาเจอ — ต้องกันตรงนี้ ไม่งั้นสั่ง booking/end ซ้ำ
        if (TERMINAL_STATUSES.contains(current)) {
            throw ApiCodeException.conflict("BOOKING_FINISHED",
                "Cannot cancel booking in status: " + current, null);
        }
        if (!allowItemOut && !isSessionBooking(booking)
                && ("ACTIVE".equals(current) || "OVERDUE".equals(current))) {
            throw ApiCodeException.conflict("BOOKING_ITEM_OUT",
                "Cannot cancel booking while the item is out: status=" + current
                    + " serial=" + booking.getSerialNumber(), null);
        }

        boolean session = isSessionBooking(booking);
        java.util.Set<String> outstanding = session ? outstandingEpcsOf(booking) : java.util.Set.of();
        boolean alreadyEnded = "OVERDUE".equals(current);
        if (!allowItemOut && alreadyEnded && !outstanding.isEmpty()) {
            throw ApiCodeException.conflict("BOOKING_ITEM_OUT",
                "Session already ended, waiting for items: epc=" + String.join(", ", outstanding), null);
        }

        // Publish MQTT cancel ไปยัง kiosk — DB update ก่อนเสมอ ไม่รอ device ตอบ
        String requestId = UUID.randomUUID().toString();
        if (booking.getVault() != null) {
            if (session) {
                // Event booking ใช้ cmd/booking/end ตาม device contract —
                // device จะรับคืนของที่ค้างอยู่ต่อได้ (closing flag) แล้วค่อย archive
                awsIotService.publishBookingEnd(
                    booking.getVault().effectiveThingName(), bookingId, requestId);
            } else {
                awsIotService.publishBookingCancel(
                    booking.getVault().effectiveThingName(), bookingId, requestId);
            }
        } else {
            log.warn("[BOOKING] No vault on booking={} — skipping MQTT cancel", bookingId);
        }

        // จบรอบทั้งที่ของยังไม่ครบ → OVERDUE จนกว่าจะคืน เหมือนตอนหมดเวลา (closeExpiredSession)
        // ถ้าเป็น CANCELLED กล่องที่ลูกค้าถืออยู่หลุดทุกด่าน: จองซ้อนได้ ถอดตู้ได้ ปิดร้านได้
        // admin กดซ้ำตอน OVERDUE = ยืนยันว่าของหาย ปิดเป็น CANCELLED ได้
        if (!outstanding.isEmpty() && !alreadyEnded) {
            booking.setBookingStatus("OVERDUE");
            Booking saved = bookingRepository.save(booking);
            recordStatusEvent(saved, "OVERDUE", "Session ended early — waiting for items: " + String.join(", ", outstanding));
            log.warn("[BOOKING] Session booking={} ended early with items out: {}", bookingId, outstanding);
            return toResponse(saved);
        }

        booking.setBookingStatus("CANCELLED");
        // session: ไม่ soft-delete — เก็บ record ไว้ให้ event คืนของที่ตามมา (LATE_EVENT) ยัง trace ได้
        if (!session) {
            booking.setDeletedAt(LocalDateTime.now());
        }
        Booking saved = bookingRepository.save(booking);
        recordStatusEvent(saved, "CANCELLED",
            reason != null ? reason : session ? "Session ended by admin (booking/end sent)" : null);
        log.info("[BOOKING] Cancelled booking={} session={}", bookingId, session);
        return toResponse(saved);
    }

    /**
     * Lambda callback — อัปเดต booking status จาก MQTT event ที่ device ส่งมา
     * เรียกจาก PATCH /api/v1/bookings/{id}/iot-event
     */
    @Transactional
    public void handleIotEvent(String bookingId, IotEventRequest req) {
        log.info("[IoT-EVENT] booking={} event={} result={}", bookingId, req.event(), req.result());
        Booking booking = bookingRepository.findByBookingIdAndDeletedAtIsNull(bookingId)
            .orElseThrow(() -> new IllegalArgumentException("Booking not found: " + bookingId));

        if ("booking_anomaly".equals(req.event())) {
            String anomalyType = req.anomalyType() != null ? req.anomalyType() : "unknown";
            String status = "ANOMALY:" + anomalyType;
            String level = "lockdown_triggered".equals(anomalyType) ? "CRITICAL" : "WARNING";
            log.warn("[IoT-EVENT] ANOMALY booking={} type={} level={}", bookingId, anomalyType, level);

            // ย้ำสถานะเดิมซ้ำ (เช่น late_return ทุก heartbeat) → log ไว้แต่ไม่เขียน timeline ซ้ำ
            // เทียบกับ event ล่าสุด: lockdown → cleared → lockdown รอบใหม่ ยังบันทึกได้ปกติ
            if (CONTINUOUS_ANOMALIES.contains(anomalyType) && status.equals(latestStatusOf(booking))) {
                log.info("[IoT-EVENT] booking={} ยัง {} อยู่ — ไม่บันทึกซ้ำใน timeline", bookingId, status);
                return;
            }
            recordStatusEvent(booking, status, req.error());
            return;
        }

        // booking ที่จบแล้วห้ามถูก event ที่มาช้าเปลี่ยน status ย้อน
        // EXPIRED ต้องอยู่ในนี้ด้วย — ใบที่ scheduler ปิดเป็น EXPIRED เพิ่งสั่ง booking/cancel ไป
        // ตู้ตอบกลับเป็น booking_cancelled ถ้าไม่กันไว้ ใบจะถูกเขียนทับเป็น CANCELLED แยกไม่ออกว่าไม่มีคนมารับ
        String current = booking.getBookingStatus();
        if ("RETURNED".equals(current) || "CANCELLED".equals(current)
                || "FAILED".equals(current) || "EXPIRED".equals(current)) {
            log.warn("[IoT-EVENT] booking={} already terminal ({}) — ignoring late event {}",
                bookingId, current, req.event());
            // เก็บ epc ด้วย — เช่นคืนของหลัง admin end จะได้รู้ว่ากล่องไหนกลับมา
            String note = "booking already " + current
                + (req.epc() != null && !req.epc().isBlank() ? " — " + describeCopy(req.epc()) : "");
            recordStatusEvent(booking, "LATE_EVENT:" + req.event(), note);
            return;
        }

        // Session booking: หยิบ/คืนไม่จบ booking — บันทึกเป็น movement ใน timeline แล้วคง status
        // จบเมื่อหมดเวลา+ของครบ (scheduler / คืนชิ้นสุดท้ายตอน OVERDUE) หรือ cancel
        if (isSessionBooking(booking)
                && ("booking_picked_up".equals(req.event()) || "booking_returned".equals(req.event()))) {
            String action = "booking_picked_up".equals(req.event()) ? "PICKED_UP" : "RETURNED";
            recordStatusEvent(booking, "MOVE:" + action, describeCopy(req.epc()));
            log.info("[IoT-EVENT] SESSION movement booking={} action={} epc={}", bookingId, action, req.epc());

            // tap แรกเปลี่ยน CONFIRMED → ACTIVE เพื่อให้ monitor เห็นว่า session เริ่มใช้งานแล้ว
            if ("PICKED_UP".equals(action) && "CONFIRMED".equals(booking.getBookingStatus())) {
                booking.setBookingStatus("ACTIVE");
                recordStatusEvent(bookingRepository.save(booking), "ACTIVE", "Session started");
            }

            // OVERDUE (หมดเวลาแล้วของค้าง) + คืนชิ้นสุดท้าย → ปิดทันที ไม่ต้องรอ scheduler
            if ("RETURNED".equals(action) && "OVERDUE".equals(booking.getBookingStatus())) {
                java.util.Set<String> outstanding = outstandingEpcsOf(booking);
                if (outstanding.isEmpty()) {
                    booking.setBookingStatus("RETURNED");
                    recordStatusEvent(bookingRepository.save(booking), "RETURNED",
                        "All items returned (after time end)");
                    log.info("[SESSION] Overdue booking={} closed — all items returned", bookingId);
                }
            }
            return;
        }

        // session ที่หมดเวลาแล้วของยังค้าง — scheduler สั่ง booking/end ไปแล้ว ตู้ตอบรับเป็น booking_cancelled
        // แต่ตู้ยังรับคืนของต่อ (closing flag) ใบต้องค้างเป็น OVERDUE จนกว่าของจะกลับครบ
        // ถ้าปล่อยให้เป็น CANCELLED กล่องที่ยังอยู่ข้างนอกจะหลุดด่านกันจอง แล้วระบบออก PIN ให้กล่องที่ไม่อยู่ในตู้
        if (isSessionBooking(booking) && "booking_cancelled".equals(req.event())
                && "OVERDUE".equals(current)) {
            recordStatusEvent(booking, "END_ACK", "ตู้รับคำสั่งจบรอบแล้ว — ยังรอคืนของ");
            log.info("[IoT-EVENT] SESSION booking={} end acknowledged — staying OVERDUE until all items are back",
                bookingId);
            return;
        }

        String newStatus = switch (req.event()) {
            case "booking_created"   -> "success".equals(req.result()) ? "CONFIRMED" : "FAILED";
            case "booking_picked_up" -> "ACTIVE";
            case "booking_returned"  -> "RETURNED";
            case "booking_cancelled" -> "CANCELLED";  // informational — device ack cancel
            case "booking_extended"  -> booking.getBookingStatus(); // informational — DB already updated
            default -> booking.getBookingStatus();
        };

        if (!newStatus.equals(booking.getBookingStatus())) {
            log.info("[IoT-EVENT] booking={} status {} → {}", bookingId, booking.getBookingStatus(), newStatus);
            booking.setBookingStatus(newStatus);
            Booking saved = bookingRepository.save(booking);
            recordStatusEvent(saved, newStatus, req.error());
        }
    }

    /** status ของ event ล่าสุดใน timeline ของ booking (null ถ้ายังไม่มี) */
    private String latestStatusOf(Booking booking) {
        List<BookingStatusEvent> events =
            bookingStatusEventRepository.findByBookingIdOrderByOccurredAtAsc(booking.getId());
        return events.isEmpty() ? null : events.get(events.size() - 1).getStatus();
    }

    /** แปลง epc → คำอธิบายกล่อง "Catan (SN-001) epc=E280..." สำหรับ movement note */
    private String describeCopy(String rawEpc) {
        // ตู้ส่ง epc มาเคสไหนก็ได้ · ที่เก็บเป็นตัวใหญ่ และ query เทียบแบบ exact match
        String epc = VaultItem.normaliseTag(rawEpc);
        if (epc == null) return "unknown tag";
        return vaultItemRepository.findActiveByRfidTag(epc)
            .map(vi -> vi.getItem().getItemNameEn() + " (" + vi.getSerialNumber() + ") epc=" + epc)
            .orElse("unregistered tag epc=" + epc);
    }

    /**
     * ปิด booking ที่เลย bookingTimeEnd — เรียกจาก SessionBookingScheduler ทุกนาที
     *
     * เดิมทำเฉพาะ session booking แล้ว `continue` ข้ามใบปกติไป โดยอ้างว่าใบปกติมี
     * "late return flow เดิม" รับช่วงต่อ — ซึ่งไม่เคยมีอยู่จริง late_return เป็นแค่
     * ANOMALY event ที่ตู้ส่งมา ไม่เคยเปลี่ยน status ใบปกติที่ไม่มีใครมารับจึงค้างเป็น
     * CONFIRMED ตลอดกาล และล็อก serial นั้นถาวร (เจอจริง: BK20261105143621146 ค้าง 8 วัน
     * ทำให้ทีมแอปจองกล่องเดิมไม่ได้ 7 ครั้ง)
     *
     * @return จำนวน booking ที่ถูกปิด (OVERDUE ไม่นับ — ยังไม่จบ)
     */
    @Transactional
    public int closeExpiredBookings() {
        List<Booking> open = bookingRepository.findOpenPastEnd(LocalDateTime.now());
        int closed = 0;
        for (Booking b : open) {
            closed += isSessionBooking(b) ? closeExpiredSession(b) : closeExpiredGameBooking(b);
        }
        return closed;
    }

    /**
     * session ที่หมดเวลา
     *
     * รอบแรกที่เห็นว่าเลยเวลา: สั่ง booking/end ให้ตู้ก่อน แล้วค่อยเปลี่ยนสถานะ
     *   เดิมแก้แค่ DB ไม่บอกตู้ — ถ้าตู้ไม่ปิดรอบเองตาม valid_until PIN/QR ของรอบที่จบแล้วยังเปิดได้
     *   ตู้ตัดสินเองตามสัญญา: มือเปล่า → archive ทันที · ของค้าง → closing flag (ห้ามหยิบเพิ่ม ยังรับคืน)
     *   ของครบ → RETURNED · ของไม่ครบ → OVERDUE (ตรงกับ closing flag ของตู้พอดี)
     *
     * รอบถัดไปที่เป็น OVERDUE อยู่แล้ว: ไม่สั่งตู้ซ้ำ (scheduler วนทุกนาที) แค่เช็คว่าของครบหรือยัง
     *   เผื่อ event คืนชิ้นสุดท้ายประมวลผลพลาด — ปกติจะปิดทันทีตอนรับ event คืนชิ้นสุดท้ายอยู่แล้ว
     */
    private int closeExpiredSession(Booking b) {
        java.util.Set<String> outstanding = outstandingEpcsOf(b);
        boolean firstPass = !"OVERDUE".equals(b.getBookingStatus());

        if (firstPass) {
            endSessionOnLocker(b);
        }

        if (outstanding.isEmpty()) {
            b.setBookingStatus("RETURNED");
            Booking saved = bookingRepository.save(b);
            recordStatusEvent(saved, "RETURNED", firstPass
                ? "Session expired — all items returned (booking/end sent)"
                : "Session overdue — all items returned");
            log.info("[SESSION] Closed expired session booking={}", b.getBookingId());
            return 1;
        }
        if (firstPass) {
            b.setBookingStatus("OVERDUE");
            Booking saved = bookingRepository.save(b);
            recordStatusEvent(saved, "OVERDUE",
                "หมดเวลาแล้วยังไม่คืน " + outstanding.size() + " กล่อง: " + String.join(", ", outstanding)
                    + " — สั่งตู้จบรอบแล้ว ยังรับคืนได้");
            log.warn("[SESSION] Overdue booking={} outstanding={}", b.getBookingId(), outstanding);
        }
        return 0;
    }

    /** สั่ง booking/end — คำสั่งเดียวกับที่ admin ใช้จบรอบก่อนเวลา (cancelBooking) */
    private void endSessionOnLocker(Booking b) {
        if (b.getVault() == null) {
            log.warn("[SESSION] No vault on booking={} — skipping MQTT end", b.getBookingId());
            return;
        }
        awsIotService.publishBookingEnd(
            b.getVault().effectiveThingName(), b.getBookingId(), UUID.randomUUID().toString());
    }

    /**
     * booking ปกติที่หมดเวลา — ตัดสินจากว่าของออกจากตู้ไปหรือยัง
     *
     * PENDING / CONFIRMED = ไม่มีใครมารับ กล่องยังอยู่ในตู้ → ถอนสิทธิ์ที่ตู้แล้วปิดเป็น EXPIRED
     *   ต้องสั่งตู้ด้วย ไม่ใช่แค่แก้ DB — ไม่งั้น PIN กับ QR ของใบที่ปิดไปแล้วยังเปิดตู้ได้
     * ACTIVE = หยิบไปแล้วไม่คืน ของอยู่กับลูกค้าจริง → OVERDUE ปิดไม่ได้ ต้องรอ event คืนของ
     * OVERDUE = ยกธงไปแล้ว ไม่ต้องเขียนซ้ำทุกนาที
     */
    private int closeExpiredGameBooking(Booking b) {
        String status = b.getBookingStatus();

        if ("OVERDUE".equals(status)) return 0;

        if ("ACTIVE".equals(status)) {
            b.setBookingStatus("OVERDUE");
            Booking saved = bookingRepository.save(b);
            recordStatusEvent(saved, "OVERDUE", "หมดเวลาแล้วยังไม่คืนกล่อง serial=" + b.getSerialNumber());
            log.warn("[BOOKING] Overdue booking={} serial={} — item still out",
                b.getBookingId(), b.getSerialNumber());
            return 0;
        }

        // PENDING / CONFIRMED
        if (b.getVault() != null) {
            awsIotService.publishBookingCancel(
                b.getVault().effectiveThingName(), b.getBookingId(), UUID.randomUUID().toString());
        } else {
            log.warn("[BOOKING] No vault on booking={} — skipping MQTT cancel", b.getBookingId());
        }

        b.setBookingStatus("EXPIRED");
        Booking saved = bookingRepository.save(b);
        recordStatusEvent(saved, "EXPIRED",
            "หมดเวลาแล้วไม่มีผู้มารับ (" + status + ") — ถอนสิทธิ์ที่ตู้และคืนกล่องเข้าระบบ");
        log.info("[BOOKING] Expired booking={} serial={} was={} — copy released",
            b.getBookingId(), b.getSerialNumber(), status);
        return 1;
    }

    /**
     * ช่วงเวลาที่ขอจองต้องใช้ได้จริง
     *
     * เวลาจบต้องหลังเวลาเริ่ม — ไม่งั้นการเช็คทับกันพังเงียบ (ช่วงติดลบไม่ทับกับอะไรเลย ผ่านทุกด่าน)
     * เวลาจบต้องยังไม่ผ่านไป — ใบแบบนี้ scheduler จะปิดทิ้งทันทีในรอบถัดไป ลูกค้าได้ PIN ที่ใช้ไม่ได้
     * เวลาเริ่มเป็นอดีตได้ — request ที่ตั้งเวลาเริ่มเป็น "ตอนนี้" มาถึงช้าไปไม่กี่วินาทีต้องไม่ถูกปัด
     */
    private void requireValidWindow(LocalDateTime start, LocalDateTime end) {
        if (!end.isAfter(start)) {
            throw ApiCodeException.badRequest("INVALID_TIME_WINDOW",
                "bookingTimeEnd must be after bookingTimeStart: start=" + start + " end=" + end, "bookingTimeEnd");
        }
        if (!end.isAfter(LocalDateTime.now(BANGKOK))) {
            throw ApiCodeException.badRequest("INVALID_TIME_WINDOW",
                "bookingTimeEnd is already in the past: end=" + end, "bookingTimeEnd");
        }
    }

    /**
     * QR เดียวกันต้องเปิดได้ใบเดียว
     *
     * ถ้าสองใบที่ยังไม่จบมี token เดียวกัน ตู้ไม่มีทางรู้ว่าลูกค้าที่สแกนมาเป็นของใบไหน
     * อาจเปิดช่องผิดใบ และเราไล่ย้อนหลังไม่ได้ว่าใครเปิด · ใบที่จบแล้วไม่นับ — ตู้ถอนสิทธิ์ไปแล้ว
     */
    private void requireQrTokenNotInUse(String qrToken) {
        if (qrToken == null) return;
        bookingRepository.findOpenByQrToken(qrToken).stream().findFirst().ifPresent(other -> {
            throw ApiCodeException.conflict("QR_TOKEN_IN_USE",
                "QR token already in use by booking " + other.getBookingId(), "qrToken");
        });
    }

    /**
     * กล่องนี้ว่างในช่วงที่ขอหรือเปล่า — ถ้าไม่ว่าง บอกด้วยว่าใบไหนขวาง
     *
     * ข้อความยังขึ้นต้นด้วย "Copy already booked: serial=" เหมือนเดิม เผื่อฝั่งแอปจับข้อความนี้อยู่
     * ต่อท้ายด้วยเลขใบที่ขวาง — ของเดิมไม่บอก ทีมแอปจึงไล่เองไม่ได้ว่าทำไมจองไม่ผ่าน
     */
    private void requireNoConflict(String itemDbId, String serial, LocalDateTime start, LocalDateTime end) {
        List<Booking> conflicts = bookingRepository.findConflicting(itemDbId, serial, start, end);
        if (conflicts.isEmpty()) return;

        Booking blocking = conflicts.get(0);
        String reason = "OVERDUE".equals(blocking.getBookingStatus())
            ? "copy not returned yet"
            : blocking.getBookingTimeStart() + " to " + blocking.getBookingTimeEnd();
        throw ApiCodeException.conflict("COPY_ALREADY_BOOKED",
            "Copy already booked: serial=" + serial
                + " by " + blocking.getBookingId() + " (" + reason + ")", "serialNumber");
    }

    /**
     * กล่องที่ถูกหยิบออกไปในรอบ session ยังอยู่ข้างนอก — จองเป็นใบของตัวเองไม่ได้
     *
     * การหยิบระหว่าง session ถูกบันทึกเป็น MOVE:PICKED_UP บนใบของ session pass
     * ไม่ใช่บน serial ของกล่อง ตัวกันจองซ้อนปกติ (existsActiveByItemAndSerial) จึงมองไม่เห็น
     * ถ้าไม่กันตรงนี้ ระบบจะออก PIN ให้ลูกค้าอีกคนสำหรับกล่องที่ไม่ได้อยู่ในตู้แล้ว
     */
    private void requireCopyNotOutOnSession(VaultItem copy, String vaultId) {
        String epc = VaultItem.normaliseTag(copy.getRfidTag());
        // ไม่มีแท็ก = ตู้ตามการหยิบของกล่องนี้ไม่ได้อยู่แล้ว ไม่มีข้อมูลให้ตรวจ
        if (epc == null || sessionItemIds.isEmpty()) return;

        for (Booking openSession : bookingRepository.findOpenByVaultAndItemIds(vaultId, sessionItemIds)) {
            if (outstandingEpcsOf(openSession).contains(epc)) {
                throw ApiCodeException.conflict("COPY_ALREADY_BOOKED",
                    "Copy is currently out on session " + openSession.getBookingId()
                        + ": serial=" + copy.getSerialNumber(), "serialNumber");
            }
        }
    }

    /**
     * เปิด session ทั้งที่มีกล่องถูกยืมแบบปกติค้างอยู่ — ไม่บล็อค แต่บันทึกไว้
     *
     * ตู้ยังมีกล่องอื่นให้หยิบ การบล็อคจะทำให้ขายรอบไม่ได้เพราะกล่องเดียวค้างอยู่
     * แต่ระหว่างรอบนี้จะมีแท็กที่ผูกกับสองใบ ถ้าภายหลังสงสัยว่าการคืนไปลงผิดใบ ให้ย้อนดู log บรรทัดนี้
     */
    private void warnIfCopiesAreOutOnOwnBookings(String bookingId, String vaultId) {
        if (sessionItemIds.isEmpty()) return;
        List<String> out = bookingRepository.findOpenByVaultExcludingItemIds(vaultId, sessionItemIds)
            .stream()
            .map(Booking::getSerialNumber)
            .filter(java.util.Objects::nonNull)
            .toList();
        if (!out.isEmpty()) {
            log.warn("[BOOKING] Session booking={} vault={} starting while copies are still out: {}",
                bookingId, vaultId, String.join(", ", out));
        }
    }

    public List<BookingResponse> openBookingsOfVault(String vaultId) {
        return toResponses(bookingRepository.findOpenByVault(vaultId));
    }

    /** กล่องในชุดนี้ที่ตอนนี้อยู่กับลูกค้า (DB id) — ทั้งที่ยืมตรง ๆ และที่หยิบไประหว่าง session */
    public java.util.Set<String> copyIdsWithCustomers(String vaultId, List<VaultItem> copies) {
        java.util.Set<String> serials = new java.util.HashSet<>();
        java.util.Set<String> epcs = new java.util.HashSet<>();
        for (Booking b : bookingRepository.findOpenByVault(vaultId)) {
            if (isSessionBooking(b)) epcs.addAll(outstandingEpcsOf(b));
            else if ("ACTIVE".equals(b.getBookingStatus()) || "OVERDUE".equals(b.getBookingStatus())) serials.add(b.getSerialNumber());
        }
        return copies.stream()
            .filter(c -> (c.getSerialNumber() != null && serials.contains(c.getSerialNumber()))
                || (c.getRfidTag() != null && epcs.contains(VaultItem.normaliseTag(c.getRfidTag()))))
            .map(VaultItem::getId)
            .collect(java.util.stream.Collectors.toSet());
    }

    /** epc ของกล่องที่ยังไม่ถูกคืนในใบนี้ */
    private java.util.Set<String> outstandingEpcsOf(Booking booking) {
        return outstandingEpcs(
            bookingStatusEventRepository.findByBookingIdOrderByOccurredAtAsc(booking.getId()));
    }

    /** หา epc ของกล่องที่หยิบไปแล้วยังไม่คืน จาก movement events ใน timeline */
    private java.util.Set<String> outstandingEpcs(List<BookingStatusEvent> events) {
        java.util.Set<String> out = new java.util.LinkedHashSet<>();
        for (BookingStatusEvent e : events) {
            String epc = extractEpc(e.getNote());
            if (epc == null) continue;
            if ("MOVE:PICKED_UP".equals(e.getStatus()))      out.add(epc);
            else if ("MOVE:RETURNED".equals(e.getStatus()))  out.remove(epc);
        }
        return out;
    }

    /** ดึงค่า epc จาก note รูปแบบ "... epc=XXXX" ที่ describeCopy() สร้าง */
    private String extractEpc(String note) {
        if (note == null) return null;
        int i = note.lastIndexOf("epc=");
        return i < 0 ? null : note.substring(i + 4).trim();
    }

    private String generatePin() {
        return String.valueOf(100000 + new SecureRandom().nextInt(900000));
    }

    private BookingResponse toResponse(Booking b) {
        return toResponses(List.of(b)).get(0);
    }

    /** โหลด timeline ของทั้งชุดในคำสั่งเดียว แล้วแปลง — กัน N+1 ตอนดึงรายการ */
    private List<BookingResponse> toResponses(List<Booking> list) {
        if (list.isEmpty()) return List.of();
        List<String> ids = list.stream().map(Booking::getId).filter(java.util.Objects::nonNull).toList();
        java.util.Map<String, List<BookingStatusEvent>> eventsByBooking = ids.isEmpty()
            ? java.util.Map.of()
            : bookingStatusEventRepository.findByBookingIds(ids).stream()
                .collect(java.util.stream.Collectors.groupingBy(e -> e.getBooking().getId()));
        return list.stream()
            // id เป็น null ได้ (ใบที่ยังไม่ถูก save) — Map.of() ไม่รับ key null
            .map(b -> toResponse(b, b.getId() == null ? List.of()
                : eventsByBooking.getOrDefault(b.getId(), List.of())))
            .toList();
    }

    /**
     * เวลาที่เข้าสถานะปัจจุบัน = event ล่าสุดที่ status ตรงกับสถานะใบ
     * (timeline มี event อื่นปนด้วย เช่น MOVE:, ANOMALY:, LATE_EVENT: ซึ่งไม่ได้เปลี่ยนสถานะ)
     */
    static BookingStatusEvent latestEventFor(String status, List<BookingStatusEvent> events) {
        BookingStatusEvent found = null;
        for (BookingStatusEvent e : events) {
            if (status != null && status.equals(e.getStatus())
                    && (found == null || !e.getOccurredAt().isBefore(found.getOccurredAt()))) {
                found = e;
            }
        }
        return found;
    }

    private BookingResponse toResponse(Booking b, List<BookingStatusEvent> events) {
        BookingStatusEvent entered = latestEventFor(b.getBookingStatus(), events);
        // FAILED: note ของ event คือ error ที่ตู้ส่งมา (ถ้าตู้ส่ง) — ตอนนี้ตู้ยังไม่ส่งเหตุผลทุกกรณี อาจเป็น null
        String failureReason = "FAILED".equals(b.getBookingStatus()) && entered != null
            ? publicNote(entered.getNote()) : null;
        return new BookingResponse(
            b.getBookingId(),
            b.getAgent().getAgentId(),
            b.getAgent().getAgentName(),
            b.getItem().getItemId(),
            b.getItem().getItemNameEn(),
            b.getItem().getItemNameTh(),
            b.getSlotId(),
            b.getVault() != null ? b.getVault().getVaultId() : null,
            b.getBookingStatus(),
            failureReason,
            entered != null ? toOffset(entered.getOccurredAt()) : null,
            toOffset(b.getBookingTimeStart()),
            toOffset(b.getBookingTimeEnd()),
            b.getBookingName(),
            b.getBookingDate(),
            b.getPin(),
            b.getSerialNumber(),
            b.getQrToken(),
            toOffset(b.getCreatedAt())
        );
    }

    /** LocalDateTime (ถือว่าเป็น Bangkok time) → OffsetDateTime +07:00 */
    private java.time.OffsetDateTime toOffset(LocalDateTime ldt) {
        return ldt != null ? ldt.atOffset(BANGKOK_OFFSET) : null;
    }
}
