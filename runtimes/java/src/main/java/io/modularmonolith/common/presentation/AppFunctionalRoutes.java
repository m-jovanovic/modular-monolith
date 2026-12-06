package io.modularmonolith.common.presentation;

import io.modularmonolith.common.application.IPermissionService.AuthenticatedUser;
import io.modularmonolith.common.application.IRequestAuthenticator;
import io.modularmonolith.common.domain.Result;
import java.net.URI;
import java.util.Map;
import java.util.UUID;
import java.util.function.BiFunction;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.servlet.function.ServerRequest;
import org.springframework.web.servlet.function.ServerResponse;

public final class AppFunctionalRoutes {
    private AppFunctionalRoutes() {
    }

    public static ServerResponse guarded(
            ServerRequest req,
            IRequestAuthenticator authenticator,
            String requiredPermission,
            BiFunction<ServerRequest, AuthenticatedUser, ServerResponse> action) {
        String header = req.headers().firstHeader("Authorization");
        IRequestAuthenticator.AuthResult res = authenticator.authenticate(header);
        if (res.status() != IRequestAuthenticator.Status.AUTHORIZED || res.user() == null) {
            return ServerResponse.status(HttpStatus.UNAUTHORIZED).build();
        }
        if (!res.user().permissions().contains(requiredPermission)) {
            return ServerResponse.status(HttpStatus.FORBIDDEN).build();
        }
        return action.apply(req, res.user());
    }

    public static UUID pathUuid(ServerRequest req, String variable) {
        try {
            return UUID.fromString(req.pathVariable(variable));
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException("Invalid UUID parameter: " + variable, ex);
        }
    }

    public static <T> ServerResponse ok(Result<T> result) {
        return fromEntity(ApiResults.ok(result));
    }

    public static ServerResponse noContent(Result<Void> result) {
        return fromEntity(ApiResults.noContent(result));
    }

    public static ServerResponse created(String location, Map<String, Object> payload) {
        return ServerResponse.created(URI.create(location))
                .contentType(MediaType.APPLICATION_JSON)
                .body(payload);
    }

    public static ServerResponse fromEntity(ResponseEntity<Object> entity) {
        ServerResponse.BodyBuilder builder = ServerResponse.status(entity.getStatusCode());
        if (entity.getHeaders().getLocation() != null) {
            builder.location(entity.getHeaders().getLocation());
        }
        MediaType ct = entity.getHeaders().getContentType();
        if (ct != null) {
            builder.contentType(ct);
        }
        Object body = entity.getBody();
        return body != null ? builder.body(body) : builder.build();
    }
}
