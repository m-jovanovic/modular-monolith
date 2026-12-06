package io.modularmonolith.common.eventbus;

import io.modularmonolith.common.application.IIntegrationEvent;
import io.modularmonolith.common.application.IIntegrationEventHandler;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

public final class TopicSubscriptionRegistry {
    private record RegistrationDescriptor(
            Class<? extends IIntegrationEvent> eventType,
            String topicName,
            String subscriptionName,
            String handlerTypeName,
            IIntegrationEventHandler<?> handler) {
    }

    private final Object lock = new Object();
    private final List<RegistrationDescriptor> descriptors = new ArrayList<>();
    private volatile Map<String, List<SubscriptionChannel>> routesByTopic;
    private volatile List<SubscriptionChannel> allChannels = List.of();

    public <E extends IIntegrationEvent> void subscribe(
            Class<E> eventType,
            String subscriptionName,
            String handlerTypeName,
            IIntegrationEventHandler<E> handler) {
        Objects.requireNonNull(eventType, "eventType");
        Objects.requireNonNull(handler, "handler");
        if (subscriptionName == null || subscriptionName.isBlank()) {
            throw new IllegalArgumentException("subscriptionName must not be blank.");
        }

        synchronized (lock) {
            if (routesByTopic != null) {
                throw new IllegalStateException(
                        "Cannot register subscription '" + subscriptionName + "' after EventBus routing table has been frozen.");
            }
            boolean duplicate = descriptors.stream().anyMatch(d ->
                    d.eventType().equals(eventType) && d.subscriptionName().equalsIgnoreCase(subscriptionName));
            if (duplicate) {
                return;
            }
            String topicName = buildTopicName(eventType);
            descriptors.add(new RegistrationDescriptor(
                    eventType,
                    topicName,
                    subscriptionName,
                    handlerTypeName != null ? handlerTypeName : handler.getClass().getSimpleName(),
                    handler));
        }
    }

    public List<SubscriptionChannel> ensureFrozen(int channelCapacity) {
        if (routesByTopic != null) {
            return allChannels;
        }
        synchronized (lock) {
            if (routesByTopic != null) {
                return allChannels;
            }
            List<SubscriptionChannel> built = new ArrayList<>(descriptors.size());
            Map<String, List<SubscriptionChannel>> grouped = new HashMap<>();

            for (RegistrationDescriptor d : descriptors) {
                SubscriptionChannel channel = new SubscriptionChannel(
                        d.eventType(),
                        d.topicName(),
                        d.subscriptionName(),
                        d.handlerTypeName(),
                        d.handler(),
                        channelCapacity);
                built.add(channel);
                grouped.computeIfAbsent(d.topicName(), k -> new ArrayList<>()).add(channel);
            }

            Map<String, List<SubscriptionChannel>> frozenMap = new HashMap<>();
            for (Map.Entry<String, List<SubscriptionChannel>> entry : grouped.entrySet()) {
                frozenMap.put(entry.getKey(), List.copyOf(entry.getValue()));
            }

            allChannels = List.copyOf(built);
            routesByTopic = Collections.unmodifiableMap(frozenMap);
            return allChannels;
        }
    }

    public List<SubscriptionChannel> getSubscriptionsForTopic(String topicName, int channelCapacity) {
        ensureFrozen(channelCapacity);
        return routesByTopic.getOrDefault(topicName, List.of());
    }

    public static String buildTopicName(Class<?> eventType) {
        return buildTopicName(eventType.getSimpleName());
    }

    public static String buildTopicName(String rawName) {
        String suffix = "IntegrationEvent";
        String baseName = rawName;
        if (baseName.endsWith(suffix) && baseName.length() > suffix.length()) {
            baseName = baseName.substring(0, baseName.length() - suffix.length());
        }
        StringBuilder sb = new StringBuilder(baseName.length() + 8);
        for (int i = 0; i < baseName.length(); i++) {
            char ch = baseName.charAt(i);
            if (i > 0 && Character.isUpperCase(ch)) {
                sb.append('-');
            }
            sb.append(Character.toLowerCase(ch));
        }
        return sb.toString();
    }
}
