package io.orbit.api;

import io.orbit.common.domain.Result;
import io.orbit.common.eventbus.ChannelEventBus;
import io.orbit.common.infrastructure.ModuleOutboxWorker;
import io.orbit.common.infrastructure.ModuleSchemaMigration;
import io.orbit.common.infrastructure.OrbitEnvironmentConfig;
import io.orbit.common.infrastructure.OutboxActivityTracker;
import io.orbit.modules.catalog.application.CatalogApplicationFacade;
import io.orbit.modules.catalog.application.categories.createcategory.CreateCategoryCommand;
import io.orbit.modules.catalog.application.categories.getcategories.CategoryResponse;
import io.orbit.modules.catalog.application.products.createproduct.CreateProductCommand;
import io.orbit.modules.users.application.UsersApplicationFacade;
import io.orbit.modules.users.application.authentication.registeruser.RegisterUserCommand;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

@Component
public final class WorkspaceBootstrap implements SmartInitializingSingleton {
    private static final Logger LOG = LoggerFactory.getLogger(WorkspaceBootstrap.class);
    private static final List<String> MIGRATION_ORDER =
            List.of("users", "catalog", "inventory", "orders", "shipments");

    private final OrbitEnvironmentConfig config;
    private final JdbcTemplate jdbcTemplate;
    private final List<ModuleSchemaMigration> migrations;
    private final ChannelEventBus eventBus;
    private final List<ModuleOutboxWorker> outboxWorkers;
    private final OutboxActivityTracker outboxTracker;
    private final UsersApplicationFacade usersFacade;
    private final CatalogApplicationFacade catalogFacade;

    public WorkspaceBootstrap(
            OrbitEnvironmentConfig config,
            JdbcTemplate jdbcTemplate,
            List<ModuleSchemaMigration> migrations,
            ChannelEventBus eventBus,
            List<ModuleOutboxWorker> outboxWorkers,
            OutboxActivityTracker outboxTracker,
            UsersApplicationFacade usersFacade,
            CatalogApplicationFacade catalogFacade) {
        this.config = config;
        this.jdbcTemplate = jdbcTemplate;
        this.migrations = migrations;
        this.eventBus = eventBus;
        this.outboxWorkers = outboxWorkers;
        this.outboxTracker = outboxTracker;
        this.usersFacade = usersFacade;
        this.catalogFacade = catalogFacade;
    }

    @Override
    public void afterSingletonsInstantiated() {
        if (config.applyMigrationsOnStartup()) {
            applyModuleMigrations();
            verifyZeroPublicSchemaTables(jdbcTemplate);
        }

        eventBus.start();
        for (ModuleOutboxWorker worker : outboxWorkers) {
            worker.start();
        }

        if (config.seedDemoData()) {
            seedDemoWorkspace();
            awaitInitialOutboxDrain();
        }
    }

    private void applyModuleMigrations() {
        Map<String, ModuleSchemaMigration> bySchema = migrations.stream()
                .collect(Collectors.toMap(ModuleSchemaMigration::schemaName, Function.identity()));
        for (String schema : MIGRATION_ORDER) {
            ModuleSchemaMigration m = bySchema.get(schema);
            if (m != null) {
                LOG.info("Applying migrations for {} (schema '{}')...", m.moduleName(), m.schemaName());
                m.migrate();
            }
        }
    }

    public static void verifyZeroPublicSchemaTables(JdbcTemplate jdbc) {
        List<String> leaked = jdbc.queryForList(
                "SELECT table_name FROM information_schema.tables "
                        + "WHERE table_schema = 'public' AND table_type = 'BASE TABLE' ORDER BY table_name",
                String.class);
        if (!leaked.isEmpty()) {
            throw new IllegalStateException(
                    "Schema isolation violation: tables found in 'public' schema: " + String.join(", ", leaked));
        }
        LOG.info("Verified strict schema-per-module isolation: 0 tables in 'public' schema.");
    }

