package com.ai.daily.service.impl;

import com.ai.daily.entity.InviteCode;
import com.ai.daily.entity.User;
import com.ai.daily.service.InviteCodeService;
import org.junit.jupiter.api.Test;
import org.springframework.security.crypto.password.PasswordEncoder;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class UserServiceImplTest {

    @Test
    void rejectsDemoAccountBeforePasswordVerification() {
        PasswordEncoder passwordEncoder = mock(PasswordEncoder.class);
        UserServiceImpl userService = spy(new UserServiceImpl(
                passwordEncoder,
                mock(InviteCodeService.class)
        ));
        User demo = new User();
        demo.setEmail("demo@example.com");
        demo.setPasswordHash("public-password-hash");
        demo.setAccountType(User.ACCOUNT_DEMO);
        demo.setEnabled(true);
        doReturn(demo).when(userService).findByEmail("demo@example.com");

        User authenticated = userService.authenticate(" Demo@Example.com ", "public-password");

        assertThat(authenticated).isNull();
        verify(passwordEncoder, never()).matches("public-password", "public-password-hash");
    }

    @Test
    void registerFailsAndRollsBackWhenInviteCodeRedemptionLosesRace() {
        PasswordEncoder passwordEncoder = mock(PasswordEncoder.class);
        InviteCodeService inviteCodeService = mock(InviteCodeService.class);
        UserServiceImpl userService = spy(new UserServiceImpl(passwordEncoder, inviteCodeService));

        InviteCode code = new InviteCode();
        code.setId(5L);
        code.setCode("INVITE1234");
        doReturn(null).when(userService).findByEmail("new@example.com");
        when(inviteCodeService.findByCode("INVITE1234")).thenReturn(code);
        when(passwordEncoder.encode("secret123")).thenReturn("encoded");
        doReturn(true).when(userService).save(any(User.class));
        when(inviteCodeService.markUsed("INVITE1234", null)).thenReturn(false);

        assertThatThrownBy(() -> userService.register("new@example.com", "secret123", "Tester", "INVITE1234"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("邀请码");
    }
}
