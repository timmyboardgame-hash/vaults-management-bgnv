package com.vault.service;

import com.vault.dto.StatusReportRequest;
import com.vault.dto.VaultHealth;
import com.vault.dto.VaultStatusView;
import com.vault.entity.Vault;
import com.vault.entity.VaultStatus;
import com.vault.exception.ApiCodeException;
import com.vault.repository.VaultRepository;
import com.vault.repository.VaultStatusRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Optional;

/**
 * สถานะตู้จาก heartbeat (สัญญา §4.11)
 *
 * ตู้ปล่อย vault/{thing}/status ทุก 15 นาที + ตอนเปลี่ยน mode + เมื่อถูกสั่ง request_status
 *
 * ตอนตู้หลุดการเชื่อมต่อ AWS ส่งข้อความที่ตู้ฝากไว้ (MQTT Last Will) เข้า topic เดียวกันนี้แทนตู้
 * ยืนยันจาก log จริง 17 พ.ย. 2569: Disconnect 07:36:21.305 → rule เดิมทำงาน .315 → backend ได้รับภายในวินาทีเดียว
 * เราจึงรู้ว่าตู้ดับได้ทันทีโดยไม่ต้องเพิ่มอะไรใน AWS · สัญญา §4.11 ไม่ได้เขียนเรื่องนี้ไว้
 * จึงมีเกณฑ์ "เงียบนานเกินไป" เป็นตัวสำรอง เผื่อ firmware ตู้ไหนไม่ได้ตั้ง Last Will
 */
@Service
public class VaultStatusService {

    private static final Logger log = LoggerFactory.getLogger(VaultStatusService.class);

    /**
     * เงียบนานเกินเท่านี้ถือว่าขาดการติดต่อ
     *
     * วัดจาก log จริง 30 วันถึง 3 ธ.ค. 2569 (3,700 ครั้ง สองตู้) ได้ 15 นาทีตรง ห่างสุด 15.9 นาที
     * 35 นาที = พลาดติดกันสองรอบ (เดิม 100 นาที ตั้งตอน firmware เก่าส่งห่างถึง 54 นาที)
     * ถ้าวันหลัง firmware เปลี่ยนจังหวะ แก้ที่ application.yml ได้โดยไม่ต้องแก้โค้ด
     */
    private final Duration offlineAfter;

    /**
     * หลุดไม่เกินเท่านี้ยังไม่ถือว่า offline
     * ตู้มักต่อกลับเองใน 5–35 วินาที (AWS ตัดสายเป็นระยะเป็นเรื่องปกติ) ถ้านับทันทีลูกค้าจะโดนปฏิเสธทั้งที่ตู้ปกติ
     */
    static final Duration RECONNECT_GRACE = Duration.ofSeconds(60);

    /**
     * ข้อความ "หลุด" ที่มาถึงภายในเท่านี้หลังตู้เพิ่งรายงาน ถือว่าเป็นของการเชื่อมต่อเก่า
     * ตอนตู้ต่อใหม่ทับของเดิม AWS ส่ง Last Will ของสายเก่ากับรายงานของสายใหม่ห่างกันแค่ 0.2 วินาที
     * ผ่าน Lambda คนละตัว สลับลำดับกันได้ ถ้าเชื่อตามลำดับที่มาถึง ตู้ที่ปกติจะค้างเป็น offline ถึง 15 นาที
     */
    static final Duration LATE_WILL_WINDOW = Duration.ofSeconds(5);

    private static final DateTimeFormatter EXACT = DateTimeFormatter.ofPattern("d MMM HH:mm");

    private final VaultStatusRepository statusRepository;
    private final VaultRepository vaultRepository;

    public VaultStatusService(VaultStatusRepository statusRepository,
                              VaultRepository vaultRepository,
                              @org.springframework.beans.factory.annotation.Value(
                                  "${vault.status.offline-after-minutes:35}") long offlineAfterMinutes) {
        this.statusRepository = statusRepository;
        this.vaultRepository = vaultRepository;
        this.offlineAfter = Duration.ofMinutes(offlineAfterMinutes);
    }

    /** รับ heartbeat — ทับแถวเดิมของตู้นั้นเสมอ */
    @Transactional
    public boolean record(String thingName, StatusReportRequest req) {
        Vault vault = vaultRepository.findByThingName(thingName).orElse(null);
        if (vault == null) {
            log.warn("[STATUS] ไม่รู้จัก thing={} — ข้าม heartbeat นี้", thingName);
            return false;
        }

        VaultStatus s = statusRepository.findByVaultId(vault.getVaultId()).orElseGet(VaultStatus::new);
        s.setVault(vault);

        // หลุดการเชื่อมต่อ — แตะแค่สถานะ ไม่ทับโหมดกับจำนวนของที่ตู้รายงานไว้ครั้งสุดท้าย และไม่ขยับ receivedAt
        // (เดิมทับหมด หน้า admin เลยขึ้นว่า "ติดต่อได้ เมื่อครู่" ทั้งที่ตู้เพิ่งดับ)
        if (isOffline(req.state())) {
            LocalDateTime now = LocalDateTime.now();
            if (s.getReceivedAt() != null && "online".equalsIgnoreCase(s.getState())
                    && Duration.between(s.getReceivedAt(), now).compareTo(LATE_WILL_WINDOW) < 0) {
                log.info("[STATUS] vault={} ignoring late disconnect notice — reported online moments ago", vault.getVaultId());
                return true;
            }
            s.setState(req.state());
            if (s.getOfflineSince() == null) s.setOfflineSince(now);
            if (s.getReceivedAt() == null) s.setReceivedAt(now);
            statusRepository.save(s);
            log.warn("[STATUS] vault={} disconnected state={}", vault.getVaultId(), req.state());
            return true;
        }

        if (s.getOfflineSince() != null) {
            log.info("[STATUS] vault={} back online, was offline since {}", vault.getVaultId(), s.getOfflineSince());
            s.setOfflineSince(null);
        }
        s.setState(req.state());
        s.setMode(req.mode());
        s.setTotalSlots(req.totalSlots());
        s.setItemsInLocker(req.itemsInLocker());
        s.setItemsRentedOut(req.itemsRentedOut());
        s.setAvailableSlots(req.availableSlots());
        s.setLastScanTime(req.lastScanTime());
        s.setReceivedAt(LocalDateTime.now());
        statusRepository.save(s);

        log.debug("[STATUS] vault={} state={} mode={}", vault.getVaultId(), req.state(), req.mode());
        return true;
    }

