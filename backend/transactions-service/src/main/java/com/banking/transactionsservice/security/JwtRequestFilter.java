package com.banking.transactionsservice.security;

import io.jsonwebtoken.ExpiredJwtException;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.authentication.WebAuthenticationDetailsSource;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;

@Component
public class JwtRequestFilter extends OncePerRequestFilter {

    private static final Logger logger = LoggerFactory.getLogger(JwtRequestFilter.class);

    @Autowired
    private JwtTokenUtil jwtTokenUtil;

    @Autowired(required = false)
    private OpenBankingInternalTokens internalTokens;

    @Autowired(required = false)
    private AiReviewerInternalTokens aiReviewerTokens;

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {

        // Skip authentication for public endpoints
        if (isPublicEndpoint(request)) {
            chain.doFilter(request, response);
            return;
        }

        final String requestTokenHeader = request.getHeader("Authorization");

        // A read-only openbanking-service token (separate key, allowlisted reads only).
        // Anything else carrying such a token falls through to the customer JWT check
        // below, which rejects it.
        if (internalTokens != null && requestTokenHeader != null && requestTokenHeader.startsWith("Bearer ")
                && SecurityContextHolder.getContext().getAuthentication() == null) {
            var identity = internalTokens.verify(request.getMethod(), request.getRequestURI(), requestTokenHeader.substring(7));
            if (identity.isPresent()) {
                var authToken = new UsernamePasswordAuthenticationToken(identity.get().actor(), null,
                        List.of(new SimpleGrantedAuthority("ROLE_OPENBANKING_READ")));
                authToken.setDetails(new UserAuthenticationDetails(request, identity.get().userId()));
                SecurityContextHolder.getContext().setAuthentication(authToken);
                chain.doFilter(request, response);
                return;
            }
        }

        // The ai-worker review token (separate key, exactly two allowlisted admin paths).
        if (aiReviewerTokens != null && requestTokenHeader != null && requestTokenHeader.startsWith("Bearer ")
                && SecurityContextHolder.getContext().getAuthentication() == null) {
            var identity = aiReviewerTokens.verify(request.getMethod(), request.getRequestURI(), requestTokenHeader.substring(7));
            if (identity.isPresent()) {
                var authToken = new UsernamePasswordAuthenticationToken(identity.get().actor(), null,
                        List.of(new SimpleGrantedAuthority("ROLE_AI_REVIEWER")));
                authToken.setDetails(new UserAuthenticationDetails(request, 0L));
                SecurityContextHolder.getContext().setAuthentication(authToken);
                chain.doFilter(request, response);
                return;
            }
        }

        String username = null;
        String jwtToken = null;

        // JWT Token is in the form "Bearer token". Remove Bearer word and get only the Token
        if (requestTokenHeader != null && requestTokenHeader.startsWith("Bearer ")) {
            jwtToken = requestTokenHeader.substring(7);
            try {
                username = jwtTokenUtil.getUsernameFromToken(jwtToken);
                logger.debug("Extracted username '{}' from JWT token", username);
            } catch (IllegalArgumentException e) {
                logger.error("Unable to get JWT Token: {}", e.getMessage());
            } catch (ExpiredJwtException e) {
                logger.error("JWT Token has expired: {}", e.getMessage());
            } catch (io.jsonwebtoken.JwtException e) {
                // Bad signature or malformed token: unauthenticated (401), not a server error.
                logger.warn("JWT Token rejected: {}", e.getMessage());
            }
        } else if (!isPublicEndpoint(request)) {
            logger.warn("JWT Token does not begin with Bearer String. Header: {}", requestTokenHeader);
        }

        // Once we get the token validate it.
        if (username != null && SecurityContextHolder.getContext().getAuthentication() == null) {
            
            // if token is valid configure Spring Security to manually set authentication
            if (jwtTokenUtil.validateToken(jwtToken)) {
                
                // Get user roles from token
                String roles = jwtTokenUtil.getRolesFromToken(jwtToken);
                Long userId = jwtTokenUtil.getUserIdFromToken(jwtToken);
                
                // Convert roles string to authorities
                List<GrantedAuthority> authorities = Arrays.stream(roles.split(","))
                        .map(role -> new SimpleGrantedAuthority("ROLE_" + role.trim()))
                        .collect(Collectors.toList());

                UsernamePasswordAuthenticationToken authToken = 
                        new UsernamePasswordAuthenticationToken(username, null, authorities);
                        
                // Add user ID to authentication details
                UserAuthenticationDetails authDetails = new UserAuthenticationDetails(request, userId);
                authToken.setDetails(authDetails);
                
                // Set the authentication in the security context
                SecurityContextHolder.getContext().setAuthentication(authToken);
                
                logger.debug("User '{}' authenticated with roles: {}", username, roles);
            } else {
                logger.warn("JWT token validation failed for user: {}", username);
            }
        }
        chain.doFilter(request, response);
    }

    private boolean isPublicEndpoint(HttpServletRequest request) {
        String path = request.getRequestURI();
        return path.equals("/health") || path.startsWith("/actuator");
    }
}
