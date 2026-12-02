package com.vault.service;

import com.vault.dto.AgentResponse;
import com.vault.dto.CreateAgentRequest;
import com.vault.dto.CreateShopRequest;
import com.vault.dto.ShopResponse;
import com.vault.dto.UpdateShopRequest;
import com.vault.entity.Agent;
import com.vault.exception.ApiCodeException;
import com.vault.repository.AgentRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

@Service
public class AgentService {

    private static final Logger log = LoggerFactory.getLogger(AgentService.class);

    /** shopId อยู่ใน URL ของทุก endpoint — อักขระอย่าง / หรือช่องว่างจะทำให้เรียกร้านนั้นต่อไม่ได้ */
    private static final java.util.regex.Pattern SHOP_ID = java.util.regex.Pattern.compile("[A-Za-z0-9._-]{1,64}");

    private final AgentRepository agentRepository;

    public AgentService(AgentRepository agentRepository) {
        this.agentRepository = agentRepository;
    }

    public List<AgentResponse> listAgents() {
        return agentRepository.findAllByDeletedAtIsNullOrderByCreatedAtDesc()
            .stream().map(this::toResponse).toList();
    }

    public List<AgentResponse> searchAgents(String search) {
        List<Agent> all = agentRepository.findAllByDeletedAtIsNullOrderByCreatedAtDesc();
        if (search == null || search.isBlank()) return all.stream().map(this::toResponse).toList();
        String q = search.toLowerCase();
        return all.stream().filter(a ->
            a.getAgentId().toLowerCase().contains(q) ||
            (a.getAgentName() != null && a.getAgentName().toLowerCase().contains(q))
        ).map(this::toResponse).toList();
    }

    public Optional<AgentResponse> getAgent(String agentId) {
        return agentRepository.findByAgentIdAndDeletedAtIsNull(agentId)
            .map(this::toResponse);
    }

    @Transactional
    public AgentResponse createAgent(CreateAgentRequest req) {
        log.info("[AGENT] Creating agent {}", req.agentId());
        if (agentRepository.existsByAgentIdAndDeletedAtIsNull(req.agentId())) {
            throw new IllegalArgumentException("Agent ID already exists: " + req.agentId());
        }
        Agent agent = new Agent();
        agent.setAgentId(req.agentId());
        agent.setAgentName(req.agentName());
        agent.setAgentStatus(req.agentStatus() != null ? req.agentStatus() : "ENABLE");
        agent.setPhone(req.phone());
        agent.setAddress(req.address());
        agent.setProvinceCode(req.provinceCode());
        agent.setMapUrl(req.mapUrl());
        agent.setLatitude(req.latitude());
        agent.setLongitude(req.longitude());
        agent.setPromotion(req.promotion());
        agent.setRemark1(req.remark1());
        agent.setRemark2(req.remark2());
        agent.setRemark3(req.remark3());
        agent.setRemark4(req.remark4());
        agent.setRemark5(req.remark5());
        return toResponse(agentRepository.save(agent));
    }

    public ShopResponse getShop(String shopId) {
        return agentRepository.findByAgentIdAndDeletedAtIsNull(shopId)
            .map(this::toShop)
            .orElseThrow(() -> ApiCodeException.notFound("SHOP_NOT_FOUND", "Shop not found: " + shopId, "shopId"));
    }

    /**
     * แอปสร้างร้านด้วยรหัสของแอปเอง · มีอยู่แล้วตอบ 409 ให้แอปรู้ว่าครั้งก่อนสำเร็จแล้ว ไม่เขียนทับของเดิม
     *
     * ยิงพร้อมกันสอง request ก็ไม่เกิดร้านซ้ำ: transaction เป็นแบบ IMMEDIATE (ดู application.yml)
     * ตัวที่สองรอคิวแล้วเห็นร้านที่ตัวแรกสร้าง · agent_id ไม่มี unique constraint จึงต้องพึ่งตรงนี้
     */
    @Transactional
    public ShopResponse createShop(CreateShopRequest req) {
        String shopId = req.shopId();
        if (!SHOP_ID.matcher(shopId).matches()) {
            throw ApiCodeException.badRequest("INVALID_SHOP_ID",
                "shopId must be 1-64 characters of A-Z a-z 0-9 . _ -", "shopId");
        }
        if (agentRepository.existsByAgentIdAndDeletedAtIsNull(shopId)) {
            throw ApiCodeException.conflict("SHOP_ALREADY_EXISTS", "Shop already exists: " + shopId, "shopId");
        }
        Agent shop = new Agent();
        shop.setAgentId(shopId);
        shop.setAgentStatus("ENABLE");
        ShopResponse created = applyAndSave(shop, new UpdateShopRequest(req.shopName(), req.phone(), req.address(),
            req.provinceCode(), req.mapUrl(), req.latitude(), req.longitude(), req.promotion()));
        log.info("[SHOP] Created shop={}", shopId);
        return created;
    }

