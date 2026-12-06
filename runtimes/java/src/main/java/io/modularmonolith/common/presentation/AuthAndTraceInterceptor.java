package io.modularmonolith.common.presentation;

import io.modularmonolith.common.application.IPermissionService;
import io.modularmonolith.common.application.IRequestAuthenticator;
import io.modularmonolith.common.application.TraceContext;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.Map;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerInterceptor;

public final class AuthAndTraceInterceptor implements HandlerInterceptor {
    private static final String ATTR_SPAN = "io.modularmonolith.httpSpan";

    private final IRequestAuthenticator authenticator;

    public AuthAndTraceInterceptor(IRequestAuthenticator authenticator) {
        this.authenticator = authenticator;
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        String incomingTraceParent = request.getHeader("traceparent");
        TraceContext.SpanScope span = TraceContext.startSpan(
                request.getMethod() + " " + request.getRequestURI(),
                TraceContext.SpanKind.SERVER,
                incomingTraceParent,
                Map.of(
                        "http.request.method", request.getMethod(),
                        "url.path", request.getRequestURI()));
        request.setAttribute(ATTR_SPAN, span);
        response.setHeader("traceparent", span.context().toTraceParent());

        if ("OPTIONS".equalsIgnoreCase(request.getMethod())) {
            return true;
        }

        if (!(handler instanceof HandlerMethod handlerMethod)) {
            return true;
        }

        RequirePermission requirePermission = handlerMethod.getMethodAnnotation(RequirePermission.class);
        if (requirePermission == null) {
            return true;
        }

        String authHeader = request.getHeader("Authorization");
        IRequestAuthenticator.AuthResult authResult = authenticator.authenticate(authHeader);
        if (authResult.status() != IRequestAuthenticator.Status.AUTHORIZED || authResult.user() == null) {
            response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
            return false;
        }

        IPermissionService.AuthenticatedUser user = authResult.user();
        request.setAttribute(AppAuthContext.ATTR_USER, user);

        String needed = requirePermission.value();
        if (!user.permissions().contains(needed)) {
            response.setStatus(HttpServletResponse.SC_FORBIDDEN);
            return false;
        }

        return true;
    }

    @Override
    public void afterCompletion(
            HttpServletRequest request,
            HttpServletResponse response,
            Object handler,
            Exception ex) {
        Object attr = request.getAttribute(ATTR_SPAN);
        if (attr instanceof TraceContext.SpanScope span) {
            if (ex != null || response.getStatus() >= 500) {
                span.recordError(ex);
            }
            span.close();
        }
    }
}
