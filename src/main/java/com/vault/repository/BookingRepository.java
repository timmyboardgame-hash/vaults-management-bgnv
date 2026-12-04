package com.vault.repository;

import com.vault.entity.Booking;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;

public interface BookingRepository extends JpaRepository<Booking, String> {

    Optional<Booking> findByBookingIdAndDeletedAtIsNull(String bookingId);

    List<Booking> findAllByDeletedAtIsNullOrderByCreatedAtDesc();

    boolean existsByBookingIdAndDeletedAtIsNull(String bookingId);

    /**
     * รวมใบที่ถูก soft delete แล้วด้วย — ใช้ตอนออกเลขใหม่ให้เอง
     * ใบที่ยกเลิกยังอยู่ในตาราง ออกเลขซ้ำจะทำให้ตามประวัติไม่ได้ว่าใบไหนคือใบไหน
     */
    boolean existsByBookingId(String bookingId);

    @Query("SELECT b FROM Booking b WHERE b.agent.agentId = :agentId AND b.deletedAt IS NULL ORDER BY b.createdAt DESC")
    List<Booking> findByAgentBusinessId(@Param("agentId") String agentId);

    @Query("SELECT b FROM Booking b WHERE b.item.itemId = :itemId AND b.deletedAt IS NULL ORDER BY b.createdAt DESC")
    List<Booking> findByItemBusinessId(@Param("itemId") String itemId);

    @Query("SELECT b FROM Booking b WHERE b.bookingStatus = :status AND b.deletedAt IS NULL ORDER BY b.createdAt DESC")
    List<Booking> findByStatus(@Param("status") String status);

    // ไม่กรอง deletedAt — booking ที่ CANCELLED ถูก soft-delete แต่ต้องยังโชว์ใน history
    // sort ตาม updatedAt เพื่อให้ booking ที่มี activity (IoT event) ล่าสุดขึ้นก่อน
    @Query("SELECT b FROM Booking b WHERE b.vault.vaultId = :vaultId AND b.item.itemId = :itemId " +
           "ORDER BY b.updatedAt DESC")
    List<Booking> findByVaultAndItemBusinessId(@Param("vaultId") String vaultId, @Param("itemId") String itemId);

    @Query("SELECT b FROM Booking b WHERE b.vault.vaultId = :vaultId AND b.item.itemId = :itemId " +
           "AND b.bookingStatus NOT IN ('RETURNED','CANCELLED','FAILED','EXPIRED') AND b.deletedAt IS NULL " +
           "ORDER BY b.updatedAt DESC")
    List<Booking> findActiveByVaultAndItemBusinessId(@Param("vaultId") String vaultId, @Param("itemId") String itemId);

    // กัน double-booking กล่องเดียวกัน (item DB id + serial) — :itemId คือ items.id (UUID) ไม่ใช่ business ID
    @Query("SELECT COUNT(b) > 0 FROM Booking b WHERE b.item.id = :itemId AND b.serialNumber = :serialNumber " +
           "AND b.bookingStatus NOT IN ('RETURNED','CANCELLED','FAILED','EXPIRED') AND b.deletedAt IS NULL")
    boolean existsActiveByItemAndSerial(@Param("itemId") String itemId, @Param("serialNumber") String serialNumber);

    // ใบที่ยังไม่จบที่ใช้ QR token นี้ — กันสองใบเปิดด้วย QR เดียวกัน
    @Query("SELECT b FROM Booking b WHERE b.qrToken = :qrToken " +
           "AND b.bookingStatus NOT IN ('RETURNED','CANCELLED','FAILED','EXPIRED') AND b.deletedAt IS NULL")
    List<Booking> findOpenByQrToken(@Param("qrToken") String qrToken);

