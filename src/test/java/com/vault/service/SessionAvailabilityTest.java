package com.vault.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.vault.dto.CreateBookingRequest;
import com.vault.dto.SessionAvailabilityResponse;
import com.vault.dto.SessionAvailabilityResponse.Pass;
import com.vault.dto.SessionAvailabilityResponse.Window;
import com.vault.entity.Agent;
import com.vault.entity.Booking;
import com.vault.entity.Item;
import com.vault.entity.Vault;
import com.vault.entity.VaultItem;
import com.vault.exception.ApiCodeException;
import com.vault.repository.AgentRepository;
import com.vault.repository.BindingRepository;
import com.vault.repository.BookingRepository;
import com.vault.repository.BookingStatusEventRepository;
import com.vault.repository.VaultItemRepository;
import com.vault.repository.VaultRepository;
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
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

/** ช่วงว่างของบัตรเหมา — ยิง query จริง และพิสูจน์ว่าช่วงที่บอกว่าว่างจองได้จริง */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
class SessionAvailabilityTest {

    private static final String SESSION = "SESSION-PASS";
    private static final ZoneOffset TH = ZoneOffset.ofHours(7);
    private static final LocalDateTime DAY =
            LocalDateTime.now(ZoneId.of("Asia/Bangkok")).toLocalDate().plusDays(2).atStartOfDay();

    @DynamicPropertySource
    static void sqlite(DynamicPropertyRegistry r) throws Exception {
        Path db = Files.createTempFile("session-availability-", ".db");
        db.toFile().deleteOnExit();
        r.add("spring.datasource.url", () -> "jdbc:sqlite:" + db);
        r.add("spring.jpa.hibernate.ddl-auto", () -> "create-drop");
    }

    @Autowired TestEntityManager em;
    @Autowired AgentRepository agents;
    @Autowired VaultRepository vaults;
    @Autowired com.vault.repository.VaultStatusRepository statuses;
    @Autowired BindingRepository bindings;
    @Autowired BookingRepository bookings;
    @Autowired BookingStatusEventRepository events;
    @Autowired VaultItemRepository copies;

    private BookingService booking;
    private VaultStatusService health;
    private SessionAvailabilityService service;
    private Agent shop;
    private Vault vault;
    private Item pass, game;

    @BeforeEach
    void setUp() {
        health = new VaultStatusService(statuses, vaults, 35);
        AwsIotService iot = new AwsIotService(Optional.empty(), Optional.empty(), new ObjectMapper());
        booking = new BookingService(bookings, events, agents, copies, bindings, iot,
                new BookingIdGenerator(bookings), health, List.of(SESSION));
        BindingService binding = new BindingService(bindings, agents, vaults, copies, bookings, booking, health,
                new VaultSlotService(copies, vaults, List.of(SESSION)), List.of(SESSION));
        service = new SessionAvailabilityService(copies, bookings, binding, List.of(SESSION));

        shop = new Agent();
        shop.setAgentId("shop-a");
        shop.setAgentName("A");
        shop.setAgentStatus("ENABLE");
        em.persist(shop);
        vault = new Vault();
        vault.setVaultId("vault-1");
        vault.setVaultName("V");
        vault.setVaultStatus("ENABLE");
        vault.setVaultSlot(8);
        em.persist(vault);
        pass = item(SESSION);
        game = item("CATAN");
        copy("S-2", pass, "ACTIVE");
        copy("S-1", pass, "ACTIVE");
        copy("GAME", game, "ACTIVE");
        copy("S-OFF", pass, "INACTIVE");
        em.flush();
        binding.bindFromApi("shop-a", "vault-1");
    }

    private Item item(String id) {
        Item i = new Item();
        i.setItemId(id);
        i.setItemNameEn(id);
        i.setItemNameTh(id);
        i.setItemImageUrl("-");
        i.setItemStatus("ACTIVE");
        return em.persist(i);
    }

    private void copy(String serial, Item item, String status) {
        VaultItem c = new VaultItem();
        c.setSerialNumber(serial);
        c.setItem(item);
        c.setVault(vault);
        c.setStatus(status);
        em.persist(c);
    }

    private void booked(String serial, String status, int from, int to) {
        Booking b = new Booking();
        b.setBookingId(serial + "-" + from + "-" + status);
        b.setAgent(shop);
        b.setItem(pass);
        b.setVault(vault);
        b.setSerialNumber(serial);
        b.setBookingStatus(status);
        b.setBookingTimeStart(DAY.plusHours(from));
        b.setBookingTimeEnd(DAY.plusHours(to));
        em.persistAndFlush(b);
    }

