package com.zzp.aiagent.security;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zzp.aiagent.common.ResultUtils;
import jakarta.servlet.*;
import jakarta.servlet.http.*;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import java.io.IOException;
import java.util.List;

public class SharedLoginFilter extends OncePerRequestFilter {
    private final CoreIdentityClient identity;
    private final ObjectMapper json;
    public SharedLoginFilter(CoreIdentityClient identity,ObjectMapper json) {this.identity=identity;this.json=json;}
    @Override protected boolean shouldNotFilter(HttpServletRequest request) {
        return !request.getRequestURI().startsWith("/api/v1/ai/");
    }
    @Override protected boolean shouldNotFilterAsyncDispatch() { return false; }
    @Override protected void doFilterInternal(HttpServletRequest request,HttpServletResponse response,FilterChain chain) throws IOException,ServletException {
        VerifiedIdentity actor;
        try {
            if (request.getAttribute(VerifiedIdentity.ATTRIBUTE) instanceof VerifiedIdentity accepted) {
                actor=accepted;
                actor.revalidate();
            } else {
                String authorization=request.getHeader("Authorization");
                if(authorization==null || !authorization.startsWith("Bearer ")) throw new LoginFailure(401);
                actor=identity.verify(authorization.substring(7));
            }
        } catch(LoginFailure failure) {
            response.setStatus(failure.status()); response.setContentType("application/json;charset=UTF-8");
            json.writeValue(response.getOutputStream(),ResultUtils.error(failure.code(),failure.getMessage())); return;
        }
        request.setAttribute(VerifiedIdentity.ATTRIBUTE,actor);
        var context=SecurityContextHolder.createEmptyContext();
        context.setAuthentication(new UsernamePasswordAuthenticationToken(actor,null,List.of()));
        SecurityContextHolder.setContext(context);
        try (var scope=UserExecutionContext.open(actor)) { chain.doFilter(request,response); }
        finally { SecurityContextHolder.clearContext(); }
    }
}
