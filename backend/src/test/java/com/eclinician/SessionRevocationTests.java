package com.eclinician;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.eclinician.domains.dtos.request.LoginRequest;
import com.eclinician.domains.dtos.request.PasswordChangeRequest;
import com.eclinician.domains.dtos.request.TenantRequest;
import com.eclinician.domains.dtos.response.LoginResponse;
import com.eclinician.domains.enums.ClinicModule;
import com.eclinician.domains.enums.UserRole;
import com.eclinician.repositories.UserRepository;
import com.eclinician.services.AuthService;
import com.eclinician.services.TenantService;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;

/**
 * Closing an account, suspending a hospital or changing a password has to end the
 * sessions already open, not only stop the next sign-in. Otherwise a fired employee
 * keeps reading patient records until their access token expires, and a stolen refresh
 * token keeps renewing for a week after the password it was issued under is gone.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Transactional
class SessionRevocationTests {

    private static final String TENANT = "revocation-hospital";

    @Autowired MockMvc mvc;
    @Autowired AuthService auth;
    @Autowired TenantService tenants;
    @Autowired UserRepository users;
    @Autowired TestAccounts accounts;

    @Test
    void deactivatingAnAccountEndsTheAccessTokenItAlreadyHolds() throws Exception {
        String email = accounts.create(TENANT, UserRole.PHARMACIST);
        String bearer = "Bearer " + auth.login(new LoginRequest(email, TestAccounts.PASSWORD)).token();
        mvc.perform(get("/api/pharmacy/prescriptions").header(HttpHeaders.AUTHORIZATION, bearer))
                .andExpect(status().isOk());

        deactivate(email);

        mvc.perform(get("/api/pharmacy/prescriptions").header(HttpHeaders.AUTHORIZATION, bearer))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void reactivatingAnAccountDoesNotBringItsOldSessionsBack() throws Exception {
        String email = accounts.create(TENANT, UserRole.RECEPTIONIST);
        LoginResponse session = auth.login(new LoginRequest(email, TestAccounts.PASSWORD));

        deactivate(email);
        setActive(email, true);

        assertThatThrownBy(() -> auth.refresh(session.refreshToken()))
                .isInstanceOf(BadCredentialsException.class);
    }

    @Test
    void suspendingAHospitalEndsTheAccessTokensItsStaffAlreadyHold() throws Exception {
        tenants.create(new TenantRequest("revocation-clinic", "Revocation Clinic", "#123456",
                List.of(ClinicModule.PATIENTS)));
        String bearer = accounts.bearerFor("revocation-clinic", UserRole.CLINICIAN);
        mvc.perform(get("/api/stats/dashboard").header(HttpHeaders.AUTHORIZATION, bearer))
                .andExpect(status().isOk());

        tenants.setActive("revocation-clinic", false);

        mvc.perform(get("/api/stats/dashboard").header(HttpHeaders.AUTHORIZATION, bearer))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void anAdministratorResettingAPasswordEndsThatAccountsSessions() throws Exception {
        String email = accounts.create(TENANT, UserRole.LAB_TECHNICIAN);
        LoginResponse session = auth.login(new LoginRequest(email, TestAccounts.PASSWORD));

        mvc.perform(put("/api/staff/{id}", idOf(email))
                        .header(HttpHeaders.AUTHORIZATION, admin())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"Test Lab Technician\",\"email\":\"" + email
                                + "\",\"role\":\"LAB_TECHNICIAN\",\"password\":\"a-brand-new-password\"}"))
                .andExpect(status().isOk());

        assertThatThrownBy(() -> auth.refresh(session.refreshToken()))
                .isInstanceOf(BadCredentialsException.class);
    }

    @Test
    void anAdministratorRenamingStaffLeavesTheirSessionsAlone() throws Exception {
        String email = accounts.create(TENANT, UserRole.LAB_TECHNICIAN);
        LoginResponse session = auth.login(new LoginRequest(email, TestAccounts.PASSWORD));

        mvc.perform(put("/api/staff/{id}", idOf(email))
                        .header(HttpHeaders.AUTHORIZATION, admin())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"Renamed Technician\",\"email\":\"" + email
                                + "\",\"role\":\"LAB_TECHNICIAN\"}"))
                .andExpect(status().isOk());

        assertThat(auth.refresh(session.refreshToken()).token()).isNotBlank();
    }

    @Test
    void changingYourOwnPasswordEndsYourOtherSessionsButKeepsThisOne() throws Exception {
        String email = accounts.create(TENANT, UserRole.CLINICIAN);
        LoginResponse phone = auth.login(new LoginRequest(email, TestAccounts.PASSWORD));
        LoginResponse laptop = auth.login(new LoginRequest(email, TestAccounts.PASSWORD));

        String body = mvc.perform(post("/api/auth/password")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + laptop.token())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"currentPassword\":\"" + TestAccounts.PASSWORD
                                + "\",\"newPassword\":\"a-longer-password\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.token").isNotEmpty())
                .andExpect(jsonPath("$.refreshToken").isNotEmpty())
                .andReturn().getResponse().getContentAsString();

        assertThatThrownBy(() -> auth.refresh(phone.refreshToken()))
                .isInstanceOf(BadCredentialsException.class);
        assertThatThrownBy(() -> auth.refresh(laptop.refreshToken()))
                .isInstanceOf(BadCredentialsException.class);
        // The browser that made the change carries on with the pair it was just handed.
        String fresh = body.replaceAll(".*\"refreshToken\":\"([^\"]+)\".*", "$1");
        assertThat(auth.refresh(fresh).token()).isNotBlank();
    }

    @Test
    void changingAPasswordInTheServiceHandsBackANewSession() {
        String email = accounts.create(TENANT, UserRole.RECEPTIONIST);

        LoginResponse renewed = auth.changePassword(email,
                new PasswordChangeRequest(TestAccounts.PASSWORD, "a-longer-password"));

        assertThat(renewed.email()).isEqualTo(email);
        assertThat(auth.refresh(renewed.refreshToken()).token()).isNotBlank();
    }

    @Test
    void reopeningAnAccountDoesNotReviveTheAccessTokenItHeldWhenClosed() throws Exception {
        String email = accounts.create(TENANT, UserRole.PHARMACIST);
        String bearer = "Bearer " + auth.login(new LoginRequest(email, TestAccounts.PASSWORD)).token();

        deactivate(email);
        setActive(email, true);

        mvc.perform(get("/api/pharmacy/prescriptions").header(HttpHeaders.AUTHORIZATION, bearer))
                .andExpect(status().isUnauthorized());
        // A fresh sign-in after reopening works as normal.
        String fresh = "Bearer " + auth.login(new LoginRequest(email, TestAccounts.PASSWORD)).token();
        mvc.perform(get("/api/pharmacy/prescriptions").header(HttpHeaders.AUTHORIZATION, fresh))
                .andExpect(status().isOk());
    }

    @Test
    void liftingASuspensionDoesNotReviveTheSessionsItEnded() throws Exception {
        tenants.create(new TenantRequest("lifted-clinic", "Lifted Clinic", "#123456",
                List.of(ClinicModule.PATIENTS)));
        String email = accounts.create("lifted-clinic", UserRole.CLINICIAN);
        LoginResponse session = auth.login(new LoginRequest(email, TestAccounts.PASSWORD));

        tenants.setActive("lifted-clinic", false);
        tenants.setActive("lifted-clinic", true);

        mvc.perform(get("/api/stats/dashboard")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + session.token()))
                .andExpect(status().isUnauthorized());
        assertThatThrownBy(() -> auth.refresh(session.refreshToken()))
                .isInstanceOf(BadCredentialsException.class);
    }

    @Test
    void changingYourPasswordRefusesTheOtherDevicesAccessToken() throws Exception {
        String email = accounts.create(TENANT, UserRole.PHARMACIST);
        LoginResponse phone = auth.login(new LoginRequest(email, TestAccounts.PASSWORD));

        LoginResponse renewed = auth.changePassword(email,
                new PasswordChangeRequest(TestAccounts.PASSWORD, "a-longer-password"));

        mvc.perform(get("/api/pharmacy/prescriptions")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + phone.token()))
                .andExpect(status().isUnauthorized());
        mvc.perform(get("/api/pharmacy/prescriptions")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + renewed.token()))
                .andExpect(status().isOk());
    }

    @Test
    void replayingATokenSpentBeforeAPasswordChangeDoesNotEndTheNewSession() {
        String email = accounts.create(TENANT, UserRole.LAB_TECHNICIAN);
        LoginResponse phone = auth.login(new LoginRequest(email, TestAccounts.PASSWORD));
        auth.refresh(phone.refreshToken()); // phone's first token is now spent, not live

        LoginResponse renewed = auth.changePassword(email,
                new PasswordChangeRequest(TestAccounts.PASSWORD, "a-longer-password"));

        assertThatThrownBy(() -> auth.refresh(phone.refreshToken()))
                .isInstanceOf(BadCredentialsException.class);
        assertThat(auth.refresh(renewed.refreshToken()).token()).isNotBlank();
    }

    private void deactivate(String email) throws Exception {
        setActive(email, false);
    }

    private void setActive(String email, boolean active) throws Exception {
        mvc.perform(post("/api/staff/{id}/active", idOf(email))
                        .header(HttpHeaders.AUTHORIZATION, admin())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"active\":" + active + "}"))
                .andExpect(status().isOk());
    }

    private String idOf(String email) {
        return users.findByEmailIgnoreCase(email).orElseThrow().getId().toString();
    }

    private String admin() {
        return accounts.bearerFor(TENANT, UserRole.ADMINISTRATOR);
    }
}