    /**
     * ใบที่ขวางการจองกล่องนี้ในช่วง [start, end) — ใช้ตอนสร้าง booking
     *
     * ต่างจาก existsActiveByItemAndSerial ที่ดูว่า "มีใบค้างอยู่ไหม ไม่สนเวลา" (ใช้กันย้าย/ลบกล่อง)
     * ตัวนี้ให้กล่องเดียวกันมีหลายใบได้ถ้าเวลาไม่ทับกัน
     *
     * PENDING / CONFIRMED / ACTIVE — ขวางเฉพาะเมื่อช่วงเวลาทับกัน (ชนขอบพอดีไม่นับว่าทับ)
     * OVERDUE — ขวางทุกช่วงเวลา: เวลาจบเป็นอดีตไปแล้วแต่ของยังไม่กลับเข้าตู้
     *           ถ้าใช้กฎเวลาอย่างเดียว ใบนี้จะหลุดแล้วระบบออก PIN ให้กล่องที่ไม่อยู่ในตู้
     */
    @Query("SELECT b FROM Booking b WHERE b.item.id = :itemId AND b.serialNumber = :serialNumber " +
           "AND b.deletedAt IS NULL AND (" +
           "  b.bookingStatus = 'OVERDUE' " +
           "  OR (b.bookingStatus IN ('PENDING','CONFIRMED','ACTIVE') " +
           "      AND b.bookingTimeStart < :end AND :start < b.bookingTimeEnd)" +
           ") ORDER BY b.bookingTimeStart")
    List<Booking> findConflicting(@Param("itemId") String itemId,
                                  @Param("serialNumber") String serialNumber,
                                  @Param("start") java.time.LocalDateTime start,
                                  @Param("end") java.time.LocalDateTime end);

    /**
     * booking ที่ยังไม่จบของตู้หนึ่ง เฉพาะที่ item เป็นตัวที่ส่งมา — ใช้หา session ที่ยังเปิดอยู่
     *
     * OVERDUE ยังนับว่าไม่จบ (หมดเวลาแล้วแต่ของยังค้าง) จึงต้องไม่อยู่ในลิสต์ที่กรองทิ้ง
     * :itemIds ว่างห้ามเรียก — JPA จะ gen `in ()` ซึ่ง SQLite ไม่รับ
     */
    @Query("SELECT b FROM Booking b JOIN FETCH b.item WHERE b.vault.vaultId = :vaultId " +
           "AND b.item.itemId IN :itemIds " +
           "AND b.bookingStatus NOT IN ('RETURNED','CANCELLED','FAILED','EXPIRED') AND b.deletedAt IS NULL")
    List<Booking> findOpenByVaultAndItemIds(@Param("vaultId") String vaultId,
                                            @Param("itemIds") java.util.Collection<String> itemIds);

    /** booking ที่ยังไม่จบของตู้หนึ่ง ยกเว้น item ที่ส่งมา — ใช้หาว่ามีกล่องไหนถูกยืมแบบปกติค้างอยู่ */
    @Query("SELECT b FROM Booking b JOIN FETCH b.item WHERE b.vault.vaultId = :vaultId " +
           "AND b.item.itemId NOT IN :itemIds " +
           "AND b.bookingStatus NOT IN ('RETURNED','CANCELLED','FAILED','EXPIRED') AND b.deletedAt IS NULL")
    List<Booking> findOpenByVaultExcludingItemIds(@Param("vaultId") String vaultId,
                                                  @Param("itemIds") java.util.Collection<String> itemIds);

    // Vault Board — booking ทุกใบของตู้: ที่ยังไม่จบ + ที่จบแล้วตั้งแต่ :since
    // ไม่กรอง deletedAt เพราะ game booking ที่ CANCELLED ถูก soft-delete แต่ยังต้องแสดงในประวัติ
    @Query("SELECT b FROM Booking b JOIN FETCH b.item JOIN FETCH b.agent WHERE b.vault.vaultId = :vaultId " +
           "AND (b.bookingStatus NOT IN ('RETURNED','CANCELLED','FAILED','EXPIRED') OR b.updatedAt >= :since) " +
           "ORDER BY b.updatedAt DESC")
    List<Booking> findBoardBookings(@Param("vaultId") String vaultId,
                                    @Param("since") java.time.LocalDateTime since);

