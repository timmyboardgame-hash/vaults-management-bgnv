package com.vault.service;

import com.vault.dto.SessionAvailabilityResponse;
import com.vault.dto.SessionAvailabilityResponse.Pass;
import com.vault.dto.SessionAvailabilityResponse.Window;
import com.vault.entity.Booking;
import com.vault.entity.VaultItem;
import com.vault.exception.ApiCodeException;
import com.vault.repository.BookingRepository;
import com.vault.repository.VaultItemRepository;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * ช่วงว่างของบัตรเหมา session — แอปรู้ตารางเกมของตัวเอง แต่ไม่รู้ว่าบัตรใบไหนว่าง
 *
 * ใช้ findConflicting ตัวเดียวกับตอนสร้าง booking ช่วงที่บอกว่าว่างจึงจองผ่านกติกาเวลาจริง
 * ถ้าเขียนกติกาแยกไว้ที่นี่ วันหนึ่งสองที่จะไม่ตรงกัน แล้วแอปเสนอช่วงที่จองไม่ได้ให้ลูกค้า
 */
@Service
public class SessionAvailabilityService {

    private static final ZoneId BANGKOK = ZoneId.of("Asia/Bangkok");
    private static final ZoneOffset OFFSET = ZoneOffset.ofHours(7);
    private static final Duration DEFAULT_RANGE = Duration.ofDays(1);
    private static final Duration MAX_RANGE = Duration.ofDays(31);

    private final VaultItemRepository copies;
    private final BookingRepository bookings;
    private final BindingService bindingService;
    private final List<String> sessionItemIds;

    public SessionAvailabilityService(VaultItemRepository copies, BookingRepository bookings,
                                      BindingService bindingService,
                                      @Value("${session.item-ids:}") List<String> sessionItemIds) {
        this.copies = copies;
        this.bookings = bookings;
        this.bindingService = bindingService;
        this.sessionItemIds = sessionItemIds;
    }

    /** ไม่ส่ง from = ตอนนี้ · ไม่ส่ง to = หนึ่งวันนับจาก from */
    @Transactional(readOnly = true)
    public SessionAvailabilityResponse find(String vaultId, OffsetDateTime from, OffsetDateTime to) {
        var vault = bindingService.getVault(vaultId)
                .orElseThrow(() -> ApiCodeException.notFound("VAULT_NOT_FOUND", "Vault not found: " + vaultId, "vaultId"));

        LocalDateTime now = LocalDateTime.now(BANGKOK).truncatedTo(ChronoUnit.SECONDS);
        LocalDateTime start = from != null ? bangkok(from) : now;
        LocalDateTime end = to != null ? bangkok(to) : start.plus(DEFAULT_RANGE);
        if (!end.isAfter(start)) {
            throw invalid("'to' must be after 'from'");
        }
        if (Duration.between(start, end).compareTo(MAX_RANGE) > 0) {
            throw invalid("Range must not exceed " + MAX_RANGE.toDays() + " days");
        }
        if (!end.isAfter(now)) {
            throw invalid("'to' is already in the past");
        }
        // ช่วงที่ผ่านไปแล้วจองไม่ได้ ไม่ต้องเสนอ
        LocalDateTime begin = start.isBefore(now) ? now : start;

        List<Pass> passes = copies.findByVaultId(vaultId).stream()
                .filter(c -> "ACTIVE".equals(c.getStatus()) && c.getSerialNumber() != null)
                .filter(c -> sessionItemIds.contains(c.getItem().getItemId()))
                .sorted(Comparator.comparing(VaultItem::getSerialNumber))
                .map(c -> new Pass(c.getSerialNumber(), c.getItem().getItemId(),
                        free(bookings.findConflicting(c.getItem().getId(), c.getSerialNumber(), begin, end), begin, end)))
                .toList();

        return new SessionAvailabilityResponse(vaultId, vault.boundShopId(), vault.health(), vault.usage(), begin.atOffset(OFFSET), end.atOffset(OFFSET), passes);
    }

    /** ช่วงที่เหลือหลังหักใบที่ขวาง · busy ต้องเรียงตามเวลาเริ่ม (findConflicting เรียงมาแล้ว) */
    static List<Window> free(List<Booking> busy, LocalDateTime from, LocalDateTime to) {
        // ของรอบก่อนยังไม่กลับ — ขวางทุกช่วงเวลา ไม่ใช่แค่ช่วงของใบนั้น
        if (busy.stream().anyMatch(b -> "OVERDUE".equals(b.getBookingStatus()))) return List.of();

        List<Window> out = new ArrayList<>();
        LocalDateTime cursor = from;
        for (Booking b : busy) {
            if (b.getBookingTimeStart().isAfter(cursor)) {
                out.add(new Window(cursor.atOffset(OFFSET), b.getBookingTimeStart().atOffset(OFFSET)));
            }
            if (b.getBookingTimeEnd().isAfter(cursor)) cursor = b.getBookingTimeEnd();
        }
        if (to.isAfter(cursor)) out.add(new Window(cursor.atOffset(OFFSET), to.atOffset(OFFSET)));
        return out;
    }

    private static LocalDateTime bangkok(OffsetDateTime t) {
        return t.atZoneSameInstant(BANGKOK).toLocalDateTime();
    }

    private static ApiCodeException invalid(String message) {
        return ApiCodeException.badRequest("INVALID_TIME_WINDOW", message, "to");
    }
}
