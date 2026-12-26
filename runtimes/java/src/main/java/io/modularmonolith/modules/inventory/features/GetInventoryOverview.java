package io.modularmonolith.modules.inventory.features;

import io.modularmonolith.common.auth.AppAuthContext;
import io.modularmonolith.common.auth.IPermissionService;
import io.modularmonolith.common.auth.OptionalAuthentication;
import io.modularmonolith.common.domain.Result;
import io.modularmonolith.common.web.ApiResults;
import io.modularmonolith.modules.inventory.database.InventoryOverviewResponse;
import io.modularmonolith.modules.inventory.database.InventoryReadQueries;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** The GetInventoryOverview use case: its request types, handler, endpoint and event handlers. */
public final class GetInventoryOverview {
    private GetInventoryOverview() {
    }

    public static record GetInventoryOverviewQuery(boolean includePurchaseOrders) {
    }

    public static final class GetInventoryOverviewQueryHandler {
        private final InventoryReadQueries readQueries;

        public GetInventoryOverviewQueryHandler(InventoryReadQueries readQueries) {
            this.readQueries = readQueries;
        }
        public Result<InventoryOverviewResponse> handle(GetInventoryOverviewQuery query) {
            return Result.success(readQueries.computeOverview(query.includePurchaseOrders()));
        }
    }

    @RestController
    public static final class GetInventoryOverviewEndpoint {
        private final GetInventoryOverviewQueryHandler getOverviewHandler;

        public GetInventoryOverviewEndpoint(GetInventoryOverviewQueryHandler getOverviewHandler) {
            this.getOverviewHandler = getOverviewHandler;
        }

        @GetMapping("/api/inventory/overview")
        @OptionalAuthentication
        public ResponseEntity<Object> overview(HttpServletRequest req) {
            // Stock is public, purchase orders are not: the same rules as their lists.
            IPermissionService.AuthenticatedUser caller = AppAuthContext.currentUser(req);
            return ApiResults.ok(getOverviewHandler.handle(new GetInventoryOverviewQuery(
                    caller != null && caller.permissions().contains("inventory:modify"))));
        }
    }
}
