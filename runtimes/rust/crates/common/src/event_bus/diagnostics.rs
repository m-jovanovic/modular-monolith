use std::sync::atomic::Ordering;
use std::sync::Arc;
use std::time::{Duration, Instant};

use futures_util::future::{join, join_all};
use serde::Serialize;
use uuid::Uuid;

use super::{DeadLetterItem, EventBus, SubscriptionDispatcher, Subscriptions};
use crate::domain::AppResult;

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct SubscriptionTelemetry {
    pub topic_name: String,
    pub event_type_name: String,
    pub subscription_name: String,
    pub handler_type_name: String,
    pub pending_messages: usize,
    pub delivered_count: u64,
    pub retried_count: u64,
    pub dead_lettered_count: u64,
    /// Depth of the broker dead-letter queue; zero in memory.
    pub dead_letter_queue_messages: usize,
}

/// How long a snapshot waits for the broker. The web console reads the snapshot before it shows
/// anything, so a broker that hangs must not hold it up.
const QUEUE_DEPTH_TIMEOUT: Duration = Duration::from_secs(2);

/// Counters only: dead-letter details (with their error text) are served separately to `system:read`.
#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct EventBusSnapshot {
    pub transport: &'static str,
    pub total_published: u64,
    pub total_delivered: u64,
    pub total_retried: u64,
    pub total_dead_lettered: u64,
    pub active_in_flight: usize,
    pub subscriptions: Vec<SubscriptionTelemetry>,
}

/// Read side of the bus for the system endpoints and tests: counters, dead letters, replay, redrive, idle wait.
pub struct EventBusDiagnostics {
    bus: Arc<dyn EventBus>,
    subscriptions: Arc<Subscriptions>,
    dispatcher: Arc<SubscriptionDispatcher>,
}

impl EventBusDiagnostics {
    pub fn new(
        bus: Arc<dyn EventBus>,
        subscriptions: Arc<Subscriptions>,
        dispatcher: Arc<SubscriptionDispatcher>,
    ) -> Self {
        Self {
            bus,
            subscriptions,
            dispatcher,
        }
    }

    pub fn transport_name(&self) -> &'static str {
        self.bus.transport_name()
    }

    pub async fn snapshot(&self) -> EventBusSnapshot {
        let all = self.subscriptions.all();
        // All at the same time, because each answer is a round trip to the broker. Without an answer in
        // time a depth is zero, as it is while the broker is unreachable.
        let depths = join_all(all.iter().map(|sub| async {
            let depths = join(
                self.bus.pending_count(&sub.name),
                self.bus.dead_letter_count(&sub.name),
            );
            tokio::time::timeout(QUEUE_DEPTH_TIMEOUT, depths)
                .await
                .unwrap_or_default()
        }))
        .await;
        let mut subscriptions = Vec::new();
        for (sub, (pending, dead_letters)) in all.iter().zip(depths) {
            subscriptions.push(SubscriptionTelemetry {
                topic_name: sub.topic_name.clone(),
                event_type_name: sub.event_type_name.clone(),
                subscription_name: sub.name.clone(),
                handler_type_name: sub.handler_type_name.clone(),
                pending_messages: pending,
                delivered_count: sub.delivered.load(Ordering::SeqCst),
                retried_count: sub.retried.load(Ordering::SeqCst),
                dead_lettered_count: sub.dead_lettered.load(Ordering::SeqCst),
                dead_letter_queue_messages: dead_letters,
            });
        }
        subscriptions.sort_by(|a, b| {
            a.topic_name
                .cmp(&b.topic_name)
                .then_with(|| a.subscription_name.cmp(&b.subscription_name))
        });
        EventBusSnapshot {
            transport: self.transport_name(),
            total_published: self.dispatcher.total_published(),
            total_delivered: subscriptions.iter().map(|s| s.delivered_count).sum(),
            total_retried: subscriptions.iter().map(|s| s.retried_count).sum(),
            total_dead_lettered: subscriptions.iter().map(|s| s.dead_lettered_count).sum(),
            active_in_flight: self.dispatcher.in_flight(),
            subscriptions,
        }
    }

    pub fn dead_letters(&self) -> Vec<DeadLetterItem> {
        self.dispatcher.dead_letters()
    }

    /// Runs a dead-lettered delivery's handler again in this process. `None` for an unknown id;
    /// otherwise the handler's outcome, with its error when it used up its attempts again.
    pub async fn replay_dead_letter(&self, dead_letter_id: Uuid) -> Option<Result<(), String>> {
        self.dispatcher
            .replay(dead_letter_id, self.transport_name())
            .await
    }

    /// Moves a subscription's broker dead letters back to its queue and returns how many it moved.
    /// `None` for an unknown subscription.
    pub async fn redrive(&self, subscription_name: &str) -> Option<AppResult<usize>> {
        let subscriptions = self.subscriptions.all();
        let sub = subscriptions.iter().find(|s| s.name == subscription_name)?;
        Some(self.bus.redrive(&sub.name).await)
    }

    /// True once nothing is queued or running for a short settle window.
    pub async fn wait_for_idle(&self, timeout: Duration) -> bool {
        let deadline = Instant::now() + timeout;
        while Instant::now() < deadline {
            if self.is_idle().await {
                tokio::time::sleep(Duration::from_millis(20)).await;
                if self.is_idle().await {
                    return true;
                }
            }
            tokio::time::sleep(Duration::from_millis(15)).await;
        }
        false
    }

    async fn is_idle(&self) -> bool {
        if self.dispatcher.in_flight() > 0 {
            return false;
        }
        for sub in self.subscriptions.all() {
            if self.bus.pending_count(&sub.name).await > 0 {
                return false;
            }
        }
        true
    }
}