    /** ไม่ส่ง state มา = รายงานปกติ (firmware เก่า) · ค่าอื่นที่ไม่ใช่ online = หลุด */
    private static boolean isOffline(String state) {
        return state != null && !state.isBlank() && !"online".equalsIgnoreCase(state.trim());
    }

    public VaultHealth health(String vaultId) {
        return health(statusRepository.findByVaultId(vaultId), LocalDateTime.now(), offlineAfter);
    }

    static VaultHealth health(Optional<VaultStatus> maybe, LocalDateTime now, Duration offlineAfter) {
        if (maybe.isEmpty()) return VaultHealth.UNKNOWN;
        VaultStatus s = maybe.get();
        if (!connected(s, now, offlineAfter)) return VaultHealth.OFFLINE;
        return "lockdown".equals(s.getMode()) ? VaultHealth.LOCKDOWN : VaultHealth.ONLINE;
    }

    private static boolean connected(VaultStatus s, LocalDateTime now, Duration offlineAfter) {
        if (s.getOfflineSince() != null) {
            return Duration.between(s.getOfflineSince(), now).compareTo(RECONNECT_GRACE) <= 0;
        }
        // แถวที่บันทึกก่อนมี offlineSince — ข้อความสุดท้ายบอกว่าหลุดไปแล้ว
        if (isOffline(s.getState())) return false;
        return Duration.between(s.getReceivedAt(), now).compareTo(offlineAfter) <= 0;
    }

    /**
     * ตู้รับคำสั่งได้ไหม — เรียกก่อนส่งคำสั่งที่พลาดไม่ได้
     * AWS เก็บคำสั่งให้ตู้ที่หลุดได้ไม่นาน (ใบที่จองตอนตู้ดับ 19–20 พ.ย. 2569 ไม่เคยถึงตู้)
     */
    public void requireOnline(String vaultId) {
        if (health(vaultId) == VaultHealth.OFFLINE) {
            throw ApiCodeException.unavailable("VAULT_OFFLINE",
                    "Vault " + vaultId + " is offline, try again later", "vaultId");
        }
    }

    /** เหมือน requireOnline แต่ไม่ยอมตู้ที่ล็อกตัวเองด้วย — ลูกค้าไปถึงแล้วเปิดไม่ได้ */
    public void requireBookable(String vaultId) {
        requireOnline(vaultId);
        if (health(vaultId) == VaultHealth.LOCKDOWN) {
            throw ApiCodeException.conflict("VAULT_LOCKDOWN",
                    "Vault " + vaultId + " is in lockdown", "vaultId");
        }
    }

    /** สถานะที่จะเอาไปแสดงบนหน้า vault */
    public VaultStatusView view(String vaultId) {
        return view(statusRepository.findByVaultId(vaultId), LocalDateTime.now(), offlineAfter);
    }

    static VaultStatusView view(Optional<VaultStatus> maybe, LocalDateTime now, Duration offlineAfter) {
        if (maybe.isEmpty()) {
            return new VaultStatusView(false, false, false, "ยังไม่เคยรายงาน", "warn",
                    null, "—", false, null, null, null, null, null, "—", "—");
        }
        VaultStatus s = maybe.get();
        Duration since = Duration.between(s.getReceivedAt(), now);
        boolean online = connected(s, now, offlineAfter);
        boolean lockdown = "lockdown".equals(s.getMode());

        String tone = !online ? "bad" : lockdown ? "warn" : "ok";
        String stateLabel = online ? "ติดต่อได้"
                : s.getOfflineSince() != null || isOffline(s.getState()) ? "หลุดการเชื่อมต่อ" : "ขาดการติดต่อ";
        String modeLabel = switch (s.getMode() == null ? "" : s.getMode()) {
            case "normal" -> "ปกติ";
            case "register" -> "โหมดลงทะเบียนของ";
            case "lockdown" -> "ล็อกตัวเอง (แตะ tag ผิดครบ 3 ครั้ง)";
            default -> s.getMode() != null ? s.getMode() : "—";
        };

        return new VaultStatusView(true, online, !online, stateLabel, tone, s.getMode(), modeLabel, lockdown,
                s.getItemsInLocker(), s.getItemsRentedOut(), s.getAvailableSlots(), s.getTotalSlots(),
                s.getLastScanTime() != null ? s.getLastScanTime() : "—",
                ago(since), s.getReceivedAt().format(EXACT));
    }

    private static String ago(Duration d) {
        long m = Math.max(0, d.toMinutes());
        if (m < 1) return "เมื่อครู่";
        if (m < 60) return m + " นาทีที่แล้ว";
        long h = d.toHours();
        if (h < 24) return h + " ชม. ที่แล้ว";
        return d.toDays() + " วันที่แล้ว";
    }
}
