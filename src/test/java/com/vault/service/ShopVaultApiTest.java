package com.vault.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.vault.controller.ShopController;
import com.vault.dto.UnbindVaultResponse;
import com.vault.dto.VaultUsageResponse;
import com.vault.entity.Agent;
import com.vault.entity.Binding;
import com.vault.entity.Booking;
import com.vault.entity.Item;
import com.vault.entity.Vault;
import com.vault.entity.VaultItem;
import com.vault.exception.ApiCodeException;
import com.vault.exception.GlobalExceptionHandler;
import com.vault.repository.AgentRepository;
import com.vault.repository.BindingRepository;
import com.vault.repository.BookingRepository;
import com.vault.repository.BookingStatusEventRepository;
import com.vault.repository.VaultItemRepository;
import com.vault.repository.VaultRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.autoconfigure.orm.jpa.TestEntityManager;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** แอปสร้างร้าน ดูตู้ว่าง ผูก/ถอดตู้เอง — ยิง query จริงบน SQLite (ไฟล์ชั่วคราว) */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
class ShopVaultApiTest {

    private static final String SESSION = "SESSION-PASS";

    @DynamicPropertySource
    static void sqlite(DynamicPropertyRegistry r) throws Exception {
        Path db = Files.createTempFile("shop-vault-", ".db");
        db.toFile().deleteOnExit();
        r.add("spring.datasource.url", () -> "jdbc:sqlite:" + db);
        r.add("spring.jpa.hibernate.ddl-auto", () -> "create-drop");
    }

    private static final class IotSpy extends AwsIotService {
        final List<String> sent = new ArrayList<>();
        IotSpy() { super(Optional.empty(), Optional.empty(), new ObjectMapper()); }
        @Override public void publishBookingCancel(String thing, String id, String req) { sent.add("cancel:" + id); }
        @Override public void publishBookingEnd(String thing, String id, String req) { sent.add("end:" + id); }
    }

    @Autowired TestEntityManager em;
    @Autowired AgentRepository agents;
    @Autowired VaultRepository vaults;
    @Autowired com.vault.repository.VaultStatusRepository statuses;
    @Autowired BindingRepository bindings;
    @Autowired BookingRepository bookings;
    @Autowired BookingStatusEventRepository events;
    @Autowired VaultItemRepository copies;

    private final IotSpy iot = new IotSpy();
    private AgentService shops;
    private BindingService service;
    private ShopClosingService closing;
    private BookingService booking;
    private VaultStatusService health;
    private MockMvc mvc;
    private Agent a, b;
    private Vault vault;
    private Item game, pass;

    @BeforeEach
    void setUp() {
        health = new VaultStatusService(statuses, vaults, 35);
        booking = new BookingService(bookings, events, agents, copies, bindings, iot,
                new BookingIdGenerator(bookings), health, List.of(SESSION));
        shops = new AgentService(agents);
        service = new BindingService(bindings, agents, vaults, copies, bookings, booking, health, List.of(SESSION));
        closing = new ShopClosingService(agents, bindings, bookings, copies, booking, health, List.of(SESSION));
        mvc = MockMvcBuilders.standaloneSetup(new ShopController(shops, service, closing),
                        new com.vault.controller.AgentController(shops, closing))
                .setControllerAdvice(new GlobalExceptionHandler()).build();
        a = shop("shop-a");
        b = shop("shop-b");
        vault = vault("vault-1", "ENABLE");
        game = item("CATAN");
        pass = item(SESSION);
    }

    private Agent shop(String id) {
        Agent x = new Agent();
        x.setAgentId(id);
        x.setAgentName(id);
        x.setAgentStatus("ENABLE");
        return em.persistAndFlush(x);
    }

    private Vault vault(String id, String status) {
        Vault v = new Vault();
        v.setVaultId(id);
        v.setVaultName(id);
        v.setVaultStatus(status);
        v.setVaultSlot(8);
        return em.persistAndFlush(v);
    }

    private Item item(String id) {
        Item i = new Item();
        i.setItemId(id);
        i.setItemNameEn(id);
        i.setItemNameTh(id);
        i.setItemImageUrl("-");
        i.setItemStatus("ACTIVE");
        return em.persistAndFlush(i);
    }

