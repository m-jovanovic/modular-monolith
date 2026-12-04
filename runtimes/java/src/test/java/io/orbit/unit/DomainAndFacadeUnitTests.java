package io.orbit.unit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.orbit.api.DemoPersonasCatalog;
import io.orbit.api.SystemHttpRouter;
import io.orbit.api.WorkspaceBootstrap;
import io.orbit.common.application.ICacheService;
import io.orbit.common.application.IDateTimeProvider;
import io.orbit.common.application.IEventBus;
import io.orbit.common.application.IEventBusDiagnostics;
import io.orbit.common.application.IRequestAuthenticator;
import io.orbit.common.application.OrbitException;
import io.orbit.common.domain.DomainError;
import io.orbit.common.domain.Result;
import io.orbit.common.infrastructure.OrbitEnvironmentConfig;
import io.orbit.modules.catalog.domain.categories.Category;
import io.orbit.modules.catalog.domain.products.Product;
import io.orbit.modules.catalog.integrationevents.ProductDiscontinuedIntegrationEvent;
import io.orbit.modules.catalog.integrationevents.ProductPublishedIntegrationEvent;
import io.orbit.modules.inventory.application.InventoryApplicationFacade;
import io.orbit.modules.inventory.domain.purchaseorders.IPurchaseOrderRepository;
import io.orbit.modules.inventory.application.abstractions.IInventoryReadQueries;
import io.orbit.modules.inventory.application.reservations.commitdispatchedstock.ShipmentDispatchedIntegrationEventHandler;
import io.orbit.modules.inventory.application.reservations.releaseorderstock.OrderCancelledIntegrationEventHandler;
import io.orbit.modules.inventory.application.reservations.reserveorderstock.OrderPlacedIntegrationEventHandler;
import io.orbit.modules.inventory.application.stock.markstockdiscontinued.ProductDiscontinuedIntegrationEventHandler;
import io.orbit.modules.inventory.application.stock.provisionstockitem.ProductPublishedIntegrationEventHandler;
import io.orbit.modules.inventory.domain.abstractions.IInventoryUnitOfWork;
import io.orbit.modules.inventory.domain.reservations.IStockReservationRepository;
import io.orbit.modules.inventory.domain.reservations.ReservationStatus;
import io.orbit.modules.inventory.domain.reservations.ReservedLineSnapshot;
import io.orbit.modules.inventory.domain.reservations.StockReservation;
import io.orbit.modules.inventory.domain.stock.IStockRepository;
import io.orbit.modules.inventory.domain.stock.StockItem;
import io.orbit.modules.inventory.domain.stock.StockMovement;
import io.orbit.modules.inventory.integrationevents.OrderStockRejectedIntegrationEvent;
import io.orbit.modules.inventory.integrationevents.OrderStockReservedIntegrationEvent;
import io.orbit.modules.inventory.integrationevents.ReservedOrderLineContract;
import io.orbit.modules.orders.application.OrdersApplicationFacade;
import io.orbit.modules.orders.application.customers.updatecustomerprofile.UserProfileUpdatedIntegrationEventHandler;
import io.orbit.modules.orders.application.customers.upsertcustomer.UserRegisteredIntegrationEventHandler;
import io.orbit.modules.orders.application.orders.confirmorderstock.OrderStockReservedIntegrationEventHandler;
import io.orbit.modules.orders.application.orders.markorderdelivered.ShipmentDeliveredIntegrationEventHandler;
import io.orbit.modules.orders.application.orders.rejectorderstock.OrderStockRejectedIntegrationEventHandler;
import io.orbit.modules.orders.domain.customers.Customer;
import io.orbit.modules.orders.domain.orders.Order;
import io.orbit.modules.orders.domain.orders.OrderLineSnapshot;
import io.orbit.modules.orders.domain.orders.OrderStatus;
import io.orbit.modules.orders.integrationevents.OrderCancelledIntegrationEvent;
import io.orbit.modules.orders.integrationevents.OrderLineItemContract;
import io.orbit.modules.orders.integrationevents.OrderPlacedIntegrationEvent;
import io.orbit.modules.shipments.application.ShipmentsApplicationFacade;
import io.orbit.modules.shipments.domain.shipments.Shipment;
import io.orbit.modules.shipments.domain.shipments.ShipmentItemInput;
import io.orbit.modules.shipments.integrationevents.ShipmentDeliveredIntegrationEvent;
import io.orbit.modules.shipments.integrationevents.ShipmentDispatchedIntegrationEvent;
import io.orbit.modules.users.application.UsersApplicationFacade;
import io.orbit.modules.users.application.abstractions.IUsersReadQueries;
import io.orbit.modules.users.application.authentication.loginuser.LoginUserCommand;
import io.orbit.modules.users.application.authentication.registeruser.RegisterUserCommand;
import io.orbit.modules.users.domain.abstractions.IJwtProvider;
import io.orbit.modules.users.domain.abstractions.IPasswordHasher;
import io.orbit.modules.users.domain.abstractions.IUsersUnitOfWork;
import io.orbit.modules.users.domain.users.IUserRepository;
import io.orbit.modules.users.domain.users.Permission;
import io.orbit.modules.users.domain.users.Role;
import io.orbit.modules.users.domain.users.User;
import io.orbit.modules.users.domain.users.UserErrors;
import io.orbit.modules.users.domain.users.UserRegisteredDomainEvent;
import io.orbit.modules.users.presentation.authentication.LoginUserEndpoint;
import io.orbit.modules.users.presentation.authentication.RegisterUserEndpoint;
import io.orbit.modules.users.presentation.users.GetCurrentUserEndpoint;
import io.orbit.modules.users.presentation.users.UpdateUserProfileEndpoint;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.servlet.function.RouterFunction;
import org.springframework.web.servlet.function.ServerRequest;
import org.springframework.web.servlet.function.ServerResponse;

