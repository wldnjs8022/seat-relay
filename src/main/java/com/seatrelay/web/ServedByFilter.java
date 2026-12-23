package com.seatrelay.web;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/** 어느 서버가 답했는지 헤더로 알린다. 서버를 여러 대 띄우고 하나를 죽여 볼 때 화면이 이것으로 표시한다. */
@Component
class ServedByFilter extends OncePerRequestFilter {

    private final String serverName;

    ServedByFilter(@Value("${relay.server-name}") String serverName) {
        this.serverName = serverName;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        response.setHeader("X-Served-By", serverName);
        chain.doFilter(request, response);
    }
}
