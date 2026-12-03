package com.vault.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.vault.dto.BookingEventResponse;
import com.vault.dto.BookingResponse;
import com.vault.dto.CreateBookingRequest;
import com.vault.entity.Agent;
import com.vault.entity.Binding;
import com.vault.entity.Booking;
import com.vault.entity.BookingStatusEvent;
import com.vault.entity.Item;
import com.vault.entity.Vault;
import com.vault.entity.VaultItem;
import com.vault.exception.ApiCodeException;
import com.vault.repository.AgentRepository;
import com.vault.repository.BindingRepository;
import com.vault.repository.BookingRepository;
import com.vault.repository.BookingStatusEventRepository;
import com.vault.repository.VaultItemRepository;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpStatus;

import java.lang.reflect.Field;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * สิ่งที่แอปพึ่งพาเมื่อเรียก booking API เอง: error code ที่ใช้ตัดสินใจได้, การยกเลิกที่ไม่ทำให้ของหาย,
 * และสถานะ/timeline ที่ poll ได้
 */
class BookingAppApiTest {

    private static final String VAULT   = "vault-screenless-002";
    private static final String SHOP    = "shop-001";
    private static final String SERIAL  = "NFC-04332A7AD42A81";
    private static final String SESSION = "SESSION-PASS";

    /** Mockito บน Java 25 mock คลาสธรรมดาไม่ได้ — spy เขียนเอง */
    private static final class IotSpy extends AwsIotService {
        final List<String> sent = new ArrayList<>();

        IotSpy() { super(Optional.empty(), Optional.empty(), new ObjectMapper()); }

        @Override public void publishBookingCreate(String thing, String bookingId, String requestId, String pin,
                                                   String rfidTag, String gameId, String gameTitle, String serial,
                                                   LocalDateTime from, LocalDateTime until, boolean session, String qr) {
            sent.add("create:" + bookingId);
        }
        @Override public void publishBookingCancel(String thing, String bookingId, String requestId) {
            sent.add("cancel:" + bookingId);
        }
        @Override public void publishBookingEnd(String thing, String bookingId, String requestId) {
            sent.add("end:" + bookingId);
        }
    }

    private final BookingRepository            bookings = mock(BookingRepository.class);
    private final BookingStatusEventRepository events   = mock(BookingStatusEventRepository.class);
    private final AgentRepository              agents   = mock(AgentRepository.class);
    private final VaultItemRepository          copies   = mock(VaultItemRepository.class);
    private final BindingRepository            bindings = mock(BindingRepository.class);
    private final IotSpy                       iot      = new IotSpy();

    private final BookingService service = new BookingService(
            bookings, events, agents, copies, bindings, iot,
            new BookingIdGenerator(bookings), new VaultStatusService(mock(com.vault.repository.VaultStatusRepository.class), mock(com.vault.repository.VaultRepository.class), 35), List.of(SESSION));

    // ───────────────────────────── fixtures ─────────────────────────────

    private static Agent shop() {
        Agent a = new Agent();
        a.setAgentId(SHOP);
        a.setAgentName("ร้านทดสอบ");
        return a;
    }

    private static Item item(String itemId) {
        Item i = new Item();
        i.setId("db-" + itemId);
        i.setItemId(itemId);
        i.setItemNameEn(itemId);
        i.setItemNameTh(itemId);
        return i;
    }

    private static Vault vault() {
        Vault v = new Vault();
        v.setVaultId(VAULT);
        return v;
    }

    private Booking existing(String bookingId, String status, String itemId) {
        Booking b = new Booking();
        b.setId("db-" + bookingId);
        b.setBookingId(bookingId);
        b.setAgent(shop());
        b.setItem(item(itemId));
        b.setVault(vault());
        b.setSerialNumber(SERIAL);
        b.setBookingStatus(status);
        b.setBookingTimeStart(LocalDateTime.now().minusHours(1));
        b.setBookingTimeEnd(LocalDateTime.now().plusHours(1));
        when(bookings.findByBookingIdAndDeletedAtIsNull(bookingId)).thenReturn(Optional.of(b));
        when(bookings.save(any(Booking.class))).thenAnswer(inv -> inv.getArgument(0));
        return b;
    }

