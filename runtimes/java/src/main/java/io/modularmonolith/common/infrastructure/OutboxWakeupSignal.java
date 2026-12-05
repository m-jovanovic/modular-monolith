package io.modularmonolith.common.infrastructure;

import java.time.Duration;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

public final class OutboxWakeupSignal {
    private final LinkedBlockingQueue<Boolean> channel = new LinkedBlockingQueue<>(1);

    public void pulse() {
        channel.offer(Boolean.TRUE);
    }

    public void waitForSignalOrTimeout(Duration fallbackInterval) throws InterruptedException {
        channel.poll(fallbackInterval.toMillis(), TimeUnit.MILLISECONDS);
    }
}