    private static OffsetDateTime at(int hour) { return DAY.plusHours(hour).atOffset(TH); }

    private List<Window> available(String serial, int from, int to) {
        return service.find("vault-1", at(from), at(to)).passes().stream()
                .filter(p -> p.serialNumber().equals(serial)).findFirst().orElseThrow().available();
    }

    private static Window w(int from, int to) { return new Window(at(from), at(to)); }

    @Test
    void listsOnlyUsablePassesOfTheVaultInOrder() {
        SessionAvailabilityResponse r = service.find("vault-1", at(10), at(20));

        assertThat(r.boundShopId()).isEqualTo("shop-a");
        assertThat(r.passes()).extracting(Pass::serialNumber).containsExactly("S-1", "S-2");
        assertThat(r.passes()).allSatisfy(p -> assertThat(p.available()).containsExactly(w(10, 20)));
    }

    /** ใบหนึ่งเต็มไม่กระทบอีกใบ — ตู้เดียวเปิดหลายรอบพร้อมกันได้ */
    @Test
    void cutsOutBookedWindowsPerPass() {
        booked("S-1", "CONFIRMED", 12, 14);
        booked("S-1", "PENDING", 14, 15);
        booked("S-1", "ACTIVE", 17, 18);

        assertThat(available("S-1", 10, 20)).containsExactly(w(10, 12), w(15, 17), w(18, 20));
        assertThat(available("S-2", 10, 20)).containsExactly(w(10, 20));
    }

    @Test
    void handlesBookingsThatSpillOverTheEdges() {
        booked("S-1", "CONFIRMED", 8, 11);
        booked("S-1", "CONFIRMED", 19, 22);

        assertThat(available("S-1", 10, 20)).containsExactly(w(11, 19));
        assertThat(available("S-1", 9, 10)).isEmpty();
    }

    @Test
    void finishedBookingsDoNotCount() {
        for (String s : List.of("RETURNED", "CANCELLED", "FAILED", "EXPIRED")) booked("S-1", s, 12, 14);

        assertThat(available("S-1", 10, 20)).containsExactly(w(10, 20));
    }

    /** ของรอบก่อนยังคืนไม่ครบ ใบนี้จองไม่ได้สักช่วง แม้รอบนั้นจะจบก่อนช่วงที่ถาม */
    @Test
    void anOverduePassHasNothingFree() {
        booked("S-1", "OVERDUE", -40, -38);

        assertThat(available("S-1", 10, 20)).isEmpty();
        assertThat(available("S-2", 10, 20)).containsExactly(w(10, 20));
    }

    /** ช่วงที่บอกว่าว่างต้องจองผ่านจริงทั้งช่วง และจองแล้วหายไปจากผลลัพธ์ */
    @Test
    void everyWindowOfferedCanActuallyBeBooked() {
        booked("S-1", "CONFIRMED", 12, 14);

        for (Window free : available("S-1", 10, 20)) {
            booking.createBooking("shop-a", new CreateBookingRequest(null, SESSION, free.start(), free.end(),
                    "t", null, null, "S-1", null));
        }

        assertThat(available("S-1", 10, 20)).isEmpty();
    }

    @Test
    void neverOffersThePast() {
        OffsetDateTime before = OffsetDateTime.now(TH).minusSeconds(1);
        SessionAvailabilityResponse r = service.find("vault-1", before.minusHours(5), before.plusHours(5));

        assertThat(r.from()).isAfterOrEqualTo(before.minusSeconds(1));
        assertThat(r.passes().get(0).available().get(0).start()).isEqualTo(r.from());
        assertThat(service.find("vault-1", null, null).to()).isAfter(before.plusHours(23));
    }

    @Test
    void rejectsBadInput() {
        OffsetDateTime now = OffsetDateTime.now(TH);
        assertThat(codeOf(() -> service.find("ghost", null, null))).isEqualTo("VAULT_NOT_FOUND");
        assertThat(codeOf(() -> service.find("vault-1", at(12), at(12)))).isEqualTo("INVALID_TIME_WINDOW");
        assertThat(codeOf(() -> service.find("vault-1", at(0), at(24 * 32)))).isEqualTo("INVALID_TIME_WINDOW");
        assertThat(codeOf(() -> service.find("vault-1", now.minusDays(2), now.minusDays(1)))).isEqualTo("INVALID_TIME_WINDOW");
    }

    private static String codeOf(org.assertj.core.api.ThrowableAssert.ThrowingCallable call) {
        return catchThrowableOfType(ApiCodeException.class, call).getCode();
    }
}