class DomainAndFacadeUnitTests {
    private static final Instant NOW = Instant.parse("2026-12-03T12:00:00Z");

    @Test
    void usersCatalogInventoryOrdersShipmentsDomainEdgeCases() {
        // Users domain
        assertEquals(Role.ADMIN, Role.fromName("Admin"));
        assertEquals(Role.CATALOG_MANAGER, Role.fromName("CatalogManager"));
        assertEquals(Role.WAREHOUSE_OPERATOR, Role.fromName("WarehouseOperator"));
        assertEquals(Role.CUSTOMER, Role.fromName("Customer"));
        assertNull(Role.fromName("Unknown"));
        assertNull(Role.fromName(null));
        assertFalse(Permission.ALL.isEmpty());
        assertEquals("users:read", Permission.GET_USER.code());

        assertTrue(User.create(" ", "A", "B", "hash", Role.CUSTOMER, NOW).isFailure());
        assertTrue(User.createFromExternalIdentity(" ", "a@b.io", "A", "B", Role.CUSTOMER, NOW).isFailure());
        assertTrue(User.createFromExternalIdentity("sub1", " ", "A", "B", Role.CUSTOMER, NOW).isFailure());

        User ext = User.createFromExternalIdentity("sub-1", "ext@orbit.io", "Jane", "Doe", Role.CUSTOMER, NOW).value();
        assertEquals("sub-1", ext.identityId());
        assertNull(ext.passwordHash());
        assertEquals(NOW, ext.createdAtUtc());
        ext.linkExternalIdentity("sub-2");
        assertEquals("sub-2", ext.identityId());
        ext.linkExternalIdentity("   ");
        assertEquals("sub-2", ext.identityId());
        assertTrue(ext.updateProfile("Jane", "Doe", NOW).isSuccess()); // no-op branch
        assertTrue(ext.updateProfile("Janet", "Smith", NOW).isSuccess());
        ext.setSingleRole(Role.ADMIN);
        assertEquals(List.of(Role.ADMIN), ext.roles());

        User rehydratedUser = User.rehydrate(
                UUID.randomUUID(), "inactive@orbit.io", "In", "Active", "hash", "id-x", false, NOW, List.of(Role.CUSTOMER));
        assertFalse(rehydratedUser.isActive());

        // Catalog domain
        assertTrue(Category.create("", "Name", "Desc", NOW).isFailure());
        assertTrue(Category.create("slug", "", "Desc", NOW).isFailure());
        Category cat = Category.create("COMPUTE", "Compute", null, NOW).value();
        assertEquals("compute", cat.slug());
        assertEquals("", cat.description());
        assertEquals(NOW, cat.createdAtUtc());
        Category catReh = Category.rehydrate(cat.id(), cat.slug(), cat.name(), "d", NOW);
        assertEquals("d", catReh.description());

        Product prod = Product.createDraft(cat.id(), "sku-2", "Node", null, new BigDecimal("100"), null, 0, -5, -1, NOW).value();
        assertEquals("USD", prod.currency());
        assertEquals(1, prod.weightGrams());
        assertEquals(0, prod.initialStockQuantity());
        assertEquals(0, prod.reorderThreshold());
        assertEquals(NOW, prod.createdAtUtc());
        assertEquals(NOW, prod.updatedAtUtc());
        assertTrue(prod.updateDetails("Node v2", null, 500, NOW).isSuccess());
        assertTrue(prod.updatePrice(new BigDecimal("100.00"), NOW).isSuccess()); // no-op same price
        assertTrue(prod.updatePrice(new BigDecimal("120.00"), NOW).isSuccess()); // draft price change raises no event
        assertTrue(prod.domainEvents().isEmpty());
        assertTrue(prod.updatePrice(BigDecimal.ZERO, NOW).isFailure());
        assertTrue(prod.publish(NOW).isSuccess());
        assertTrue(prod.publish(NOW).isFailure()); // already published
        assertTrue(prod.discontinue(NOW).isSuccess());
        assertTrue(prod.discontinue(NOW).isFailure()); // already discontinued
        assertTrue(prod.updateDetails("X", "Y", 10, NOW).isFailure());

        // Inventory domain
        StockItem.ProvisionedStock zeroStock = StockItem.provision(prod.id(), "SKU-2", "Node", 0, 2, NOW);
        assertNull(zeroStock.initialMovement());
        StockItem si = zeroStock.item();
        assertTrue(si.restock(0, "ref", NOW).isFailure());
        StockMovement m1 = si.restock(10, null, NOW).value();
        assertEquals("Manual warehouse restock", m1.reference());
        assertEquals(si.id(), m1.stockItemId());
        assertEquals(prod.id(), m1.productId());
        assertEquals("SKU-2", m1.sku());
        assertEquals(NOW, m1.occurredAtUtc());
        assertTrue(si.reserve(0, "ORB-1", NOW).isFailure());
        assertTrue(si.reserve(5, "ORB-1", NOW).isSuccess());
        assertTrue(si.adjust(-6, null, "drop below reserved", NOW).isFailure());
        StockMovement adj = si.adjust(-2, 4, null, NOW).value();
        assertEquals("Inventory cycle count adjustment", adj.reference());
        assertEquals(4, si.reorderThreshold());
        si.markDiscontinued(NOW);
        assertTrue(si.isDiscontinued());
        assertTrue(si.restock(5, "ref", NOW).isFailure());

        StockReservation resv = StockReservation.createReserved(
                UUID.randomUUID(), UUID.randomUUID(), "ORB-1", "Buyer", "St", "City", "US", "10001",
                List.of(new ReservedLineSnapshot(prod.id(), "SKU-2", "Node", 2)), NOW);
        assertEquals(ReservationStatus.Reserved, resv.status());
        assertTrue(resv.markReleased(NOW));
        assertFalse(resv.markReleased(NOW));
        assertFalse(resv.markCommitted(NOW));
        assertEquals("City", resv.shippingCity());
        assertEquals("US", resv.shippingCountry());
        assertEquals("10001", resv.shippingPostalCode());
        assertEquals("St", resv.shippingStreet());
        assertEquals("Buyer", resv.recipientName());
        assertEquals(NOW, resv.createdAtUtc());
        assertEquals(NOW, resv.updatedAtUtc());
        assertNull(resv.rejectionReason());

        StockReservation rej = StockReservation.createRejected(UUID.randomUUID(), "ORB-2", null, "shortage", NOW);
        assertEquals(ReservationStatus.Rejected, rej.status());
        assertEquals("", rej.recipientName());
        assertEquals("shortage", rej.rejectionReason());

        // Orders domain
        Customer cust = Customer.create(UUID.randomUUID(), "BUYER@ORBIT.IO", null, null, NOW);
        assertEquals("buyer@orbit.io", cust.email());
        assertEquals("", cust.fullName());
        cust.updateName("Liam", "Buyer");
        assertEquals("Liam Buyer", cust.fullName());
        assertEquals(NOW, cust.createdAtUtc());
        Customer custReh = Customer.rehydrate(cust.id(), cust.email(), "Liam", "Buyer", NOW);
        assertEquals("Liam", custReh.firstName());
        assertEquals("Buyer", custReh.lastName());

        assertTrue(Order.create(cust.id(), "Liam", null, cust.email(), "St", "City", "US", "10001", "USD", List.of(), NOW).isFailure());
        Order ord = Order.create(
                cust.id(), "Liam", "", cust.email(), "St", "City", "US", "10001", "usd",
                List.of(new OrderLineSnapshot(prod.id(), "SKU-2", "Node", 1, new BigDecimal("100"))), NOW).value();
        assertEquals("USD", ord.currency());
        assertEquals(NOW, ord.createdAtUtc());
        ord.rejectNoStock("Out of stock", NOW);
        assertEquals(OrderStatus.StockRejected, ord.status());
        assertEquals("Out of stock", ord.rejectionReason());
        ord.markShipped("DHL", "TRK", NOW); // no-op when StockRejected
        assertEquals(OrderStatus.StockRejected, ord.status());

        Order ord2 = Order.create(
                cust.id(), "Liam", "Receiver", cust.email(), "St", "City", "US", "10001", "USD",
                List.of(new OrderLineSnapshot(prod.id(), "SKU-2", "Node", 1, new BigDecimal("100"))), NOW).value();
        assertTrue(ord2.cancel(null, NOW).isSuccess());
        assertEquals("Customer requested cancellation", ord2.cancellationReason());

        // Shipments domain
        Shipment shp = Shipment.create(
                ord2.id(), ord2.orderNumber(), "Receiver", "St", "City", "US", "10001",
                List.of(new ShipmentItemInput(prod.id(), "SKU-2", "Node", 1)), NOW);
        assertTrue(shp.confirmDelivery(NOW).isFailure()); // cannot deliver while Pending
        assertTrue(shp.cancelBeforeDispatch(NOW).isSuccess());
        assertTrue(shp.cancelBeforeDispatch(NOW).isSuccess()); // idempotent cancel
        assertTrue(shp.startPicking(NOW).isFailure());
        assertTrue(shp.markPacked(NOW).isFailure());
        assertTrue(shp.dispatch("DHL", "TRK-1", NOW).isFailure());
        assertEquals(NOW, shp.createdAtUtc());
        assertNull(shp.dispatchedAtUtc());
        assertNull(shp.deliveredAtUtc());
        assertEquals(1, shp.items().size());
    }