    private void seedDemoWorkspace() {
        for (DemoPersonasCatalog.DemoPersona p : DemoPersonasCatalog.ALL) {
            usersFacade.register(new RegisterUserCommand(
                    p.email(), p.password(), p.firstName(), p.lastName(), p.role()));
        }

        Result<List<CategoryResponse>> existing = catalogFacade.getCategories();
        if (existing.isSuccess() && !existing.value().isEmpty()) {
            return;
        }

        LOG.info("Seeding initial Orbit B2B catalog and warehouse stock...");
        Result<UUID> computeCat = catalogFacade.createCategory(new CreateCategoryCommand(
                "compute-nodes",
                "Compute & Rack Nodes",
                "High-density rack servers and AI inference blade units."));
        Result<UUID> networkCat = catalogFacade.createCategory(new CreateCategoryCommand(
                "optical-networking",
                "Optical Networking",
                "Top-of-rack switches, transceivers, and low-latency interconnects."));
        Result<UUID> edgeCat = catalogFacade.createCategory(new CreateCategoryCommand(
                "industrial-edge",
                "Industrial Edge Gateways",
                "Ruggedized telemetry gateways and DIN-rail sensor controllers."));

        if (computeCat.isSuccess()) {
            catalogFacade.createProduct(new CreateProductCommand(
                    computeCat.value(), "SRV-BLADE-X2", "Orbit Blade Server X2 (64-Core)",
                    "Dual-socket 2U rackmount compute node with redundant NVMe bays.",
                    new BigDecimal("4250.00"), "USD", 14800, 18, 5, true));
            catalogFacade.createProduct(new CreateProductCommand(
                    computeCat.value(), "GPU-MOD-H200", "Tensor Accelerator Module 141GB",
                    "High-bandwidth PCIe Gen5 inference accelerator card — scarce allocation.",
                    new BigDecimal("8900.00"), "USD", 3200, 2, 3, true));
        }
        if (networkCat.isSuccess()) {
            catalogFacade.createProduct(new CreateProductCommand(
                    networkCat.value(), "SW-TOR-400G", "32-Port 400GbE Top-of-Rack Switch",
                    "Non-blocking L2/L3 spine-leaf optical switch with redundant PSUs.",
                    new BigDecimal("6100.00"), "USD", 9400, 12, 4, true));
            catalogFacade.createProduct(new CreateProductCommand(
                    networkCat.value(), "OPT-QSFP-DD", "400G QSFP-DD Optical Transceiver",
                    "Single-mode 2km optical transceiver module for data center fabrics.",
                    new BigDecimal("390.00"), "USD", 180, 60, 15, true));
        }
        if (edgeCat.isSuccess()) {
            catalogFacade.createProduct(new CreateProductCommand(
                    edgeCat.value(), "EDG-GW-PRO", "Rugged Industrial Telemetry Gateway",
                    "IP67 fanless edge controller with dual LTE/5G uplink and Modbus/OPC-UA.",
                    new BigDecimal("1150.00"), "USD", 2100, 24, 6, true));
            catalogFacade.createProduct(new CreateProductCommand(
                    edgeCat.value(), "EDG-NPU-MINI", "Compact Vision Edge Unit (Draft)",
                    "Next-generation DIN-rail optical inspection unit awaiting final QA sign-off.",
                    new BigDecimal("780.00"), "USD", 950, 15, 5, false));
        }
    }

    private void awaitInitialOutboxDrain() {
        long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        String sql = "SELECT "
                + "(SELECT COUNT(*) FROM users.outbox_messages WHERE processed_on_utc IS NULL) + "
                + "(SELECT COUNT(*) FROM catalog.outbox_messages WHERE processed_on_utc IS NULL)";
        while (System.nanoTime() < deadline) {
            Long pending = jdbcTemplate.queryForObject(sql, Long.class);
            if (pending != null && pending == 0L
                    && !outboxTracker.isBusy()
                    && eventBus.waitForIdle(Duration.ofMillis(100))) {
                return;
            }
            try {
                Thread.sleep(25);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }
}
