package com.vault.repository;

import com.vault.entity.Agent;
import com.vault.entity.Booking;
import com.vault.entity.Item;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.autoconfigure.orm.jpa.TestEntityManager;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * GET /shops/{shopId}/bookings — กรองด้วย JPQL บน SQLite ตัวเดียวกับ production
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
class BookingShopListQueryTest {

    private static final LocalDateTime DAY = LocalDateTime.of(2030, 1, 15, 0, 0);
    private static final LocalDateTime FAR_PAST = LocalDateTime.of(1970, 1, 1, 0, 0);
    private static final LocalDateTime FAR_FUTURE = LocalDateTime.of(9999, 12, 31, 0, 0);

    @DynamicPropertySource
    static void sqlite(DynamicPropertyRegistry r) throws Exception {
        Path db = Files.createTempFile("booking-shop-list-", ".db");
        db.toFile().deleteOnExit();
        r.add("spring.datasource.url", () -> "jdbc:sqlite:" + db);
        r.add("spring.jpa.hibernate.ddl-auto", () -> "create-drop");
    }

    @Autowired TestEntityManager em;
    @Autowired BookingRepository bookings;

    private Agent shop;
    private Agent otherShop;
    private Item item;

    @BeforeEach
    void seed() {
        shop = agent("shop-1");
        otherShop = agent("shop-2");
        item = new Item();
        item.setItemId("NOVA-EVENT-002");
        item.setItemNameEn("Nova");
        item.setItemNameTh("โนวา");
        item.setItemImageUrl("-");
        item.setItemStatus("ACTIVE");
        em.persist(item);
    }

    private Agent agent(String id) {
        Agent a = new Agent();
        a.setAgentId(id);
        a.setAgentName(id);
        a.setAgentStatus("ENABLE");
        em.persist(a);
        return a;
    }

    private Booking booked(Agent owner, String id, String status, LocalDateTime start, LocalDateTime end,
                           boolean deleted) {
        Booking b = new Booking();
        b.setBookingId(id);
        b.setAgent(owner);
        b.setItem(item);
        b.setSerialNumber("SN-" + id);
        b.setBookingStatus(status);
        b.setBookingTimeStart(start);
        b.setBookingTimeEnd(end);
        if (deleted) b.setDeletedAt(start);
        em.persist(b);
        em.flush();
        return b;
    }

    private List<String> query(List<String> statuses, LocalDateTime from, LocalDateTime to) {
        boolean any = statuses.isEmpty();
        return bookings.findShopBookings("shop-1", any, any ? List.of("-") : statuses, from, to)
                .stream().map(Booking::getBookingId).toList();
    }

    @Test
    void onlyReturnsTheShopsOwnBookings() {
        booked(shop, "mine", "CONFIRMED", DAY.withHour(10), DAY.withHour(12), false);
        booked(otherShop, "theirs", "CONFIRMED", DAY.withHour(10), DAY.withHour(12), false);

        assertThat(query(List.of(), FAR_PAST, FAR_FUTURE)).containsExactly("mine");
    }

    /** ใบข้ามคืนต้องโผล่ในหน้า "วันนี้" ด้วย — ไม่ใช่นับเฉพาะใบที่เริ่มในช่วง */
    @Test
    void includesBookingsThatOverlapTheWindowNotJustThoseStartingInIt() {
        booked(shop, "overnight", "ACTIVE", DAY.minusDays(1).withHour(22), DAY.withHour(2), false);
        booked(shop, "today", "CONFIRMED", DAY.withHour(10), DAY.withHour(12), false);
        booked(shop, "yesterday", "RETURNED", DAY.minusDays(1).withHour(10), DAY.minusDays(1).withHour(12), false);
        booked(shop, "tomorrow", "PENDING", DAY.plusDays(1).withHour(10), DAY.plusDays(1).withHour(12), false);

        assertThat(query(List.of(), DAY, DAY.plusDays(1))).containsExactlyInAnyOrder("overnight", "today");
    }

    /** จบพอดีตอนเริ่มช่วง = ไม่ทับ (เหมือนกติกาจองต่อกัน) */
    @Test
    void touchingTheEdgeIsNotOverlapping() {
        booked(shop, "ends-at-midnight", "RETURNED", DAY.minusDays(1).withHour(20), DAY, false);

        assertThat(query(List.of(), DAY, DAY.plusDays(1))).isEmpty();
    }

    @Test
    void filtersByStatus() {
        booked(shop, "active", "ACTIVE", DAY.withHour(10), DAY.withHour(12), false);
        booked(shop, "overdue", "OVERDUE", DAY.withHour(8), DAY.withHour(9), false);
        booked(shop, "done", "RETURNED", DAY.withHour(6), DAY.withHour(7), false);

        assertThat(query(List.of("ACTIVE", "OVERDUE"), FAR_PAST, FAR_FUTURE))
                .containsExactlyInAnyOrder("active", "overdue");
    }

    /** ยกเลิกแล้วถูก soft-delete แต่แอปต้องเห็นว่าใบของตัวเองจบแบบไหน · แถวที่ลบด้วยเหตุอื่นไม่โผล่ */
    @Test
    void includesCancelledBookingsButNotOtherDeletedRows() {
        booked(shop, "cancelled", "CANCELLED", DAY.withHour(10), DAY.withHour(12), true);
        booked(shop, "removed", "PENDING", DAY.withHour(10), DAY.withHour(12), true);

        assertThat(query(List.of(), FAR_PAST, FAR_FUTURE)).containsExactly("cancelled");
    }

    @Test
    void newestStartFirst() {
        booked(shop, "early", "RETURNED", DAY.withHour(8), DAY.withHour(9), false);
        booked(shop, "late", "CONFIRMED", DAY.withHour(18), DAY.withHour(19), false);

        assertThat(query(List.of(), FAR_PAST, FAR_FUTURE)).containsExactly("late", "early");
    }
}