    @Test
    void usersOidcAuthAndDeactivatedUserAndEndpointGuardsWork() {
        IUserRepository userRepo = mock(IUserRepository.class);
        IUsersReadQueries readQueries = mock(IUsersReadQueries.class);
        IPasswordHasher hasher = mock(IPasswordHasher.class);
        IJwtProvider jwtProvider = mock(IJwtProvider.class);
        ICacheService cache = mock(ICacheService.class);
        IDateTimeProvider clock = () -> NOW;
        IUsersUnitOfWork uow = new IUsersUnitOfWork() {
            @Override
            public <T> T inTransaction(Supplier<T> action) {
                return action.get();
            }
        };
        IEventBus bus = mock(IEventBus.class);

        when(readQueries.isOidcAuthMode()).thenReturn(true);
        UsersApplicationFacade facade = new UsersApplicationFacade(
                userRepo, readQueries, hasher, jwtProvider, cache, clock, uow, bus);

        RegisterUserEndpoint registerEndpoint = new RegisterUserEndpoint(facade);
        LoginUserEndpoint loginEndpoint = new LoginUserEndpoint(facade);
        ResponseEntity<Object> regResp = registerEndpoint.register(
                new RegisterUserEndpoint.RegisterPayload("a@b.io", "Password!1", "A", "B"));
        assertEquals(HttpStatus.BAD_REQUEST, regResp.getStatusCode());
        ResponseEntity<Object> loginResp = loginEndpoint.login(
                new LoginUserEndpoint.LoginPayload("a@b.io", "Password!1"));
        assertEquals(HttpStatus.BAD_REQUEST, loginResp.getStatusCode());

        // Deactivated user login
        User deactivated = User.rehydrate(
                UUID.randomUUID(), "off@orbit.io", "Off", "Line", "hashed", "off-id", false, NOW, List.of(Role.CUSTOMER));
        when(userRepo.getByEmail("off@orbit.io")).thenReturn(Optional.of(deactivated));
        when(hasher.verify("Password!1", "hashed")).thenReturn(true);
        assertEquals(UserErrors.DEACTIVATED,
                facade.authenticateLocal(new LoginUserCommand("off@orbit.io", "Password!1")).error());

        // Transparent legacy PBKDF2 -> Argon2id password hash upgrade on login
        User legacyUser = User.rehydrate(
                UUID.randomUUID(), "legacy@orbit.io", "Leg", "Acy", "legacy-hash", "legacy-id", true, NOW, List.of(Role.CUSTOMER));
        when(userRepo.getByEmail("legacy@orbit.io")).thenReturn(Optional.of(legacyUser));
        when(hasher.verify("Password!1", "legacy-hash")).thenReturn(true);
        when(hasher.needsRehash("legacy-hash")).thenReturn(true);
        when(hasher.hash("Password!1")).thenReturn("$argon2id$v=19$m=19456,t=2,p=1$upgraded$hash");
        when(jwtProvider.createToken(legacyUser.id(), "legacy-id", "legacy@orbit.io", List.of("Customer"))).thenReturn("tok");
        when(readQueries.findActivePermissions("legacy-id")).thenReturn(Optional.empty());
        assertTrue(facade.authenticateLocal(new LoginUserCommand("legacy@orbit.io", "Password!1")).isSuccess());
        assertEquals("$argon2id$v=19$m=19456,t=2,p=1$upgraded$hash", legacyUser.passwordHash());

        // Invalid role on register
        assertTrue(facade.register(new RegisterUserCommand("x@orbit.io", "Password!1", "X", "Y", "BogusRole")).isFailure());

        // Missing user in UserRegisteredDomainEvent handler throws OrbitException
        UUID missingUserId = UUID.randomUUID();
        when(readQueries.findUserById(missingUserId)).thenReturn(Optional.empty());
        assertThrows(OrbitException.class, () -> facade.domainEventHandlers().get(0)
                .handleRaw(new UserRegisteredDomainEvent(missingUserId, NOW)));

        // Users profile endpoints null caller -> 401
        GetCurrentUserEndpoint currentUserEndpoint = new GetCurrentUserEndpoint(facade);
        UpdateUserProfileEndpoint updateProfileEndpoint = new UpdateUserProfileEndpoint(facade);
        MockHttpServletRequest req = new MockHttpServletRequest();
        assertEquals(HttpStatus.UNAUTHORIZED, currentUserEndpoint.currentProfile(req).getStatusCode());
        assertEquals(HttpStatus.UNAUTHORIZED,
                updateProfileEndpoint.editProfile(req, new UpdateUserProfileEndpoint.ProfilePayload("A", "B")).getStatusCode());
    }

