package com.travelmind.utils;

import com.travelmind.dto.UserDTO;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ThreadLocalCleanupTest {

    @AfterEach
    void cleanup() {
        // 断言失败时也不把身份留给其它测试
        UserHolder.removeUser();
    }

    @Test
    void afterCompletionRemovesUser() throws Exception {
        UserDTO user = new UserDTO();
        user.setId(7L);
        user.setNickName("tester");
        UserHolder.saveUser(user);

        RefreshTokenInterceptor interceptor = new RefreshTokenInterceptor(null);
        interceptor.afterCompletion(new MockHttpServletRequest(),
                new MockHttpServletResponse(), new Object(), null);

        assertNull(UserHolder.getUser());
    }

    @Test
    void noTokenRequestStillClearsResidue() throws Exception {
        RefreshTokenInterceptor interceptor = new RefreshTokenInterceptor(null);
        MockHttpServletRequest request = new MockHttpServletRequest();
        MockHttpServletResponse response = new MockHttpServletResponse();

        assertTrue(interceptor.preHandle(request, response, new Object()));
        UserHolder.saveUser(new UserDTO());
        interceptor.afterCompletion(request, response, new Object(), null);

        assertNull(UserHolder.getUser());
    }
}