    /** แก้ข้อมูลร้านที่มีอยู่ — ไม่สร้างให้ รหัสที่พิมพ์ผิดต้องได้ 404 ไม่ใช่ร้านใหม่ */
    @Transactional
    public ShopResponse updateShop(String shopId, UpdateShopRequest req) {
        Agent shop = agentRepository.findByAgentIdAndDeletedAtIsNull(shopId)
            .orElseThrow(() -> ApiCodeException.notFound("SHOP_NOT_FOUND", "Shop not found: " + shopId, "shopId"));
        ShopResponse updated = applyAndSave(shop, req);
        log.info("[SHOP] Updated shop={}", shopId);
        return updated;
    }

    private ShopResponse applyAndSave(Agent shop, UpdateShopRequest req) {
        shop.setAgentName(req.shopName().trim());
        if (req.phone()        != null) shop.setPhone(blankToNull(req.phone()));
        if (req.address()      != null) shop.setAddress(blankToNull(req.address()));
        if (req.provinceCode() != null) shop.setProvinceCode(blankToNull(req.provinceCode()));
        if (req.mapUrl()       != null) shop.setMapUrl(blankToNull(req.mapUrl()));
        if (req.latitude()     != null) shop.setLatitude(req.latitude());
        if (req.longitude()    != null) shop.setLongitude(req.longitude());
        if (req.promotion()    != null) shop.setPromotion(blankToNull(req.promotion()));
        // flush เพื่อให้ createdAt มีค่าก่อนตอบ (@CreationTimestamp ลงค่าตอน flush)
        return toShop(agentRepository.saveAndFlush(shop));
    }

    private static String blankToNull(String s) {
        return s.isBlank() ? null : s.trim();
    }

    private ShopResponse toShop(Agent a) {
        return new ShopResponse(a.getAgentId(), a.getAgentName(), a.getAgentStatus(), a.getPhone(), a.getAddress(),
            a.getProvinceCode(), a.getMapUrl(), a.getLatitude(), a.getLongitude(), a.getPromotion(),
            a.getCreatedAt() != null ? a.getCreatedAt().atOffset(java.time.ZoneOffset.ofHours(7)) : null);
    }

    @Transactional
    public AgentResponse updateAgent(String agentId, String newAgentId,
                                     String agentName, String agentStatus,
                                     String phone, String address, String mapUrl,
                                     String promotion, String remark1) {
        log.info("[AGENT] Updating agent {}", agentId);
        Agent agent = agentRepository.findByAgentIdAndDeletedAtIsNull(agentId)
            .orElseThrow(() -> new IllegalArgumentException("Agent not found: " + agentId));
        // เปลี่ยน agentId ได้ — FK อ้าง DB id (UUID) อยู่แล้ว booking/binding เดิมไม่กระทบ
        if (newAgentId != null && !newAgentId.isBlank() && !newAgentId.equals(agentId)) {
            if (agentRepository.existsByAgentIdAndDeletedAtIsNull(newAgentId)) {
                throw new IllegalArgumentException("Agent ID already exists: " + newAgentId);
            }
            agent.setAgentId(newAgentId);
        }
        if (agentName  != null) agent.setAgentName(agentName);
        if (agentStatus != null) agent.setAgentStatus(agentStatus);
        agent.setPhone(phone);
        agent.setAddress(address);
        agent.setMapUrl(mapUrl);
        agent.setPromotion(promotion);
        agent.setRemark1(remark1);
        return toResponse(agentRepository.save(agent));
    }

    @Transactional
    public AgentResponse deleteAgent(String agentId) {
        log.info("[AGENT] Deleting agent {}", agentId);
        Agent agent = agentRepository.findByAgentIdAndDeletedAtIsNull(agentId)
            .orElseThrow(() -> new IllegalArgumentException("Agent not found: " + agentId));
        agent.setDeletedAt(LocalDateTime.now());
        return toResponse(agentRepository.save(agent));
    }

    private AgentResponse toResponse(Agent a) {
        return new AgentResponse(
            a.getId(), a.getAgentId(), a.getAgentName(), a.getAgentStatus(),
            a.getPhone(), a.getAddress(), a.getProvinceCode(), a.getMapUrl(),
            a.getLatitude(), a.getLongitude(), a.getPromotion(),
            a.getRemark1(), a.getRemark2(), a.getRemark3(), a.getRemark4(), a.getRemark5(),
            a.getCreatedAt()
        );
    }
}