    @Test
    void integrationEventHandlersThrowOrbitExceptionOnFailureAndSystemGuardsDetectIssues() throws Exception {
        // Inventory handlers failure paths
        IStockRepository stockRepo = mock(IStockRepository.class);
        IStockReservationRepository reservationRepo = mock(IStockReservationRepository.class);
        IInventoryReadQueries invRead = mock(IInventoryReadQueries.class);
        IInventoryUnitOfWork invUow = new IInventoryUnitOfWork() {
            @Override
            public <T> T inTransaction(Supplier<T> action) {
                return action.get();
            }
        };
        InventoryApplicationFacade invFacade = mock(InventoryApplicationFacade.class);
        Result<Void> fail = Result.failure(DomainError.failure("Test.Fail", "Boom"));
        when(invFacade.provisionStockItem(any())).thenReturn(fail);
        when(invFacade.markDiscontinued(any())).thenReturn(fail);
        when(invFacade.reserveOrderStock(any())).thenReturn(fail);
        when(invFacade.releaseOrderStock(any())).thenReturn(fail);
        when(invFacade.commitDispatchedStock(any())).thenReturn(fail);

        assertThrows(OrbitException.class, () -> new ProductPublishedIntegrationEventHandler(invFacade::provisionStockItem)
                .handle(new ProductPublishedIntegrationEvent(UUID.randomUUID(), NOW, UUID.randomUUID(), "SKU", "Name", BigDecimal.TEN, "USD", 5, 2)));
        assertThrows(OrbitException.class, () -> new ProductDiscontinuedIntegrationEventHandler(invFacade::markDiscontinued)
                .handle(new ProductDiscontinuedIntegrationEvent(UUID.randomUUID(), NOW, UUID.randomUUID(), "SKU")));
        assertThrows(OrbitException.class, () -> new OrderPlacedIntegrationEventHandler(invFacade::reserveOrderStock)
                .handle(new OrderPlacedIntegrationEvent(UUID.randomUUID(), NOW, UUID.randomUUID(), "ORB-1", UUID.randomUUID(),
                        "Buyer", "Recipient", "b@orbit.io", "St", "City", "US", "10001",
                        List.of(new OrderLineItemContract(UUID.randomUUID(), "SKU", "Name", 1, BigDecimal.TEN)))));
        assertThrows(OrbitException.class, () -> new OrderCancelledIntegrationEventHandler(invFacade::releaseOrderStock)
                .handle(new OrderCancelledIntegrationEvent(UUID.randomUUID(), NOW, UUID.randomUUID(), "ORB-1", "reason")));
        assertThrows(OrbitException.class, () -> new ShipmentDispatchedIntegrationEventHandler(invFacade::commitDispatchedStock)
                .handle(new ShipmentDispatchedIntegrationEvent(UUID.randomUUID(), NOW, UUID.randomUUID(), "SHP-1", UUID.randomUUID(), "DHL", "TRK")));

        // Orders handlers failure paths
        OrdersApplicationFacade ordFacade = mock(OrdersApplicationFacade.class);
        when(ordFacade.upsertCustomer(any())).thenReturn(fail);
        when(ordFacade.updateCustomerName(any(), anyString(), anyString())).thenReturn(fail);
        when(ordFacade.confirmStock(any())).thenReturn(fail);
        when(ordFacade.rejectStock(any(), anyString())).thenReturn(fail);
        when(ordFacade.markShipped(any(), anyString(), anyString())).thenReturn(fail);
        when(ordFacade.markDelivered(any())).thenReturn(fail);

        assertThrows(OrbitException.class, () -> new UserRegisteredIntegrationEventHandler(ordFacade::upsertCustomer)
                .handle(new io.orbit.modules.users.integrationevents.UserRegisteredIntegrationEvent(
                        UUID.randomUUID(), NOW, UUID.randomUUID(), "a@b.io", "A", "B")));
        assertThrows(OrbitException.class, () -> new UserProfileUpdatedIntegrationEventHandler(
                        cmd -> ordFacade.updateCustomerName(cmd.customerId(), cmd.firstName(), cmd.lastName()))
                .handle(new io.orbit.modules.users.integrationevents.UserProfileUpdatedIntegrationEvent(
                        UUID.randomUUID(), NOW, UUID.randomUUID(), "A", "B")));
        assertThrows(OrbitException.class, () -> new OrderStockReservedIntegrationEventHandler(
                        cmd -> ordFacade.confirmStock(cmd.orderId()))
                .handle(new OrderStockReservedIntegrationEvent(UUID.randomUUID(), NOW, UUID.randomUUID(), UUID.randomUUID(), "ORB-1",
                        "Buyer", "St", "City", "US", "10001",
                        List.of(new ReservedOrderLineContract(UUID.randomUUID(), "SKU", "Name", 1)))));
        assertThrows(OrbitException.class, () -> new OrderStockRejectedIntegrationEventHandler(
                        cmd -> ordFacade.rejectStock(cmd.orderId(), cmd.reason()))
                .handle(new OrderStockRejectedIntegrationEvent(UUID.randomUUID(), NOW, UUID.randomUUID(), "ORB-1", "short")));
        assertThrows(OrbitException.class, () -> new io.orbit.modules.orders.application.orders.markordershipped.ShipmentDispatchedIntegrationEventHandler(
                        cmd -> ordFacade.markShipped(cmd.orderId(), cmd.carrier(), cmd.trackingCode()))
                .handle(new ShipmentDispatchedIntegrationEvent(UUID.randomUUID(), NOW, UUID.randomUUID(), "SHP-1", UUID.randomUUID(), "DHL", "TRK")));
        assertThrows(OrbitException.class, () -> new ShipmentDeliveredIntegrationEventHandler(
                        cmd -> ordFacade.markDelivered(cmd.orderId()))
                .handle(new ShipmentDeliveredIntegrationEvent(UUID.randomUUID(), NOW, UUID.randomUUID(), "SHP-1", UUID.randomUUID(), NOW)));

        // Shipments handlers failure paths
        ShipmentsApplicationFacade shpFacade = mock(ShipmentsApplicationFacade.class);
        when(shpFacade.createShipmentForOrder(any())).thenReturn(Result.failure(DomainError.failure("Test.Fail", "Boom")));
        when(shpFacade.cancelByOrder(any())).thenReturn(fail);
        assertThrows(OrbitException.class, () -> new io.orbit.modules.shipments.application.shipments.createshipmentfororder.OrderStockReservedIntegrationEventHandler(
                        shpFacade::createShipmentForOrder)
                .handle(new OrderStockReservedIntegrationEvent(UUID.randomUUID(), NOW, UUID.randomUUID(), UUID.randomUUID(), "ORB-1",
                        "Buyer", "St", "City", "US", "10001",
                        List.of(new ReservedOrderLineContract(UUID.randomUUID(), "SKU", "Name", 1)))));
        assertThrows(OrbitException.class, () -> new io.orbit.modules.shipments.application.shipments.cancelshipmentbyorder.OrderCancelledIntegrationEventHandler(
                        cmd -> shpFacade.cancelByOrder(cmd.orderId()))
                .handle(new OrderCancelledIntegrationEvent(UUID.randomUUID(), NOW, UUID.randomUUID(), "ORB-1", "reason")));

        // Verify unused helper references compile cleanly
        assertNotNull(new InventoryApplicationFacade(stockRepo, reservationRepo, mock(IPurchaseOrderRepository.class),
                invRead, () -> NOW, invUow));
        assertEquals(4, DemoPersonasCatalog.ALL.size());

        // WorkspaceBootstrap public schema leak detection
        JdbcTemplate mockJdbc = mock(JdbcTemplate.class);
        when(mockJdbc.queryForList(anyString(), eq(String.class))).thenReturn(List.of("leaked_table"));
        assertThrows(IllegalStateException.class, () -> WorkspaceBootstrap.verifyZeroPublicSchemaTables(mockJdbc));

        // SystemHttpRouter readiness unhealthy & exception branches
        JdbcTemplate unhealthyJdbc = mock(JdbcTemplate.class);
        when(unhealthyJdbc.queryForObject(anyString(), eq(Boolean.class), eq("users"))).thenReturn(Boolean.FALSE);
        when(unhealthyJdbc.queryForObject(anyString(), eq(Boolean.class), eq("catalog")))
                .thenThrow(new RuntimeException("DB down"));
        when(unhealthyJdbc.queryForObject(anyString(), eq(Boolean.class), eq("inventory"))).thenReturn(Boolean.TRUE);
        when(unhealthyJdbc.queryForObject(anyString(), eq(Boolean.class), eq("orders"))).thenReturn(Boolean.TRUE);
        when(unhealthyJdbc.queryForObject(anyString(), eq(Boolean.class), eq("shipments"))).thenReturn(Boolean.TRUE);

        SystemHttpRouter router = new SystemHttpRouter();
        RouterFunction<ServerResponse> fn = router.systemEndpoints(
                new OrbitEnvironmentConfig(Map.of("ASPNETCORE_ENVIRONMENT", "Development")),
                unhealthyJdbc,
                List.of(),
                mock(IEventBusDiagnostics.class),
                mock(IRequestAuthenticator.class));
        ServerRequest readyReq = ServerRequest.create(new MockHttpServletRequest("GET", "/ready"), List.of());
        ServerResponse readyRes = fn.route(readyReq).orElseThrow().handle(readyReq);
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, readyRes.statusCode());
    }
}
