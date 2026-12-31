package com.weacsoft.aiApiCenter;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@ActiveProfiles("test")
@AutoConfigureMockMvc
@TestPropertySource(properties = "app.admin.auth-enabled=false")
class MduiStaticSmokeTest {

    @Autowired
    private MockMvc mockMvc;

    @Test
    void mduiAssetsAreServed() throws Exception {
        mockMvc.perform(get("/mdui/mdui.css")).andExpect(status().isOk());
        mockMvc.perform(get("/mdui/mdui.global.js")).andExpect(status().isOk());
    }
}