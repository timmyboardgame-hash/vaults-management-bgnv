package com.vault.config;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpMethod;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrlPattern;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** login หมดอายุ: เปิดหน้าปกติไปหน้า login · คำขอจากสคริปต์ได้ 401 ให้หน้าเว็บแจ้งคน ไม่ใช่ล้มเงียบ */
@WebMvcTest(controllers = ExpiredLoginTest.NoController.class)
@Import(SecurityConfig.class)
@TestPropertySource(properties = {"admin.username=u", "admin.password=p", "api.auth-code=test"})
class ExpiredLoginTest {

    @org.springframework.stereotype.Controller
    static class NoController {}

    @Autowired MockMvc mvc;

    @Test
    void openingAPageGoesToLoginWhateverTheAcceptHeader() throws Exception {
        mvc.perform(get("/bookings")).andExpect(status().isFound()).andExpect(redirectedUrlPattern("**/login"));
        mvc.perform(get("/bookings").header("Accept", "text/html"))
                .andExpect(status().isFound()).andExpect(redirectedUrlPattern("**/login"));
    }

    @Test
    void scriptRequestsGetA401WithAReadableMessage() throws Exception {
        for (HttpMethod m : new HttpMethod[]{HttpMethod.DELETE, HttpMethod.PATCH, HttpMethod.PUT}) {
            mvc.perform(request(m, "/bookings/BK-1")).andExpect(status().isUnauthorized())
                    .andExpect(content().string(containsString("ยังไม่ได้บันทึก")));
        }
        mvc.perform(post("/bindings").header("HX-Request", "true")).andExpect(status().isUnauthorized());
        mvc.perform(get("/booking-monitor").header("HX-Request", "true")).andExpect(status().isUnauthorized());
        mvc.perform(post("/vaults/v1/request-status").header("X-Requested-With", "XMLHttpRequest"))
                .andExpect(status().isUnauthorized());
    }
}