    private void copyIsBookable() {
        when(agents.findByAgentIdAndDeletedAtIsNull(SHOP)).thenReturn(Optional.of(shop()));
        VaultItem copy = new VaultItem();
        copy.setId("copy-1");
        copy.setSerialNumber(SERIAL);
        copy.setStatus("ACTIVE");
        copy.setItem(item("NOVA-EVENT-002"));
        copy.setVault(vault());
        when(copies.findActiveBySerial(SERIAL)).thenReturn(Optional.of(copy));
        when(bindings.findActiveByAgentAndVault(SHOP, VAULT)).thenReturn(Optional.of(new Binding()));
        when(bookings.saveAndFlush(any(Booking.class))).thenAnswer(inv -> {
            Booking b = inv.getArgument(0);
            b.setId("db-new");
            return b;
        });
    }

    private static CreateBookingRequest request(String bookingId, String qr) {
        OffsetDateTime start = OffsetDateTime.now(ZoneOffset.ofHours(7)).plusDays(1)
                .withHour(13).withMinute(0).withSecond(0).withNano(0);
        return new CreateBookingRequest(bookingId, "NOVA-EVENT-002", start, start.plusHours(2),
                "ทดสอบ", null, null, SERIAL, qr);
    }

    private static BookingStatusEvent event(Booking b, String status, String note, LocalDateTime at) {
        BookingStatusEvent e = new BookingStatusEvent();
        e.setBooking(b);
        e.setStatus(status);
        e.setNote(note);
        try {
            Field f = BookingStatusEvent.class.getDeclaredField("occurredAt");
            f.setAccessible(true);
            f.set(e, at);
        } catch (ReflectiveOperationException ex) {
            throw new IllegalStateException(ex);
        }
        return e;
    }

    private static ApiCodeException codeOf(Throwable t) {
        assertThat(t).isInstanceOf(ApiCodeException.class);
        return (ApiCodeException) t;
    }

    // ───────────────────────────── ยกเลิก ─────────────────────────────

    @Nested
    class Cancel {

        /**
         * บั๊กเดิม: แอปยกเลิกใบที่ลูกค้าหยิบของไปแล้วได้ ใบหลุดจากด่านกันจองซ้อน
         * ระบบเชื่อว่ากล่องกลับเข้าตู้ แล้วออก PIN ให้คนถัดไปมาเปิดเจอช่องว่าง
         */
        @ParameterizedTest
        @ValueSource(strings = {"ACTIVE", "OVERDUE"})
        void refusesToCancelAGameBookingWhileTheItemIsOut(String status) {
            Booking b = existing("BK-1", status, "NOVA-EVENT-002");

            Throwable t = org.assertj.core.api.Assertions.catchThrowable(() -> service.cancelBookingFromApi("BK-1"));

            ApiCodeException e = codeOf(t);
            assertThat(e.getCode()).isEqualTo("BOOKING_ITEM_OUT");
            assertThat(e.getStatus()).isEqualTo(HttpStatus.CONFLICT);
            assertThat(b.getBookingStatus()).isEqualTo(status);
            assertThat(iot.sent).isEmpty();
            verify(bookings, never()).save(any());
        }

        /** admin ต้องปิดใบเองได้ เช่น ลูกค้าแจ้งของหาย — กติกาข้างบนใช้กับแอปเท่านั้น */
        @Test
        void adminCanStillCancelAnActiveGameBooking() {
            Booking b = existing("BK-1", "ACTIVE", "NOVA-EVENT-002");

            service.cancelBooking("BK-1");

            assertThat(b.getBookingStatus()).isEqualTo("CANCELLED");
            assertThat(iot.sent).containsExactly("cancel:BK-1");
        }