    private VaultItem copy(String serial, Item item, Agent owner) {
        VaultItem c = new VaultItem();
        c.setSerialNumber(serial);
        c.setItem(item);
        c.setVault(vault);
        c.setOwnerAgent(owner);
        c.setStatus("ACTIVE");
        return em.persistAndFlush(c);
    }

    private void booked(Agent owner, String id, Item item, String status) {
        Booking x = new Booking();
        x.setBookingId(id);
        x.setAgent(owner);
        x.setItem(item);
        x.setVault(vault);
        x.setSerialNumber("SN-" + id);
        x.setBookingStatus(status);
        x.setBookingTimeStart(LocalDateTime.now().plusHours(1));
        x.setBookingTimeEnd(LocalDateTime.now().plusHours(2));
        em.persistAndFlush(x);
    }

    private String codeOf(org.assertj.core.api.ThrowableAssert.ThrowingCallable call) {
        ApiCodeException e = catchThrowableOfType(ApiCodeException.class, call);
        assertThat(e).as("expected a coded error").isNotNull();
        return e.getCode();
    }

    private String usageOf(String vaultId) {
        return service.getVault(vaultId).orElseThrow().usage();
    }

    // ───────────────────────────── ร้าน ─────────────────────────────

    @Test
    void postCreatesAndPutUpdatesTheSameShop() throws Exception {
        mvc.perform(post("/api/v1/shops").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"shopId\":\"shop-new\",\"shopName\":\"ร้านใหม่\",\"phone\":\"021234567\",\"address\":\"สยาม\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.shopId").value("shop-new"))
                .andExpect(jsonPath("$.phone").value("021234567"))
                .andExpect(jsonPath("$.createdAt").isNotEmpty())
                .andExpect(jsonPath("$.id").doesNotExist());

