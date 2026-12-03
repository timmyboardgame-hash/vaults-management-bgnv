package com.vault.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.vault.entity.Agent;
import com.vault.exception.GlobalExceptionHandler;
import com.vault.repository.AgentRepository;
import com.vault.repository.BindingRepository;
import com.vault.repository.BookingRepository;
import com.vault.repository.BookingStatusEventRepository;
import com.vault.repository.VaultItemRepository;
import com.vault.service.AwsIotService;
import com.vault.service.BookingIdGenerator;
import com.vault.service.BookingService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * query string ของ GET /shops/{shopId}/bookings ตามที่แอปจะส่งมาจริง — ผ่าน Spring MVC binding
 */
class BookingControllerQueryParamTest {

    private final BookingRepository bookings = mock(BookingRepository.class);
    private final AgentRepository agents = mock(AgentRepository.class);
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        BookingService service = new BookingService(bookings, mock(BookingStatusEventRepository.class), agents,
                mock(VaultItemRepository.class), mock(BindingRepository.class),
                new AwsIotService(Optional.empty(), Optional.empty(), new ObjectMapper()),
                new BookingIdGenerator(bookings), new com.vault.service.VaultStatusService(mock(com.vault.repository.VaultStatusRepository.class), mock(com.vault.repository.VaultRepository.class), 35), List.of("SESSION-PASS"));
        BookingController controller = new BookingController(service);
        ReflectionTestUtils.setField(controller, "iotCallbackSecret", "test");
        mvc = MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new GlobalExceptionHandler()).build();

        Agent shop = new Agent();
        shop.setAgentId("shop-1");
        when(agents.findByAgentIdAndDeletedAtIsNull("shop-1")).thenReturn(Optional.of(shop));
        when(bookings.findShopBookings(any(), anyBoolean(), any(), any(), any())).thenReturn(List.of());
    }

    @SuppressWarnings("unchecked")
    @Test
    void splitsCommaSeparatedStatusesAndReadsAnEncodedOffset() throws Exception {
        mvc.perform(get("/api/v1/shops/shop-1/bookings")
                        .queryParam("status", "ACTIVE,OVERDUE")
                        .queryParam("from", "2026-11-20T00:00:00+07:00")
                        .queryParam("to", "2026-11-20T17:00:00Z"))
                .andExpect(status().isOk());

        ArgumentCaptor<Collection<String>> statuses = ArgumentCaptor.forClass(Collection.class);
        ArgumentCaptor<LocalDateTime> from = ArgumentCaptor.forClass(LocalDateTime.class);
        ArgumentCaptor<LocalDateTime> to = ArgumentCaptor.forClass(LocalDateTime.class);
        verify(bookings).findShopBookings(eq("shop-1"), eq(false), statuses.capture(), from.capture(), to.capture());

        assertThat(statuses.getValue()).containsExactly("ACTIVE", "OVERDUE");
        assertThat(from.getValue()).isEqualTo(LocalDateTime.of(2026, 11, 20, 0, 0));
        // 17:00Z = เที่ยงคืนวันถัดไปเวลาไทย — เก็บและเทียบเป็นเวลาไทยเสมอ
        assertThat(to.getValue()).isEqualTo(LocalDateTime.of(2026, 11, 21, 0, 0));
    }

    /** ไม่ได้ encode + → ถูกอ่านเป็นช่องว่าง ต้องได้ 400 ที่บอกชื่อ parameter ไม่ใช่ 500 */
    @Test
    void anUnencodedPlusIsABadRequestNotAServerError() throws Exception {
        mvc.perform(get("/api/v1/shops/shop-1/bookings?from=2026-11-20T00:00:00 07:00"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_PARAMETER"))
                .andExpect(jsonPath("$.field").value("from"));
    }

    @Test
    void unknownBookingIsACoded404() throws Exception {
        mvc.perform(get("/api/v1/bookings/BK-NOPE"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("BOOKING_NOT_FOUND"))
                .andExpect(jsonPath("$.error").value("Booking not found: BK-NOPE"));
    }
}
