package com.ecommerce.authservice.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;

import java.io.IOException;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class JwtAuthFilterTest {

    @Mock
    private JwtService jwtService;

    @InjectMocks
    private JwtAuthFilter jwtAuthFilter;

    @BeforeEach
    @AfterEach
    void setUp() {
        SecurityContextHolder.clearContext();
    }

    @Test
    @DisplayName("Запрос без заголовка Authorization или без Bearer проходит дальше без аутентификации")
    void shouldSkipFilterWhenAuthorizationHeaderMissingOrNotBearer() throws ServletException, IOException {
        MockHttpServletRequest noHeaderRequest = new MockHttpServletRequest();
        MockHttpServletResponse response = new MockHttpServletResponse();
        FilterChain filterChain = mock(FilterChain.class);

        jwtAuthFilter.doFilter(noHeaderRequest, response, filterChain);

        assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
        verify(filterChain).doFilter(noHeaderRequest, response);

        MockHttpServletRequest basicHeaderRequest = new MockHttpServletRequest();
        basicHeaderRequest.addHeader("Authorization", "Basic dXNlcjpwYXNz");
        FilterChain secondChain = mock(FilterChain.class);

        jwtAuthFilter.doFilter(basicHeaderRequest, response, secondChain);

        verifyNoInteractions(jwtService);
        verify(secondChain).doFilter(basicHeaderRequest, response);
    }

    @Test
    @DisplayName("Валидный Bearer JWT устанавливает Authentication с ролями в SecurityContext")
    void shouldAuthenticateUserWhenTokenValid() throws ServletException, IOException {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader("Authorization", "Bearer valid-jwt");
        MockHttpServletResponse response = new MockHttpServletResponse();
        FilterChain filterChain = mock(FilterChain.class);

        when(jwtService.isTokenValid("valid-jwt")).thenReturn(true);
        when(jwtService.extractEmail("valid-jwt")).thenReturn("jwt@example.com");
        when(jwtService.extractRoles("valid-jwt")).thenReturn(List.of(
                "ROLE_USER", "ROLE_ADMIN"
        ));

        jwtAuthFilter.doFilter(request, response, filterChain);


        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        assertThat(auth).isNotNull();
        assertThat(auth.getPrincipal()).isEqualTo("jwt@example.com");
        assertThat(auth.getAuthorities()).hasSize(2);
        assertThat(auth.getAuthorities())
                .extracting("authority")
                .containsExactlyInAnyOrder("ROLE_USER", "ROLE_ADMIN");
        verify(filterChain).doFilter(request, response);
    }

    @Test
    @DisplayName("Невалидный JWT не заполняет SecurityContext")
    void shouldNotAuthenticateWhenTokenInvalid() throws ServletException, IOException {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader("Authorization", "Bearer invalid-jwt");
        MockHttpServletResponse response = new MockHttpServletResponse();
        FilterChain filterChain = mock(FilterChain.class);

        when(jwtService.isTokenValid("invalid-jwt")).thenReturn(false);

        jwtAuthFilter.doFilter(request, response, filterChain);

        assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
        verify(jwtService, never()).extractEmail("invalid-jwt");
        verify(filterChain).doFilter(request, response);
    }

    @Test
    @DisplayName("Если SecurityContext уже содержит аутентификацию, фильтр не перезаписывает её")
    void shouldKeepExistingAuthenticationWhenAlreadyPresent() throws ServletException, IOException {
        UsernamePasswordAuthenticationToken existingAuth =
                new UsernamePasswordAuthenticationToken("existing@example.com", null, List.of());
        SecurityContextHolder.getContext().setAuthentication(existingAuth);

        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader("Authorization", "Bearer valid-jwt");
        MockHttpServletResponse response = new MockHttpServletResponse();
        FilterChain filterChain = mock(FilterChain.class);

        when(jwtService.isTokenValid("valid-jwt")).thenReturn(true);

        jwtAuthFilter.doFilter(request, response, filterChain);

        assertThat(SecurityContextHolder.getContext().getAuthentication()).isSameAs(existingAuth);
        verify(jwtService, never()).extractEmail("valid-jwt");
        verify(filterChain).doFilter(request, response);
    }
}
