package com.vault.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.provisioning.InMemoryUserDetailsManager;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;

import java.util.List;

@Configuration
@EnableWebSecurity
public class SecurityConfig {

    @Value("${admin.username}")
    private String adminUsername;

    @Value("${admin.password}")
    private String adminPassword;

    @Value("${api.auth-code}")
    private String apiAuthCode;

    /** Chain 1: REST API — x-auth-code header, stateless */
    @Bean
    @Order(1)
    public SecurityFilterChain apiFilterChain(HttpSecurity http) throws Exception {
        http
            .securityMatcher("/api/v1/**")
            .csrf(csrf -> csrf.disable())
            .cors(cors -> cors.configurationSource(corsConfigurationSource()))
            .sessionManagement(sm -> sm.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
            .authorizeHttpRequests(auth -> auth
                // iot callbacks มี x-iot-secret auth ของตัวเอง — ไม่ต้องการ x-auth-code
                .requestMatchers(org.springframework.http.HttpMethod.PATCH, "/api/v1/bookings/*/iot-event").permitAll()
                .requestMatchers(org.springframework.http.HttpMethod.POST, "/api/v1/vaults/*/iot-system-event").permitAll()
                // heartbeat จากตู้ — ตรวจด้วย x-iot-secret ในคอนโทรลเลอร์เหมือน callback ตัวอื่น
                .requestMatchers(org.springframework.http.HttpMethod.POST, "/api/v1/vaults/*/iot-status").permitAll()
                .anyRequest().authenticated()
            )
            .addFilterBefore(new ApiKeyAuthFilter(apiAuthCode),
                             UsernamePasswordAuthenticationFilter.class)
            .httpBasic(basic -> {})
            .exceptionHandling(ex -> ex
                .authenticationEntryPoint((req, res, e) -> {
                    res.setStatus(401);
                    res.setContentType("application/json");
                    res.getWriter().write("{\"error\":\"Unauthorized — provide x-auth-code header or Basic Auth\"}");
                })
            );

        return http.build();
    }

    /** Chain 2: Management UI — Form Login with session cookie */
    @Bean
    @Order(2)
    public SecurityFilterChain webFilterChain(HttpSecurity http) throws Exception {
        var loginPage = new org.springframework.security.web.authentication.LoginUrlAuthenticationEntryPoint("/login");
        http
            .csrf(csrf -> csrf.disable())
            .cors(cors -> cors.configurationSource(corsConfigurationSource()))
            .authorizeHttpRequests(auth -> auth
                .requestMatchers(
                    "/login", "/css/**", "/js/**", "/images/**",
                    "/hello",
                    "/swagger-ui/**", "/v3/api-docs/**", "/h2-console/**",
                    "/actuator/**"
                ).permitAll()
                .anyRequest().authenticated()
            )
            .formLogin(form -> form
                .loginPage("/login")
                .defaultSuccessUrl("/", true)
                .permitAll()
            )
            // คำขอจากสคริปต์ (fetch / htmx) ที่ login หมดอายุ ต้องได้ 401 ไม่ใช่ redirect
            // fetch ตาม redirect ไป /login ด้วย method เดิมแล้ววนจนล้มเงียบ ๆ หน้าเว็บเลยดูเหมือนบันทึกแล้ว (ดู js/session.js)
            .exceptionHandling(ex -> ex.authenticationEntryPoint(
                (req, res, e) -> {
                    if (!isScriptRequest(req)) {
                        loginPage.commence(req, res, e);
                        return;
                    }
                    res.setStatus(401);
                    res.setContentType("text/plain;charset=UTF-8");
                    res.getWriter().write("หมดเวลาเข้าสู่ระบบ — ยังไม่ได้บันทึก กรุณา login ใหม่");
                }))
            .logout(logout -> logout
                .logoutSuccessUrl("/login?logout")
                .permitAll()
            );

        return http.build();
    }

    /** PUT/PATCH/DELETE มาจากสคริปต์เสมอ (ฟอร์ม HTML ส่งไม่ได้) จึงครอบคลุมหน้าที่เปิดค้างไว้ก่อนมี session.js ด้วย */
    static boolean isScriptRequest(jakarta.servlet.http.HttpServletRequest req) {
        return req.getHeader("HX-Request") != null
            || "XMLHttpRequest".equals(req.getHeader("X-Requested-With"))
            || List.of("PUT", "PATCH", "DELETE").contains(req.getMethod());
    }

    @Bean
    public UserDetailsService userDetailsService(PasswordEncoder encoder) {
        var admin = User.builder()
            .username(adminUsername)
            .password(encoder.encode(adminPassword))
            .roles("ADMIN")
            .build();
        return new InMemoryUserDetailsManager(admin);
    }

    @Bean
    public PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }

    @Bean
    public CorsConfigurationSource corsConfigurationSource() {
        CorsConfiguration config = new CorsConfiguration();
        config.setAllowedOriginPatterns(List.of("*"));
        config.setAllowedMethods(List.of("GET", "POST", "PUT", "PATCH", "DELETE", "OPTIONS"));
        config.setAllowedHeaders(List.of("*"));
        config.setAllowCredentials(true);

        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        source.registerCorsConfiguration("/**", config);
        return source;
    }
}