        @Test
        void cancelsABookingNobodyPickedUpYetAndRevokesItAtTheLocker() {
            Booking b = existing("BK-1", "CONFIRMED", "NOVA-EVENT-002");

            BookingResponse res = service.cancelBookingFromApi("BK-1");

            assertThat(res.bookingStatus()).isEqualTo("CANCELLED");
            assertThat(b.getDeletedAt()).isNotNull();
            assertThat(iot.sent).containsExactly("cancel:BK-1");
        }

        /** session ที่กำลังใช้อยู่ยังจบรอบก่อนเวลาได้ — ตู้ได้ booking/end แล้วรับคืนของต่อเอง */
        @Test
        void stillEndsAnActiveSessionEarly() {
            existing("BK-S", "ACTIVE", SESSION);

            BookingResponse res = service.cancelBookingFromApi("BK-S");

            assertThat(res.bookingStatus()).isEqualTo("CANCELLED");
            assertThat(iot.sent).containsExactly("end:BK-S");
        }

        /**
         * ใบที่จบแล้วห้ามเปลี่ยนเป็น CANCELLED — RETURNED/EXPIRED ถูกเขียนทับแล้วสถิติกับการไล่ย้อนหลังพัง
         * session ที่ยกเลิกแล้วไม่ถูก soft-delete ยังหาเจอ ถ้าไม่กันจะสั่ง booking/end ซ้ำ
         */
        @ParameterizedTest
        @ValueSource(strings = {"RETURNED", "EXPIRED", "FAILED", "CANCELLED"})
        void refusesToCancelAFinishedBooking(String status) {
            Booking b = existing("BK-1", status, SESSION);

            for (Runnable call : List.<Runnable>of(
                    () -> service.cancelBookingFromApi("BK-1"),
                    () -> service.cancelBooking("BK-1"))) {
                Throwable t = org.assertj.core.api.Assertions.catchThrowable(call::run);
                assertThat(codeOf(t).getCode()).isEqualTo("BOOKING_FINISHED");
            }
            assertThat(b.getBookingStatus()).isEqualTo(status);
            assertThat(iot.sent).isEmpty();
        }

        @Test
        void unknownBookingIsANotFoundCode() {
            Throwable t = org.assertj.core.api.Assertions.catchThrowable(() -> service.cancelBookingFromApi("nope"));

            assertThat(codeOf(t).getCode()).isEqualTo("BOOKING_NOT_FOUND");
            assertThat(codeOf(t).getStatus()).isEqualTo(HttpStatus.NOT_FOUND);
        }
    }

    // ───────────────────────────── error code ตอนจอง ─────────────────────────────

    @Nested
    class CreateErrorCodes {

        /** แอปส่งซ้ำหลัง timeout — code นี้บอกว่าครั้งก่อนสำเร็จแล้ว ไม่ใช่ error จริง */
        @Test
        void duplicateBookingId() {
            when(bookings.existsByBookingIdAndDeletedAtIsNull("BK-1")).thenReturn(true);

            Throwable t = org.assertj.core.api.Assertions.catchThrowable(
                    () -> service.createBooking(SHOP, request("BK-1", null)));

            assertThat(codeOf(t).getCode()).isEqualTo("BOOKING_ID_EXISTS");
            assertThat(codeOf(t).getStatus()).isEqualTo(HttpStatus.CONFLICT);
        }

        @Test
        void unknownShop() {
            Throwable t = org.assertj.core.api.Assertions.catchThrowable(
                    () -> service.createBooking("ghost-shop", request(null, null)));

            assertThat(codeOf(t).getCode()).isEqualTo("SHOP_NOT_FOUND");
            assertThat(codeOf(t).getStatus()).isEqualTo(HttpStatus.NOT_FOUND);
        }

        @Test
        void unknownCopy() {
            when(agents.findByAgentIdAndDeletedAtIsNull(SHOP)).thenReturn(Optional.of(shop()));

            Throwable t = org.assertj.core.api.Assertions.catchThrowable(
                    () -> service.createBooking(SHOP, request(null, null)));

            assertThat(codeOf(t).getCode()).isEqualTo("COPY_NOT_FOUND");
        }

