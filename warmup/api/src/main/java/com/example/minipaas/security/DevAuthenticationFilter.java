package com.example.minipaas.security;

import com.example.minipaas.service.DevTenant;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.net.InetAddress;
import java.net.UnknownHostException;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Authentication off ({@code auth.mode=dev}), for running the control plane on a laptop: a
 * request from this machine acts as an admin of the development tenant. Requests from anywhere
 * else, or through a proxy, stay anonymous and are refused, so a control plane started in dev
 * mode by mistake is not open to the network.
 */
class DevAuthenticationFilter extends OncePerRequestFilter {

	static final PlatformUser DEV_USER = new PlatformUser("dev", "developer", DevTenant.ID, "dev", Role.ADMIN);

	@Override
	protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
			throws ServletException, IOException {
		if (isLocal(request)) {
			SecurityContext context = SecurityContextHolder.createEmptyContext();
			context.setAuthentication(new PlatformAuthentication(DEV_USER, null));
			SecurityContextHolder.setContext(context);
		}
		chain.doFilter(request, response);
	}

	private static boolean isLocal(HttpServletRequest request) {
		if (request.getHeader("X-Forwarded-For") != null || request.getHeader("Forwarded") != null) {
			return false;
		}
		try {
			return InetAddress.getByName(request.getRemoteAddr()).isLoopbackAddress();
		} catch (UnknownHostException notAnAddress) {
			return false;
		}
	}
}
