package io.orbit.api;

import io.orbit.common.application.IRequestAuthenticator;
import io.orbit.common.infrastructure.CommonInfrastructureConfiguration;
import io.orbit.common.infrastructure.OrbitEnvironmentConfig;
import io.orbit.common.presentation.AuthAndTraceInterceptor;
import io.orbit.modules.catalog.infrastructure.CatalogModuleConfiguration;
import io.orbit.modules.inventory.infrastructure.InventoryModuleConfiguration;
import io.orbit.modules.orders.infrastructure.OrdersModuleConfiguration;
import io.orbit.modules.shipments.infrastructure.ShipmentsModuleConfiguration;
import io.orbit.modules.users.infrastructure.UsersModuleConfiguration;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.web.servlet.config.annotation.CorsRegistry;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

@SpringBootApplication(scanBasePackages = {
    "io.orbit.api",
    "io.orbit.common.presentation",
    "io.orbit.modules.users.presentation",
    "io.orbit.modules.catalog.presentation",
    "io.orbit.modules.inventory.presentation",
    "io.orbit.modules.orders.presentation",
    "io.orbit.modules.shipments.presentation"
})
@Import({
    CommonInfrastructureConfiguration.class,
    UsersModuleConfiguration.class,
    CatalogModuleConfiguration.class,
    InventoryModuleConfiguration.class,
    OrdersModuleConfiguration.class,
    ShipmentsModuleConfiguration.class
})
public class OrbitApplication {

    public static void main(String[] args) {
        SpringApplication.run(OrbitApplication.class, args);
    }

    @Bean
    public WebMvcConfigurer orbitWebMvcConfigurer(
            OrbitEnvironmentConfig config,
            IRequestAuthenticator authenticator) {
        return new WebMvcConfigurer() {
            @Override
            public void addInterceptors(InterceptorRegistry registry) {
                registry.addInterceptor(new AuthAndTraceInterceptor(authenticator));
            }

            @Override
            public void addCorsMappings(CorsRegistry registry) {
                registry.addMapping("/**")
                        .allowedOrigins(config.corsAllowedOrigins().toArray(String[]::new))
                        .allowedMethods("GET", "POST", "PUT", "DELETE", "OPTIONS")
                        .allowedHeaders("*");
            }
        };
    }
}