    // booking ที่ยังไม่จบแต่เลยเวลาสิ้นสุดแล้ว — scheduler ใช้ปิดใบที่หมดเวลา (ทั้ง session และใบปกติ)
    // รวม OVERDUE ด้วย: เช็คซ้ำทุกรอบเผื่อของครบแล้ว (กันเคส event คืนชิ้นสุดท้ายประมวลผลพลาด)
    // ไม่รวม EXPIRED: ปิดแล้วไม่ต้องวนมาสั่งตู้ยกเลิกซ้ำทุกนาที
    @Query("SELECT b FROM Booking b JOIN FETCH b.item WHERE b.bookingTimeEnd < :now " +
           "AND b.bookingStatus IN ('PENDING','CONFIRMED','ACTIVE','OVERDUE') AND b.deletedAt IS NULL")
    List<Booking> findOpenPastEnd(@Param("now") java.time.LocalDateTime now);

    // งานสรุปสถิติ — booking ที่ช่วงจองซ้อนกับช่วงเวลาที่ขอ
    // ไม่กรอง deletedAt: game booking ที่ CANCELLED ถูก soft-delete แต่ต้องนับในสถิติ
    @Query("SELECT b FROM Booking b JOIN FETCH b.item LEFT JOIN FETCH b.agent LEFT JOIN FETCH b.vault " +
           "WHERE b.bookingTimeStart < :to AND b.bookingTimeEnd >= :from")
    List<Booking> findForRollup(@Param("from") java.time.LocalDateTime from,
                                @Param("to") java.time.LocalDateTime to);

    // หน้า Booking ย้อนหลัง — ไม่กรอง deletedAt: booking ที่ยกเลิกถูก soft-delete แต่ต้องเห็นในประวัติ
    // :vaultId = '' คือทุกตู้ · :type = all / event / game · :flagged = เฉพาะใบที่มีปัญหา
    // ปัญหา = OVERDUE / FAILED · มี ANOMALY หรือ LATE_EVENT · หรือตู้ไม่เคยตอบ (ไม่มี CONFIRMED / FAILED)
    @Query(value = "SELECT b FROM Booking b JOIN FETCH b.item i LEFT JOIN FETCH b.vault v LEFT JOIN FETCH b.agent " +
           "WHERE b.bookingTimeStart >= :from AND b.bookingTimeStart < :to " +
           "AND (:vaultId = '' OR v.vaultId = :vaultId) " +
           "AND (:type = 'all' OR (:type = 'event' AND i.itemId IN :sessionIds) OR (:type = 'game' AND i.itemId NOT IN :sessionIds)) " +
           "AND (:flagged = false OR b.bookingStatus IN ('OVERDUE','FAILED') " +
           "     OR EXISTS (SELECT e.id FROM BookingStatusEvent e WHERE e.booking = b AND (e.status LIKE 'ANOMALY:%' OR e.status LIKE 'LATE_EVENT:%')) " +
           "     OR NOT EXISTS (SELECT e2.id FROM BookingStatusEvent e2 WHERE e2.booking = b AND e2.status IN ('CONFIRMED','FAILED'))) " +
           "ORDER BY b.bookingTimeStart DESC",
           countQuery = "SELECT COUNT(b) FROM Booking b JOIN b.item i LEFT JOIN b.vault v " +
           "WHERE b.bookingTimeStart >= :from AND b.bookingTimeStart < :to " +
           "AND (:vaultId = '' OR v.vaultId = :vaultId) " +
           "AND (:type = 'all' OR (:type = 'event' AND i.itemId IN :sessionIds) OR (:type = 'game' AND i.itemId NOT IN :sessionIds)) " +
           "AND (:flagged = false OR b.bookingStatus IN ('OVERDUE','FAILED') " +
           "     OR EXISTS (SELECT e.id FROM BookingStatusEvent e WHERE e.booking = b AND (e.status LIKE 'ANOMALY:%' OR e.status LIKE 'LATE_EVENT:%')) " +
           "     OR NOT EXISTS (SELECT e2.id FROM BookingStatusEvent e2 WHERE e2.booking = b AND e2.status IN ('CONFIRMED','FAILED')))")
    org.springframework.data.domain.Page<Booking> findHistory(@Param("vaultId") String vaultId,
                                                              @Param("from") java.time.LocalDateTime from,
                                                              @Param("to") java.time.LocalDateTime to,
                                                              @Param("type") String type,
                                                              @Param("sessionIds") java.util.Collection<String> sessionIds,
                                                              @Param("flagged") boolean flagged,
                                                              org.springframework.data.domain.Pageable pageable);