        @Test
        void overlappingBooking() {
            copyIsBookable();
            Booking other = new Booking();
            other.setBookingId("BK-OTHER");
            other.setBookingStatus("CONFIRMED");
            when(bookings.findConflicting(anyString(), eq(SERIAL), any(), any())).thenReturn(List.of(other));

            Throwable t = org.assertj.core.api.Assertions.catchThrowable(
                    () -> service.createBooking(SHOP, request(null, null)));

            assertThat(codeOf(t).getCode()).isEqualTo("COPY_ALREADY_BOOKED");
            assertThat(codeOf(t).getStatus()).isEqualTo(HttpStatus.CONFLICT);
            assertThat(iot.sent).isEmpty();
        }

        @Test
        void qrTokenInUse() {
            Booking other = new Booking();
            other.setBookingId("BK-OTHER");
            when(bookings.findOpenByQrToken("qr-1")).thenReturn(List.of(other));

            Throwable t = org.assertj.core.api.Assertions.catchThrowable(
                    () -> service.createBooking(SHOP, request(null, "qr-1")));

            assertThat(codeOf(t).getCode()).isEqualTo("QR_TOKEN_IN_USE");
        }

        @Test
        void endBeforeStart() {
            OffsetDateTime start = OffsetDateTime.now(ZoneOffset.ofHours(7)).plusDays(1);
            CreateBookingRequest req = new CreateBookingRequest(null, "NOVA-EVENT-002", start, start.minusHours(1),
                    "ทดสอบ", null, null, SERIAL, null);

            Throwable t = org.assertj.core.api.Assertions.catchThrowable(() -> service.createBooking(SHOP, req));

            assertThat(codeOf(t).getCode()).isEqualTo("INVALID_TIME_WINDOW");
            assertThat(codeOf(t).getStatus()).isEqualTo(HttpStatus.BAD_REQUEST);
        }

        /** ข้อความเดิมยังอยู่ — ใครที่ match ข้อความอยู่ตอนนี้ไม่พัง */
        @Test
        void keepsTheOldMessageAlongsideTheCode() {
            when(bookings.existsByBookingIdAndDeletedAtIsNull("BK-1")).thenReturn(true);

            assertThatThrownBy(() -> service.createBooking(SHOP, request("BK-1", null)))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("Booking ID already exists: BK-1");
        }
    }

    // ───────────────────────────── สถานะที่ poll ได้ ─────────────────────────────

    @Nested
    class Status {

        private Booking found(String status, List<BookingStatusEvent> timeline) {
            Booking b = existing("BK-1", status, "NOVA-EVENT-002");
            when(bookings.findAllByBookingIdIncludingDeleted("BK-1")).thenReturn(List.of(b));
            when(events.findByBookingIds(anyCollection())).thenReturn(timeline);
            when(events.findByBookingIdOrderByOccurredAtAsc("db-BK-1")).thenReturn(timeline);
            return b;
        }

        /** event ชี้ใบเดียวกับที่ found() คืน (จับคู่ด้วย DB id) */
        private Booking ref() {
            Booking b = new Booking();
            b.setId("db-BK-1");
            return b;
        }

        /** ใบที่ยกเลิกแล้วถูก soft-delete — ต้องยังเห็นเป็น CANCELLED ไม่ใช่ 404 */
        @Test
        void aCancelledBookingIsStillVisible() {
            Booking b = found("CANCELLED", List.of());
            b.setDeletedAt(LocalDateTime.now());

            assertThat(service.getBooking("BK-1")).map(BookingResponse::bookingStatus).contains("CANCELLED");
        }

        @Test
        void reportsWhenTheBookingEnteredItsCurrentStatus() {
            LocalDateTime created = LocalDateTime.of(2030, 1, 15, 12, 0);
            LocalDateTime pickedUp = LocalDateTime.of(2030, 1, 15, 13, 5);
            Booking b = ref();
            found("ACTIVE", List.of(
                    event(b, "PENDING", "PIN: 123456", created),
                    event(b, "CONFIRMED", null, created.plusSeconds(3)),
                    event(b, "ANOMALY:wrong_tag", "x", pickedUp.minusMinutes(1)),
                    event(b, "ACTIVE", null, pickedUp)));

            BookingResponse res = service.getBooking("BK-1").orElseThrow();

            assertThat(res.statusChangedAt()).isEqualTo(pickedUp.atOffset(ZoneOffset.ofHours(7)));
            assertThat(res.failureReason()).isNull();
        }

