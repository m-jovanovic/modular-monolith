package io.modularmonolith.modules.orders.domain.customers;

import java.time.Instant;
import java.util.Locale;
import java.util.UUID;

public record Customer(UUID id, String email, String firstName, String lastName, Instant createdAtUtc) {

    public static Customer create(UUID id, String email, String firstName, String lastName, Instant createdAtUtc) {
        return new Customer(
                id,
                email.trim().toLowerCase(Locale.ROOT),
                firstName != null ? firstName.trim() : "",
                lastName != null ? lastName.trim() : "",
                createdAtUtc);
    }

    public String fullName() {
        return (firstName + " " + lastName).trim();
    }
}
