package io.modularmonolith.common.application;

import java.time.Duration;
import java.util.UUID;

public interface IEventBusDiagnostics {
    EventBusDiagnosticsSnapshot getSnapshot();

    boolean replayDeadLetter(UUID deadLetterId);

    boolean waitForIdle(Duration timeout);
}