        @Test
        void explainsAFailureWithTheLockersError() {
            Booking b = ref();
            found("FAILED", List.of(
                    event(b, "PENDING", "PIN: 123456", LocalDateTime.of(2030, 1, 15, 12, 0)),
                    event(b, "FAILED", "slot_full", LocalDateTime.of(2030, 1, 15, 12, 0, 4))));

            assertThat(service.getBooking("BK-1").orElseThrow().failureReason()).isEqualTo("slot_full");
        }

        /** PIN อยู่ใน note ของ PENDING ให้ admin ดู — ห้ามหลุดออกทาง timeline API */
        @Test
        void timelineNeverCarriesThePin() {
            Booking b = ref();
            found("CONFIRMED", List.of(
                    event(b, "PENDING", "PIN: 123456", LocalDateTime.of(2030, 1, 15, 12, 0)),
                    event(b, "CONFIRMED", null, LocalDateTime.of(2030, 1, 15, 12, 0, 3))));

            List<BookingEventResponse> timeline = service.getBookingEvents("BK-1");

            assertThat(timeline).extracting(BookingEventResponse::status).containsExactly("PENDING", "CONFIRMED");
            assertThat(timeline).extracting(BookingEventResponse::note).containsOnlyNulls();
        }
    }

    // ───────────────────────────── ดึงรายการของร้าน ─────────────────────────────

    @Nested
    class ShopList {

        @Test
        void rejectsAnUnknownStatusInsteadOfReturningNothing() {
            when(agents.findByAgentIdAndDeletedAtIsNull(SHOP)).thenReturn(Optional.of(shop()));

            Throwable t = org.assertj.core.api.Assertions.catchThrowable(
                    () -> service.findShopBookings(SHOP, List.of("ACTIVE", "DONE"), null, null));

            assertThat(codeOf(t).getCode()).isEqualTo("INVALID_STATUS");
        }

        @Test
        void acceptsLowerCaseStatusesAndPassesThemUppercased() {
            when(agents.findByAgentIdAndDeletedAtIsNull(SHOP)).thenReturn(Optional.of(shop()));

            service.findShopBookings(SHOP, List.of("active", " overdue "), null, null);

            verify(bookings).findShopBookings(eq(SHOP), eq(false), eq(List.of("ACTIVE", "OVERDUE")), any(), any());
        }

        @Test
        void noStatusMeansAll() {
            when(agents.findByAgentIdAndDeletedAtIsNull(SHOP)).thenReturn(Optional.of(shop()));

            service.findShopBookings(SHOP, null, null, null);

            verify(bookings).findShopBookings(eq(SHOP), eq(true), anyCollection(), any(), any());
        }

        @Test
        void rejectsAWindowThatEndsBeforeItStarts() {
            when(agents.findByAgentIdAndDeletedAtIsNull(SHOP)).thenReturn(Optional.of(shop()));
            OffsetDateTime from = OffsetDateTime.of(2030, 1, 15, 0, 0, 0, 0, ZoneOffset.ofHours(7));

            Throwable t = org.assertj.core.api.Assertions.catchThrowable(
                    () -> service.findShopBookings(SHOP, null, from, from.minusDays(1)));

            assertThat(codeOf(t).getCode()).isEqualTo("INVALID_TIME_WINDOW");
        }

        @Test
        void unknownShop() {
            Throwable t = org.assertj.core.api.Assertions.catchThrowable(
                    () -> service.findShopBookings("ghost", null, null, null));

            assertThat(codeOf(t).getCode()).isEqualTo("SHOP_NOT_FOUND");
            verify(bookings, never()).findShopBookings(anyString(), anyBoolean(), anyCollection(), any(), any());
        }
    }
}
