package com.vault.service;

import com.vault.dto.StatusReportRequest;
import com.vault.dto.VaultHealth;
import com.vault.dto.VaultStatusView;
import com.vault.entity.Vault;
import com.vault.entity.VaultStatus;
import com.vault.exception.ApiCodeException;
import com.vault.repository.VaultRepository;
import com.vault.repository.VaultStatusRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** รู้ว่าตู้ดับจากข้อความที่ AWS ส่งแทนตู้ และไม่หลงเชื่อตอนตู้แค่ต่อสายใหม่ */
class VaultHealthTest {

    private static final Duration LIMIT = Duration.ofMinutes(35);
    private static final LocalDateTime NOW = LocalDateTime.of(2026, 12, 3, 12, 0);

    private final VaultStatusRepository statuses = mock(VaultStatusRepository.class);
    private final VaultRepository vaults = mock(VaultRepository.class);
    private final VaultStatusService service = new VaultStatusService(statuses, vaults, 35);
    private VaultStatus row;

    @BeforeEach
    void setUp() {
        Vault v = new Vault();
        v.setVaultId("v1");
        when(vaults.findByThingName("v1")).thenReturn(Optional.of(v));
        when(statuses.findByVaultId("v1")).thenAnswer(i -> Optional.ofNullable(row));
        when(statuses.save(any())).thenAnswer(i -> row = i.getArgument(0));
    }

    private static StatusReportRequest report(String state, String mode, Integer items) {
        return new StatusReportRequest(state, mode, 8, items, 0, 5, null);
    }

    /** ข้อความที่ AWS ส่งแทน — มีแค่ state ช่องอื่นว่าง */
    private static StatusReportRequest will() {
        return new StatusReportRequest("offline", null, null, null, null, null, null);
    }

    private static VaultStatus status(String state, String mode, LocalDateTime heard, LocalDateTime offlineSince) {
        VaultStatus s = new VaultStatus();
        s.setState(state);
        s.setMode(mode);
        s.setReceivedAt(heard);
        s.setOfflineSince(offlineSince);
        return s;
    }

    private static VaultHealth at(VaultStatus s) { return VaultStatusService.health(Optional.ofNullable(s), NOW, LIMIT); }

    @Test
    void summarisesEveryCase() {
        assertThat(at(null)).isEqualTo(VaultHealth.UNKNOWN);
        assertThat(at(status("online", "normal", NOW.minusMinutes(14), null))).isEqualTo(VaultHealth.ONLINE);
        assertThat(at(status(null, "normal", NOW.minusMinutes(14), null))).isEqualTo(VaultHealth.ONLINE);
        assertThat(at(status("online", "lockdown", NOW.minusMinutes(14), null))).isEqualTo(VaultHealth.LOCKDOWN);
        // เงียบเกินเกณฑ์ ทั้งที่ไม่เคยมีข้อความว่าหลุด
        assertThat(at(status("online", "normal", NOW.minusMinutes(36), null))).isEqualTo(VaultHealth.OFFLINE);
        // ดับอยู่สำคัญกว่าล็อกอยู่
        assertThat(at(status("offline", "lockdown", NOW.minusMinutes(3), NOW.minusMinutes(2)))).isEqualTo(VaultHealth.OFFLINE);
        // แถวที่บันทึกก่อนมี offlineSince
        assertThat(at(status("offline", null, NOW.minusMinutes(1), null))).isEqualTo(VaultHealth.OFFLINE);
    }

    /** ตู้ต่อกลับเองใน 5–35 วินาทีเป็นเรื่องปกติ — ช่วงนั้นต้องยังจองได้ */
    @Test
    void aBriefReconnectIsNotOffline() {
        assertThat(at(status("offline", "normal", NOW.minusMinutes(3), NOW.minusSeconds(35)))).isEqualTo(VaultHealth.ONLINE);
        assertThat(at(status("offline", "normal", NOW.minusMinutes(3), NOW.minusSeconds(61)))).isEqualTo(VaultHealth.OFFLINE);
    }

    /** เดิมข้อความว่าหลุดถูกนับเป็น heartbeat — หน้า admin ขึ้นว่าติดต่อได้ และโหมดกับจำนวนของหาย */
    @Test
    void aDisconnectKeepsWhatTheLockerLastReported() {
        service.record("v1", report("online", "lockdown", 3));
        LocalDateTime heard = LocalDateTime.now().minusMinutes(10);
        row.setReceivedAt(heard);

        service.record("v1", will());

        assertThat(row.getOfflineSince()).isNotNull();
        assertThat(row.getReceivedAt()).isEqualTo(heard);
        assertThat(row.getMode()).isEqualTo("lockdown");
        assertThat(row.getItemsInLocker()).isEqualTo(3);
        row.setOfflineSince(LocalDateTime.now().minusMinutes(2));
        VaultStatusView view = service.view("v1");
        assertThat(view.online()).isFalse();
        assertThat(view.stateLabel()).isEqualTo("หลุดการเชื่อมต่อ");
        assertThat(view.lastSeenLabel()).isEqualTo("10 นาทีที่แล้ว");
    }

    @Test
    void comingBackClearsIt() {
        service.record("v1", will());
        row.setOfflineSince(LocalDateTime.now().minusHours(1));
        assertThat(service.health("v1")).isEqualTo(VaultHealth.OFFLINE);

        service.record("v1", report("online", "normal", 3));

        assertThat(row.getOfflineSince()).isNull();
        assertThat(service.health("v1")).isEqualTo(VaultHealth.ONLINE);
    }

    /** ตู้ต่อใหม่ทับสายเก่า: ข้อความของสายเก่ามาถึงทีหลังรายงานของสายใหม่ — ต้องไม่ค้างเป็น offline */
    @Test
    void aDisconnectNoticeFromTheOldConnectionIsIgnored() {
        service.record("v1", report("online", "normal", 3));
        service.record("v1", will());

        assertThat(row.getOfflineSince()).isNull();
        assertThat(row.getState()).isEqualTo("online");
    }

    /** หลุดซ้ำหลายครั้งโดยไม่เคยกลับมา ต้องนับจากครั้งแรก ไม่งั้นเวลาผ่อนผันเริ่มใหม่ไม่จบ */
    @Test
    void repeatedNoticesKeepTheFirstTime() {
        service.record("v1", will());
        LocalDateTime first = LocalDateTime.now().minusMinutes(5);
        row.setOfflineSince(first);
        service.record("v1", will());

        assertThat(row.getOfflineSince()).isEqualTo(first);
    }

    @Test
    void guardsUseTheRightCodes() {
        service.requireBookable("v1");   // ไม่เคยรายงาน — ไม่ห้าม

        row = status("online", "lockdown", LocalDateTime.now(), null);
        service.requireOnline("v1");     // ล็อกอยู่ยังรับคำสั่งยกเลิกได้
        ApiCodeException locked = catchThrowableOfType(ApiCodeException.class, () -> service.requireBookable("v1"));
        assertThat(locked.getCode()).isEqualTo("VAULT_LOCKDOWN");
        assertThat(locked.getStatus()).isEqualTo(HttpStatus.CONFLICT);

        row = status("offline", "normal", LocalDateTime.now(), LocalDateTime.now().minusMinutes(5));
        ApiCodeException off = catchThrowableOfType(ApiCodeException.class, () -> service.requireBookable("v1"));
        assertThat(off.getCode()).isEqualTo("VAULT_OFFLINE");
        assertThat(off.getStatus()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
    }
}
