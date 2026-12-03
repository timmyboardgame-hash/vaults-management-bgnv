package com.vault.dto;

/**
 * สุขภาพตู้ — คนละแกนกับการใช้งาน (VaultUsageResponse.usage)
 *
 * UNKNOWN = ยังไม่เคยได้ข้อความจากตู้เลย ไม่ใช่ offline จึงไม่ห้ามจอง
 */
public enum VaultHealth { ONLINE, OFFLINE, LOCKDOWN, UNKNOWN }