    /** ใบที่ยังไม่จบของร้านหนึ่งในตู้หนึ่ง — ใช้ตัดสินว่าถอดร้านออกจากตู้ได้ไหม และต้องยกเลิกใบไหน */
    @Query("SELECT b FROM Booking b JOIN FETCH b.item WHERE b.agent.agentId = :shopId AND b.vault.vaultId = :vaultId " +
           "AND b.bookingStatus NOT IN ('RETURNED','CANCELLED','FAILED','EXPIRED') AND b.deletedAt IS NULL " +
           "ORDER BY b.bookingTimeStart")
    List<Booking> findOpenByShopAndVault(@Param("shopId") String shopId, @Param("vaultId") String vaultId);

    /** ใบที่ยังไม่จบของตู้หนึ่ง ทุกร้าน */
    @Query("SELECT b FROM Booking b JOIN FETCH b.item JOIN FETCH b.agent WHERE b.vault.vaultId = :vaultId " +
           "AND b.bookingStatus NOT IN ('RETURNED','CANCELLED','FAILED','EXPIRED') AND b.deletedAt IS NULL " +
           "ORDER BY b.bookingTimeStart")
    List<Booking> findOpenByVault(@Param("vaultId") String vaultId);

    /** ใบที่ยังไม่จบของร้าน ทุกตู้ — ใช้ตอนปิดร้าน (รวมตู้ที่ถอดไปแล้วแต่ใบยังค้าง) */
    @Query("SELECT b FROM Booking b JOIN FETCH b.item LEFT JOIN FETCH b.vault WHERE b.agent.agentId = :shopId " +
           "AND b.bookingStatus NOT IN ('RETURNED','CANCELLED','FAILED','EXPIRED') AND b.deletedAt IS NULL " +
           "ORDER BY b.bookingTimeStart")
    List<Booking> findOpenByShop(@Param("shopId") String shopId);

    // GET /shops/{shopId}/bookings — ใบที่ทับช่วง [from, to) · รวมใบยกเลิกที่ถูก soft-delete
    // anyStatus=true ข้ามเงื่อนไขสถานะ (IN กับ list ว่างใช้ไม่ได้ จึงส่ง flag แยก)
    @Query("SELECT b FROM Booking b JOIN FETCH b.item JOIN FETCH b.agent a LEFT JOIN FETCH b.vault " +
           "WHERE a.agentId = :shopId " +
           "AND (b.deletedAt IS NULL OR b.bookingStatus = 'CANCELLED') " +
           "AND (:anyStatus = true OR b.bookingStatus IN :statuses) " +
           "AND b.bookingTimeStart < :to AND b.bookingTimeEnd > :from " +
           "ORDER BY b.bookingTimeStart DESC")
    List<Booking> findShopBookings(@Param("shopId") String shopId,
                                   @Param("anyStatus") boolean anyStatus,
                                   @Param("statuses") java.util.Collection<String> statuses,
                                   @Param("from") java.time.LocalDateTime from,
                                   @Param("to") java.time.LocalDateTime to);

    // เปิด timeline จากหน้าอื่น — รวม booking ที่ถูก soft-delete (ยกเลิก) · booking_id อาจซ้ำกับใบเก่าที่ลบแล้ว เอาใบล่าสุด
    @Query("SELECT b FROM Booking b JOIN FETCH b.item LEFT JOIN FETCH b.agent LEFT JOIN FETCH b.vault " +
           "WHERE b.bookingId = :bookingId ORDER BY b.createdAt DESC")
    List<Booking> findAllByBookingIdIncludingDeleted(@Param("bookingId") String bookingId);
}
