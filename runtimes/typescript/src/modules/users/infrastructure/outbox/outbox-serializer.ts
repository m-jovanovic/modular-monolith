import { OutboxSerializerRegistry } from "../../../../common/infrastructure/index.js";

export function createUsersOutboxSerializer(): OutboxSerializerRegistry {
  const serializer = new OutboxSerializerRegistry();
  serializer.register("Users.UserRegisteredDomainEvent", (raw) => ({
    id: String(raw["id"]),
    eventType: "Users.UserRegisteredDomainEvent",
    occurredOnUtc: new Date(String(raw["occurredOnUtc"])),
    userId: String(raw["userId"]),
  }));
  serializer.register("Users.UserProfileUpdatedDomainEvent", (raw) => ({
    id: String(raw["id"]),
    eventType: "Users.UserProfileUpdatedDomainEvent",
    occurredOnUtc: new Date(String(raw["occurredOnUtc"])),
    userId: String(raw["userId"]),
    firstName: String(raw["firstName"]),
    lastName: String(raw["lastName"]),
  }));
  return serializer;
}