        // ส่งมาแค่บางช่อง: ช่องที่ไม่ส่งอยู่เหมือนเดิม · "" = ล้าง
        mvc.perform(put("/api/v1/shops/shop-new").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"shopName\":\"ชื่อใหม่\",\"address\":\"\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.shopName").value("ชื่อใหม่"))
                .andExpect(jsonPath("$.phone").value("021234567"))
                .andExpect(jsonPath("$.address").isEmpty());
    }

    /** ส่ง POST ซ้ำหลัง timeout: ได้ code ที่บอกว่ามีแล้ว และข้อมูลเดิมไม่ถูกเขียนทับ */
    @Test
    void creatingAnExistingShopIsAConflictAndChangesNothing() throws Exception {
        mvc.perform(post("/api/v1/shops").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"shopId\":\"shop-a\",\"shopName\":\"ทับ\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SHOP_ALREADY_EXISTS"));

        assertThat(shops.getShop("shop-a").shopName()).isEqualTo("shop-a");
        assertThat(agents.findAll()).filteredOn(x -> "shop-a".equals(x.getAgentId())).hasSize(1);
    }

    /** PUT ไม่สร้างร้าน — รหัสพิมพ์ผิดต้องไม่กลายเป็นร้านใหม่ */
    @Test
    void updatingOrReadingAnUnknownShopIsNotFound() throws Exception {
        mvc.perform(put("/api/v1/shops/ghost").contentType(MediaType.APPLICATION_JSON).content("{\"shopName\":\"x\"}"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("SHOP_NOT_FOUND"));
        mvc.perform(get("/api/v1/shops/ghost"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("SHOP_NOT_FOUND"));
        assertThat(agents.existsByAgentIdAndDeletedAtIsNull("ghost")).isFalse();
    }

    @Test
    void rejectsAShopWithoutANameOrWithAnUnusableId() throws Exception {
        mvc.perform(post("/api/v1/shops").contentType(MediaType.APPLICATION_JSON).content("{\"shopId\":\"shop-new\"}"))
                .andExpect(status().isBadRequest());
        mvc.perform(post("/api/v1/shops").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"shopId\":\"ร้าน 1\",\"shopName\":\"x\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_SHOP_ID"));
    }

    // ───────────────────────────── ผูก ─────────────────────────────

    @Test
    void bindingIsRepeatableAndShowsUpInEveryView() {
        assertThat(service.listVaults("available", null)).extracting(VaultUsageResponse::vaultId).containsExactly("vault-1");

        service.bindFromApi("shop-a", "vault-1");
        VaultUsageResponse again = service.bindFromApi("shop-a", "vault-1");

        assertThat(again.usage()).isEqualTo("BOUND");
        assertThat(again.boundShopId()).isEqualTo("shop-a");
        assertThat(bindings.findActiveByVaultId("vault-1")).hasSize(1);
        assertThat(service.listVaults("AVAILABLE", null)).isEmpty();
        assertThat(service.listVaults(null, null)).extracting(VaultUsageResponse::boundShopId).containsExactly("shop-a");
        assertThat(service.listShopVaults("shop-a")).hasSize(1);
        assertThat(service.listShopVaults("shop-b")).isEmpty();
    }

    /** 1 ตู้ 1 ร้าน — ทั้งจากแอปและหน้า admin */
    @Test
    void aVaultBelongsToOneShopOnly() {
        service.bindFromApi("shop-a", "vault-1");

        assertThat(codeOf(() -> service.bindFromApi("shop-b", "vault-1"))).isEqualTo("VAULT_ALREADY_BOUND");
        assertThat(codeOf(() -> service.bindAgentToVault("shop-b", "vault-1"))).isEqualTo("VAULT_ALREADY_BOUND");
    }

    /** ตู้ที่ผูกสองร้านไว้ก่อนมีกติกา: ร้านที่ผูกอยู่แล้วส่งซ้ำได้ ไม่โดนตัดสิทธิ์ */
    @Test
    void legacyDoubleBindingsKeepWorking() {
        for (Agent s : List.of(a, b)) {
            Binding x = new Binding();
            x.setAgent(s);
            x.setVault(vault);
            x.setStatus("ACTIVE");
            em.persistAndFlush(x);
        }

        assertThat(service.bindFromApi("shop-a", "vault-1").boundShopId()).isEqualTo("shop-a");
        assertThat(service.bindFromApi("shop-b", "vault-1").boundShopId()).isEqualTo("shop-b");
        assertThat(bindings.findActiveByVaultId("vault-1")).hasSize(2);
    }

    @Test
    void aDisabledVaultCannotBeBoundAndIsNotAvailable() {
        vault("vault-off", "DISABLE");

        assertThat(codeOf(() -> service.bindFromApi("shop-a", "vault-off"))).isEqualTo("VAULT_DISABLED");
        assertThat(service.listVaults("AVAILABLE", null)).extracting(VaultUsageResponse::vaultId).containsExactly("vault-1");
        assertThat(service.listVaults("DISABLED", null)).extracting(VaultUsageResponse::vaultId).containsExactly("vault-off");
    }

    @Test
    void unknownThingsAreCoded() {
        assertThat(codeOf(() -> service.bindFromApi("ghost", "vault-1"))).isEqualTo("SHOP_NOT_FOUND");
        assertThat(codeOf(() -> service.bindFromApi("shop-a", "ghost"))).isEqualTo("VAULT_NOT_FOUND");
        assertThat(codeOf(() -> service.listVaults("FREE", null))).isEqualTo("INVALID_USAGE");
    }

    // ───────────────────────────── กล่องของร้านเดิมค้างในตู้ ─────────────────────────────

    @Test
    void refusesAVaultHoldingAnotherShopsRegisteredCopy() {
        copy("SN-1", game, a);

        assertThat(codeOf(() -> service.bindFromApi("shop-b", "vault-1"))).isEqualTo("VAULT_HAS_OTHER_SHOP_ITEMS");
        assertThat(codeOf(() -> service.bindAgentToVault("shop-b", "vault-1"))).isEqualTo("VAULT_HAS_OTHER_SHOP_ITEMS");
        assertThat(service.bindFromApi("shop-a", "vault-1").usage()).isEqualTo("BOUND");
    }

    /** กล่องที่ admin ใส่ไม่มีเจ้าของบันทึก — เป็นของร้านที่ผูกล่าสุด (กล่องบน production เป็นแบบนี้) */
    @Test
    void copiesWithoutAnOwnerBelongToTheLastBoundShop() {
        service.bindFromApi("shop-a", "vault-1");
        VaultItem c = copy("SN-1", game, null);
        service.unbindFromApi("shop-a", "vault-1");

        assertThat(codeOf(() -> service.bindFromApi("shop-b", "vault-1"))).isEqualTo("VAULT_HAS_OTHER_SHOP_ITEMS");
        assertThat(usageOf("vault-1")).isEqualTo("AVAILABLE");

        // เอากล่องออกแล้วผูกได้
        c.setDeletedAt(LocalDateTime.now());
        em.persistAndFlush(c);
        assertThat(service.bindFromApi("shop-b", "vault-1").boundShopId()).isEqualTo("shop-b");
    }

    @Test
    void theSameShopCanComeBackToItsOwnCopies() {
        service.bindFromApi("shop-a", "vault-1");
        copy("SN-1", game, null);
        service.unbindFromApi("shop-a", "vault-1");

        assertThat(service.bindFromApi("shop-a", "vault-1").usage()).isEqualTo("BOUND");
    }

    /** ตู้ใหม่ที่ admin เตรียมกล่องไว้ก่อนส่งมอบ และบัตรเหมาประจำตู้ ไม่ขวาง */
    @Test
    void aPreparedNewVaultAndItsSessionPassesDoNotBlock() {
        copy("SN-1", game, null);
        assertThat(service.bindFromApi("shop-a", "vault-1").usage()).isEqualTo("BOUND");

        vault = vault("vault-2", "ENABLE");
        copy("SESSION-1", pass, null);
        service.bindFromApi("shop-a", "vault-2");
        service.unbindFromApi("shop-a", "vault-2");
        assertThat(service.bindFromApi("shop-b", "vault-2").boundShopId()).isEqualTo("shop-b");
    }

    // ───────────────────────────── ถอด ─────────────────────────────

    /** ของยังอยู่กับลูกค้า → ถอดไม่ได้ และใบอื่นต้องไม่ถูกยกเลิกไปก่อน */
    @ParameterizedTest
    @ValueSource(strings = {"ACTIVE", "OVERDUE"})
    void refusesToUnbindWhileItemsAreOut(String status) {
        service.bindFromApi("shop-a", "vault-1");
        booked(a, "waiting", game, "CONFIRMED");
        booked(a, "out", game, status);

        assertThat(codeOf(() -> service.unbindFromApi("shop-a", "vault-1"))).isEqualTo("VAULT_HAS_ITEMS_OUT");
        assertThat(iot.sent).isEmpty();
        assertThat(bookings.findByBookingIdAndDeletedAtIsNull("waiting").orElseThrow().getBookingStatus())
                .isEqualTo("CONFIRMED");
        assertThat(usageOf("vault-1")).isEqualTo("BOUND");
    }

    @Test
    void unbindingCancelsWaitingBookingsAndRevokesThemAtTheLocker() {
        service.bindFromApi("shop-a", "vault-1");
        booked(a, "game", game, "PENDING");
        booked(a, "session", pass, "CONFIRMED");
        booked(a, "done", game, "RETURNED");
        booked(b, "other-shop", game, "CONFIRMED");

        UnbindVaultResponse res = service.unbindFromApi("shop-a", "vault-1");

        assertThat(res.cancelledBookingIds()).containsExactlyInAnyOrder("game", "session");
        assertThat(iot.sent).containsExactlyInAnyOrder("cancel:game", "end:session");
        assertThat(bookings.findByBookingIdAndDeletedAtIsNull("done").orElseThrow().getBookingStatus()).isEqualTo("RETURNED");
        assertThat(bookings.findByBookingIdAndDeletedAtIsNull("other-shop").orElseThrow().getBookingStatus()).isEqualTo("CONFIRMED");
        assertThat(events.findAll()).extracting("note").contains("Shop unbound from vault vault-1");
        assertThat(usageOf("vault-1")).isEqualTo("AVAILABLE");
    }

    /** ส่งซ้ำหลัง timeout ได้ และร้านที่ไม่ได้ผูกถอดตู้ของคนอื่นไม่ได้ */
    @Test
    void unbindingTwiceOrSomeoneElsesVaultChangesNothing() {
        service.bindFromApi("shop-a", "vault-1");

        assertThat(service.unbindFromApi("shop-b", "vault-1").cancelledBookingIds()).isEmpty();
        assertThat(usageOf("vault-1")).isEqualTo("BOUND");

        service.unbindFromApi("shop-a", "vault-1");
        assertThat(service.unbindFromApi("shop-a", "vault-1").cancelledBookingIds()).isEmpty();
    }

    // ───────────────────────────── ปิดร้าน ─────────────────────────────

    /** ทั้ง path ใหม่และ path เดิม — path เดิมต้องไม่เป็นทางลัด */
    @ParameterizedTest
    @ValueSource(strings = {"/api/v1/shops/shop-a", "/api/v1/agents/shop-a"})
    void cannotCloseWhileACustomerHoldsAnItem(String path) throws Exception {
        service.bindFromApi("shop-a", "vault-1");
        copy("SN-1", game, a);
        booked(a, "waiting", game, "CONFIRMED");
        booked(a, "out", game, "OVERDUE");

        mvc.perform(delete(path)).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SHOP_HAS_ITEMS_OUT"));

        assertThat(iot.sent).isEmpty();
        assertThat(usageOf("vault-1")).isEqualTo("BOUND");
        assertThat(copies.findBySerial("SN-1").orElseThrow().getStatus()).isEqualTo("ACTIVE");
        assertThat(shops.getShop("shop-a")).isNotNull();
    }

    @Test
    void closingCancelsUnbindsAndListsWhatIsLeftInTheVault() throws Exception {
        service.bindFromApi("shop-a", "vault-1");
        copy("OWNED", game, a);
        copy("ADMIN-ADDED", game, null);
        copy("OTHER-SHOP", game, b);
        copy("SESSION-1", pass, a);
        booked(a, "waiting", game, "CONFIRMED");
        booked(a, "session", pass, "PENDING");
        booked(b, "other-shop", game, "ACTIVE");

        mvc.perform(delete("/api/v1/shops/shop-a")).andExpect(status().isOk())
                .andExpect(jsonPath("$.cancelledBookingIds.length()").value(2))
                .andExpect(jsonPath("$.unboundVaultIds[0]").value("vault-1"))
                .andExpect(jsonPath("$.copiesLeftInVault[*].serialNumber",
                        org.hamcrest.Matchers.containsInAnyOrder("OWNED", "ADMIN-ADDED")));
        em.flush();
        em.clear();

        assertThat(iot.sent).containsExactlyInAnyOrder("cancel:waiting", "end:session");
        assertThat(events.findAll()).extracting("note").contains("Shop closed");
        assertThat(copies.findBySerial("OWNED").orElseThrow().getStatus()).isEqualTo("INACTIVE");
        assertThat(copies.findBySerial("ADMIN-ADDED").orElseThrow().getStatus()).isEqualTo("INACTIVE");
        assertThat(copies.findBySerial("OTHER-SHOP").orElseThrow().getStatus()).isEqualTo("ACTIVE");
        assertThat(copies.findBySerial("SESSION-1").orElseThrow().getStatus()).isEqualTo("ACTIVE");
        assertThat(bookings.findByBookingIdAndDeletedAtIsNull("other-shop").orElseThrow().getBookingStatus()).isEqualTo("ACTIVE");
        assertThat(usageOf("vault-1")).isEqualTo("AVAILABLE");
        // ส่งซ้ำ = ร้านไม่มีแล้ว · ร้านอื่นผูกไม่ได้จนกว่าจะเก็บกล่องออก
        mvc.perform(delete("/api/v1/shops/shop-a")).andExpect(status().isNotFound());
        assertThat(codeOf(() -> service.bindFromApi("shop-b", "vault-1"))).isEqualTo("VAULT_HAS_OTHER_SHOP_ITEMS");
    }

    /**
     * จบ session ทั้งที่ลูกค้ายังถือกล่อง แล้วปิดร้านหรือถอดตู้ต้องไม่ผ่าน
     * เจอตอนรันแอปจริง: ใบเป็น CANCELLED กล่องเลยหลุดการติดตาม แล้วปิดร้านได้ทันที
     */
    @Test
    void endingASessionEarlyDoesNotLoseTrackOfItemsStillOut() {
        service.bindFromApi("shop-a", "vault-1");
        VaultItem c = copy("SN-1", game, a);
        c.setRfidTag("E1");
        em.persistAndFlush(c);
        booked(a, "session", pass, "CONFIRMED");
        iotEvent("session", "booking_picked_up", "E1");

        assertThat(booking.cancelBookingFromApi("session").bookingStatus()).isEqualTo("OVERDUE");
        assertThat(iot.sent).containsExactly("end:session");
        iotEvent("session", "booking_cancelled", null);   // ตู้ตอบรับคำสั่งจบรอบ

        assertThat(codeOf(() -> closing.close("shop-a"))).isEqualTo("SHOP_HAS_ITEMS_OUT");
        assertThat(codeOf(() -> service.unbindFromApi("shop-a", "vault-1"))).isEqualTo("VAULT_HAS_ITEMS_OUT");
        assertThat(codeOf(() -> booking.cancelBookingFromApi("session"))).isEqualTo("BOOKING_ITEM_OUT");
        assertThat(iot.sent).hasSize(1);

        iotEvent("session", "booking_returned", "E1");

        assertThat(booking.getBooking("session").orElseThrow().bookingStatus()).isEqualTo("RETURNED");
        assertThat(closing.close("shop-a").unboundVaultIds()).containsExactly("vault-1");
    }

    /** ของหายจริง — admin กดจบซ้ำตอน OVERDUE เพื่อปิดใบได้ */
    @Test
    void adminCanForceCloseASessionWhoseItemIsLost() {
        copy("SN-1", game, a).setRfidTag("E1");
        booked(a, "session", pass, "CONFIRMED");
        iotEvent("session", "booking_picked_up", "E1");

        assertThat(booking.cancelBooking("session").bookingStatus()).isEqualTo("OVERDUE");
        assertThat(booking.cancelBooking("session").bookingStatus()).isEqualTo("CANCELLED");
    }

    private void iotEvent(String bookingId, String event, String epc) {
        try {
            String json = "{\"event\":\"" + event + "\",\"result\":\"success\"" + (epc != null ? ",\"epc\":\"" + epc + "\"" : "") + "}";
            booking.handleIotEvent(bookingId, new ObjectMapper().readValue(json, com.vault.dto.IotEventRequest.class));
            em.flush();
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    /** ตู้ที่ผูกสองร้านไว้ก่อนมีกติกา: กล่องไม่มีเจ้าของอาจเป็นของอีกร้าน ห้ามแตะ */
    @Test
    void closingOneShopOfASharedVaultLeavesUnownedCopiesAlone() {
        for (Agent s : List.of(a, b)) {
            Binding x = new Binding();
            x.setAgent(s);
            x.setVault(vault);
            x.setStatus("ACTIVE");
            em.persistAndFlush(x);
        }
        copy("UNOWNED", game, null);

        assertThat(closing.close("shop-a").copiesLeftInVault()).isEmpty();
        assertThat(copies.findBySerial("UNOWNED").orElseThrow().getStatus()).isEqualTo("ACTIVE");
        assertThat(service.getVault("vault-1").orElseThrow().boundShopId()).isEqualTo("shop-b");
    }

    // ───────────────────────────── ตู้ดับ / ล็อก ─────────────────────────────

    private com.vault.entity.VaultStatus vaultIs(String mode, LocalDateTime offlineSince) {
        com.vault.entity.VaultStatus st = statuses.findByVaultId("vault-1").orElseGet(com.vault.entity.VaultStatus::new);
        st.setVault(vault);
        st.setState(offlineSince == null ? "online" : "offline");
        st.setMode(mode);
        st.setReceivedAt(LocalDateTime.now());
        st.setOfflineSince(offlineSince);
        return em.persistAndFlush(st);
    }

    private com.vault.dto.CreateBookingRequest tomorrow() {
        var start = java.time.OffsetDateTime.now(java.time.ZoneOffset.ofHours(7)).plusDays(1);
        return new com.vault.dto.CreateBookingRequest("BK-1", "CATAN", start, start.plusHours(1), "t", null, null, "SN-1", null);
    }

    /** จองล่วงหน้าก็ไม่ได้ — คำสั่งส่งไปตู้ตอนจอง ไม่ใช่ตอนถึงเวลา */
    @Test
    void cannotBookWhileTheVaultIsOfflineOrLocked() {
        service.bindFromApi("shop-a", "vault-1");
        copy("SN-1", game, a);

        vaultIs("normal", LocalDateTime.now().minusMinutes(5));
        assertThat(codeOf(() -> booking.createBooking("shop-a", tomorrow()))).isEqualTo("VAULT_OFFLINE");
        vaultIs("lockdown", null);
        assertThat(codeOf(() -> booking.createBooking("shop-a", tomorrow()))).isEqualTo("VAULT_LOCKDOWN");
        assertThat(bookings.findAll()).isEmpty();

        vaultIs("normal", null);
        assertThat(booking.createBooking("shop-a", tomorrow()).bookingStatus()).isEqualTo("PENDING");
    }

    /** มีใบต้องถอนสิทธิ์แต่ตู้ดับ → ต้องไม่แตะอะไรเลย · ไม่มีใบค้าง ตู้ดับก็ถอดหรือปิดร้านได้ */
    @Test
    void offlineVaultBlocksUnbindAndCloseOnlyWhenBookingsMustBeRevoked() {
        service.bindFromApi("shop-a", "vault-1");
        booked(a, "waiting", game, "CONFIRMED");
        vaultIs("normal", LocalDateTime.now().minusMinutes(5));

        assertThat(codeOf(() -> service.unbindFromApi("shop-a", "vault-1"))).isEqualTo("VAULT_OFFLINE");
        assertThat(codeOf(() -> closing.close("shop-a"))).isEqualTo("VAULT_OFFLINE");
        assertThat(iot.sent).isEmpty();
        assertThat(usageOf("vault-1")).isEqualTo("BOUND");

        Booking b1 = bookings.findByBookingIdAndDeletedAtIsNull("waiting").orElseThrow();
        b1.setBookingStatus("RETURNED");
        em.persistAndFlush(b1);
        assertThat(closing.close("shop-a").unboundVaultIds()).containsExactly("vault-1");
    }

    /** ล็อกอยู่ยังรับคำสั่งยกเลิกได้ */
    @Test
    void aLockedVaultCanStillBeUnbound() {
        service.bindFromApi("shop-a", "vault-1");
        booked(a, "waiting", game, "CONFIRMED");
        vaultIs("lockdown", null);

        assertThat(service.unbindFromApi("shop-a", "vault-1").cancelledBookingIds()).containsExactly("waiting");
    }

    @Test
    void vaultListShowsAndFiltersHealth() {
        assertThat(service.getVault("vault-1").orElseThrow().health()).isEqualTo(com.vault.dto.VaultHealth.UNKNOWN);
        vaultIs("normal", LocalDateTime.now().minusMinutes(5));

        assertThat(service.listVaults("AVAILABLE", "offline")).hasSize(1);
        assertThat(service.listVaults(null, "ONLINE")).isEmpty();
        assertThat(codeOf(() -> service.listVaults(null, "BROKEN"))).isEqualTo("INVALID_HEALTH");
    }

    // ───────────────────────────── ร้านที่ถูกลบ ─────────────────────────────

    /**
     * ลบร้านไม่เคยถอด binding ให้ — ตู้ต้องไม่ค้างว่าผูกกับร้านที่ไม่มีอยู่
     * และถ้าสร้างร้านรหัสเดิมใหม่ ต้องไม่มี binding สองแถวให้ตอนจองเจอแล้วพัง
     */
    @Test
    void aDeletedShopReleasesItsVault() {
        service.bindFromApi("shop-a", "vault-1");
        shops.deleteAgent("shop-a");
        em.flush();
        assertThat(usageOf("vault-1")).isEqualTo("AVAILABLE");

        shop("shop-a");
        service.bindFromApi("shop-a", "vault-1");
        em.flush();

        assertThat(bindings.findActiveByAgentAndVault("shop-a", "vault-1")).isPresent();
        assertThat(bindings.findActiveByVaultId("vault-1")).hasSize(1);
    }
}
