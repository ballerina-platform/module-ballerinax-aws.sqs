// Copyright (c) 2026 WSO2 LLC. (http://www.wso2.com).
//
// WSO2 LLC. licenses this file to you under the Apache License,
// Version 2.0 (the "License"); you may not use this file except
// in compliance with the License.
// You may obtain a copy of the License at
//
// http://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing,
// software distributed under the License is distributed on an
// "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
// KIND, either express or implied.  See the License for the
// specific language governing permissions and limitations
// under the License.

package io.ballerina.lib.aws.sqs.observability;

import io.ballerina.runtime.api.Environment;
import io.ballerina.runtime.api.utils.StringUtils;
import io.ballerina.runtime.api.utils.TypeUtils;
import io.ballerina.runtime.api.values.BError;
import io.ballerina.runtime.api.values.BMap;
import io.ballerina.runtime.api.values.BObject;
import io.ballerina.runtime.api.values.BString;
import io.ballerina.runtime.observability.ObserveUtils;
import io.ballerina.runtime.observability.ObserverContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import software.amazon.awssdk.core.exception.ApiCallAttemptTimeoutException;
import software.amazon.awssdk.core.exception.ApiCallTimeoutException;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.sqs.endpoints.SqsEndpointParams;
import software.amazon.awssdk.services.sqs.endpoints.SqsEndpointProvider;
import software.amazon.awssdk.services.sqs.model.Message;
import software.amazon.awssdk.services.sqs.model.MessageNotInflightException;
import software.amazon.awssdk.services.sqs.model.ReceiptHandleIsInvalidException;
import software.amazon.awssdk.services.sqs.model.SqsException;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static io.ballerina.lib.aws.sqs.observability.SqsObservabilityConstants.NONE;

/**
 * Records the {@code event_*} metrics of one Amazon SQS client or listener, and keeps the messages it handed out
 * until they are settled, so that a settlement can be counted once and linked back to its message.
 *
 * @since 5.1.0
 */
public final class SqsEventObserver {

    private static final Logger log = LoggerFactory.getLogger(SqsEventObserver.class);

    private static final String NATIVE_DATA_KEY = "SqsEventObserver";
    private static final BString CONNECTION_REGION = StringUtils.fromString("region");
    private static final BString CONNECTION_ENDPOINT = StringUtils.fromString("endpoint");
    private static final BString ENDPOINT_CUSTOM = StringUtils.fromString("customEndpoint");
    private static final BString ENDPOINT_FIPS = StringUtils.fromString("fips");
    private static final BString ENDPOINT_DUALSTACK = StringUtils.fromString("dualstack");
    // The longest visibility timeout SQS allows. A message received with no visibility timeout in the request has
    // the queue's own timeout, which the connector does not know; it is kept this long for linking only.
    private static final Duration MAX_VISIBILITY = Duration.ofHours(12);
    private static final SqsEventObserver DISABLED = new SqsEventObserver(false, SqsObservabilityConstants.TYPE_CLIENT,
            NONE, NONE);
    // Expires lapsed visibility timeouts; each observer keeps at most one sweep pending here
    private static final ScheduledThreadPoolExecutor VISIBILITY_EXPIRY = new ScheduledThreadPoolExecutor(1, task -> {
        Thread thread = new Thread(task, "aws-sqs-visibility-expiry");
        thread.setDaemon(true);
        return thread;
    });

    static {
        VISIBILITY_EXPIRY.setRemoveOnCancelPolicy(true);
    }

    private enum LinkState { NEW, UP, DOWN, CLOSED }

    /**
     * A message handed out to the application and not settled yet.
     *
     * @param destination    the queue name
     * @param messageId      the SQS message id
     * @param publishContext the trace context of the span that sent the message, empty when it carried none
     * @param handOutContext the trace context of the receive span that handed the message out, empty when unknown
     * @param deadline       when the visibility timeout lapses and SQS delivers the message again
     * @param inflight       whether the deadline is known, so the message counts in {@code event_inprogress}
     * @param extendedAt     when a changeMessageVisibility set the deadline, or {@code null} if a receive set it
     */
    record Delivery(String destination, String messageId, Map<String, String> publishContext,
                    Map<String, String> handOutContext, Instant deadline, boolean inflight, Instant extendedAt) {

        Delivery(String destination, String messageId, Map<String, String> publishContext,
                 Map<String, String> handOutContext, Instant deadline, boolean inflight) {
            this(destination, messageId, publishContext, handOutContext, deadline, inflight, null);
        }

        Delivery withDeadline(Instant newDeadline, Instant setAt) {
            return new Delivery(destination, messageId, publishContext, handOutContext, newDeadline, true, setAt);
        }

        // Whether a visibility change recorded after the given receive set this deadline, which then stands
        boolean extendedAfter(Instant receivedAt) {
            return extendedAt != null && receivedAt != null && extendedAt.isAfter(receivedAt);
        }
    }

    private final boolean enabled;
    private final String type;
    private final String serverAddress;
    private final String serverPort;

    private LinkState linkState = LinkState.NEW;

    // Receipt handle to delivery, for each message handed out and not settled yet
    private final Map<String, Delivery> unsettled = new ConcurrentHashMap<>();
    // Receipt handles whose fate is already counted (settled, lapsed or released on close) and when, oldest first, so
    // a repeated or late settlement of one of them is not counted again. A record is kept for COUNTED_RETENTION
    // whatever other receipts do: beyond COUNTED_LIMIT records it moves to countedOverflow for the rest of that time.
    // Guarded by trackingLock.
    private final LinkedHashMap<String, Instant> counted = new LinkedHashMap<>();
    // Counted receipt handles pushed out of `counted` by its limit before their retention ended; null until then.
    // Guarded by trackingLock.
    private SqsReceiptFilter countedOverflow;
    // Receipt handles with a settlement or visibility change in progress: neither close() nor the expiry sweep
    // decides their fate while SQS is still answering. Guarded by trackingLock.
    private final Map<String, Integer> inProgress = new HashMap<>();
    // Receipt handle to queue of messages received but not tracked because of the tracking limit, so that their lock
    // loss is counted like a tracked message's, while a receipt handle that was never ours is not. Bounded; guarded
    // by trackingLock.
    private final LinkedHashMap<String, String> overflowed = new LinkedHashMap<>(16, 0.75f, false) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, String> eldest) {
            return size() > SqsObservabilityConstants.COUNTED_LIMIT;
        }
    };
    private final Object trackingLock = new Object();
    // Guarded by trackingLock, so a message received while the client closes is either drained or not tracked
    private boolean closed = false;
    // Guarded by trackingLock: whether the tracking limit has been logged
    private boolean trackingLimitReported = false;
    private final AtomicLong settledCount = new AtomicLong();
    // The pending expiry sweep and when it runs, guarded by trackingLock
    private ScheduledFuture<?> sweep;
    private Instant sweepAt;
    private final Clock clock;

    SqsEventObserver(boolean enabled, String type, String serverAddress, String serverPort) {
        this(enabled, type, serverAddress, serverPort, Clock.systemUTC());
    }

    SqsEventObserver(boolean enabled, String type, String serverAddress, String serverPort, Clock clock) {
        this.enabled = enabled;
        this.type = type;
        this.serverAddress = serverAddress == null ? NONE : serverAddress;
        this.serverPort = serverPort == null ? NONE : serverPort;
        this.clock = clock;
    }

    /**
     * Creates the observer of a client or a listener and attaches it to the Ballerina object.
     *
     * @param type           {@code client} or {@code listener}
     * @param region         the configured AWS region
     * @param endpointConfig the {@code aws:EndpointConfig} of the connection, or {@code null}
     */
    public static void attach(BObject object, String type, Region region, BMap<BString, Object> endpointConfig) {
        try {
            // Tracing alone needs the delivery store too: client settlements link to their messages through it
            if (object == null || !ObserveUtils.isObservabilityEnabled()) {
                return;
            }
            String[] server = resolveServer(region == null ? null : region.id(), stringOf(endpointConfig,
                    ENDPOINT_CUSTOM), booleanOf(endpointConfig, ENDPOINT_FIPS),
                    booleanOf(endpointConfig, ENDPOINT_DUALSTACK));
            SqsEventObserver observer = new SqsEventObserver(true, type, server[0], server[1]);
            observer.registerLink();
            object.addNativeData(NATIVE_DATA_KEY, observer);
        } catch (Throwable t) {
            log.debug("Failed to attach the Amazon SQS observer", t);
        }
    }

    /**
     * Creates the observer of a client or a listener from its {@code sqs:ConnectionConfig} and attaches it to the
     * Ballerina object.
     */
    public static void attach(BObject object, String type, BMap<BString, Object> connectionConfig) {
        try {
            if (connectionConfig == null || !ObserveUtils.isObservabilityEnabled()) {
                return;
            }
            Object region = connectionConfig.get(CONNECTION_REGION);
            Object endpoint = connectionConfig.get(CONNECTION_ENDPOINT);
            @SuppressWarnings("unchecked")
            BMap<BString, Object> endpointConfig = endpoint instanceof BMap<?, ?> map
                    ? (BMap<BString, Object>) map : null;
            attach(object, type, region instanceof BString bString ? Region.of(bString.getValue()) : null,
                    endpointConfig);
        } catch (Throwable t) {
            log.debug("Failed to attach the Amazon SQS observer", t);
        }
    }

    /**
     * Returns the observer attached to a Ballerina object, or one that records nothing.
     */
    public static SqsEventObserver of(BObject object) {
        Object observer = object == null ? null : object.getNativeData(NATIVE_DATA_KEY);
        return observer instanceof SqsEventObserver sqsEventObserver ? sqsEventObserver : DISABLED;
    }

    /**
     * Attaches this observer to another Ballerina object, such as the Caller of a listener handler.
     */
    public void shareWith(BObject object) {
        if (enabled && object != null) {
            object.addNativeData(NATIVE_DATA_KEY, this);
        }
    }

    /**
     * Whether this observer records anything, so that call sites can skip work only it needs.
     */
    public boolean isEnabled() {
        return enabled;
    }

    String getType() {
        return type;
    }

    String getServerAddress() {
        return serverAddress;
    }

    String getServerPort() {
        return serverPort;
    }

    private boolean isListener() {
        return SqsObservabilityConstants.TYPE_LISTENER.equals(type);
    }

    private String handlerName() {
        return isListener() ? SqsObservabilityConstants.HANDLER_ON_MESSAGE : NONE;
    }

    /**
     * Records the outcome of sending {@code count} messages to a queue.
     */
    public void published(String destination, int count, boolean success, long bytes) {
        if (!enabled) {
            return;
        }
        try {
            SqsMetricsUtil.reportEventStage(eventContext(destination, SqsObservabilityConstants.STAGE_PUBLISHED),
                    SqsObservabilityConstants.STAGE_PUBLISHED,
                    success ? SqsObservabilityConstants.OUTCOME_SUCCESS : SqsObservabilityConstants.OUTCOME_FAILURE,
                    NONE, NONE, count);
            if (success) {
                SqsMetricsUtil.reportBytesTransferred(destinationContext(destination),
                        SqsObservabilityConstants.DIRECTION_OUTBOUND, bytes);
            }
        } catch (Throwable t) {
            log.debug("Failed to record an Amazon SQS publish", t);
        }
    }

    /**
     * Returns the time on this observer's clock. Call it as soon as a receive returns, and pass it to
     * {@link #received}, so that the visibility timeout is counted from when SQS handed the message out.
     */
    public Instant now() {
        return clock.instant();
    }

    /**
     * Records one message arriving, received now.
     */
    public void received(String destination, Message message, Integer visibilitySeconds,
                         Map<String, String> handOutContext) {
        received(destination, message, visibilitySeconds, handOutContext, null);
    }

    /**
     * Records one message arriving. It stays in flight until it is settled or its visibility timeout lapses.
     *
     * @param visibilitySeconds the visibility timeout the receive asked for, or {@code null} for the queue's own
     * @param handOutContext    the trace context of the span that received it, or an empty map
     * @param receivedAt        when the receive returned, from {@link #now()}; {@code null} for now. A deadline
     *                          that has already passed is expired by the next sweep.
     */
    public void received(String destination, Message message, Integer visibilitySeconds,
                         Map<String, String> handOutContext, Instant receivedAt) {
        if (!enabled || message == null) {
            return;
        }
        try {
            SqsMetricsUtil.reportEventStage(eventContext(destination, SqsObservabilityConstants.STAGE_RECEIVED),
                    SqsObservabilityConstants.STAGE_RECEIVED, SqsObservabilityConstants.OUTCOME_SUCCESS, NONE, NONE,
                    1);
            SqsMetricsUtil.reportBytesTransferred(destinationContext(destination),
                    SqsObservabilityConstants.DIRECTION_INBOUND, sizeOf(message));
            if (message.receiptHandle() == null) {
                return;
            }
            boolean inflight = visibilitySeconds != null;
            Instant start = receivedAt != null ? receivedAt : clock.instant();
            Instant deadline = start.plus(inflight ? Duration.ofSeconds(Math.max(0, visibilitySeconds))
                    : MAX_VISIBILITY);
            arrive(message.receiptHandle(), new Delivery(destination, message.messageId(),
                    SqsTracingUtil.traceContextOf(message),
                    handOutContext == null ? Map.of() : Map.copyOf(handOutContext), deadline, inflight),
                    receivedAt, inflight && !deadline.isAfter(clock.instant()));
        } catch (Throwable t) {
            log.debug("Failed to record an Amazon SQS receive", t);
        }
    }

    /**
     * Tracks a delivery until it is settled. At most {@link SqsObservabilityConstants#MAX_TRACKED_MESSAGES} are
     * kept: when full, a message with a known deadline takes the place of one kept for span links only, and
     * otherwise the new message is not tracked (its settlement is still counted, but it is not in flight and its
     * settlement span has no links). The first time this happens it is logged as a warning.
     */
    void track(String receiptHandle, Delivery delivery) {
        arrive(receiptHandle, delivery, null, false);
    }

    /**
     * Records a delivery in one step under the tracking lock, so that no settlement can come between deciding what
     * to do with it and doing it. A FIFO receive retry can return a receipt handle again, and its response can be
     * recorded late, so:
     * <ul>
     *   <li>a receipt handle already counted (settled, lapsed or released) is not tracked again;</li>
     *   <li>a tracked delivery whose visibility was extended after this receive keeps its extended deadline;</li>
     *   <li>a delivery whose deadline passed before it was recorded is released at once, unless a delete or
     *       visibility change of it is in progress, which then decides its fate as it does for the sweep.</li>
     * </ul>
     *
     * @param receivedAt when the receive returned, or {@code null}
     * @param lapsed     whether the delivery's deadline had already passed when it was recorded
     */
    private void arrive(String receiptHandle, Delivery delivery, Instant receivedAt, boolean lapsed) {
        synchronized (trackingLock) {
            if (closed || isExactlyCountedLocked(receiptHandle)) {
                return;
            }
            Delivery existing = unsettled.get(receiptHandle);
            if (existing != null && existing.extendedAfter(receivedAt)) {
                return;
            }
            if (lapsed && !inProgress.containsKey(receiptHandle)) {
                releaseOnArrivalLocked(receiptHandle, existing != null ? existing : delivery);
                return;
            }
            trackLocked(receiptHandle, delivery);
        }
    }

    // Called with trackingLock held. The visibility timeout lapsed before the receive could be recorded: SQS already
    // makes the message visible again, so it is released at once, never shown in flight, and any pending record of
    // the same receipt handle is consumed.
    private void releaseOnArrivalLocked(String receiptHandle, Delivery delivery) {
        Delivery existing = unsettled.remove(receiptHandle);
        overflowed.remove(receiptHandle);
        markCountedLocked(receiptHandle);
        if (existing != null && existing.inflight()) {
            reportInflight(existing.destination(), -1);
        }
        reportSettled(delivery.destination(), SqsObservabilityConstants.OUTCOME_RELEASED,
                SqsObservabilityConstants.REASON_LOCK_LOST, 1);
    }

    // Called with trackingLock held
    private void trackLocked(String receiptHandle, Delivery delivery) {
        if (!unsettled.containsKey(receiptHandle)
                && unsettled.size() >= SqsObservabilityConstants.MAX_TRACKED_MESSAGES
                && !(delivery.inflight() && evictLinkOnlyDelivery())) {
            warnTrackingLimit();
            overflowed.put(receiptHandle, delivery.destination());
            return;
        }
        Delivery previous = unsettled.put(receiptHandle, delivery);
        counted.remove(receiptHandle);
        overflowed.remove(receiptHandle);
        if (previous != null && previous.inflight()) {
            reportInflight(previous.destination(), -1);
        }
        if (delivery.inflight()) {
            reportInflight(delivery.destination(), 1);
        }
        scheduleSweep(delivery.deadline());
    }

    // Called with trackingLock held
    private boolean evictLinkOnlyDelivery() {
        for (Map.Entry<String, Delivery> entry : unsettled.entrySet()) {
            if (!entry.getValue().inflight() && !inProgress.containsKey(entry.getKey())
                    && unsettled.remove(entry.getKey(), entry.getValue())) {
                // Still ours: keep the ownership record so that its lock loss is counted like a dropped arrival's
                overflowed.put(entry.getKey(), entry.getValue().destination());
                return true;
            }
        }
        return false;
    }

    // Called with trackingLock held
    private void warnTrackingLimit() {
        if (!trackingLimitReported) {
            trackingLimitReported = true;
            log.warn("An Amazon SQS {} has {} messages received and not settled; further messages are not tracked, "
                    + "so they are left out of event_inprogress and their settlement spans have no links", type,
                    SqsObservabilityConstants.MAX_TRACKED_MESSAGES);
        }
    }

    /**
     * Records a message the listener received but could not hand to the application. SQS delivers it again when its
     * visibility timeout lapses.
     */
    public void skipped(String destination, String reason) {
        if (!enabled) {
            return;
        }
        try {
            SqsMetricsUtil.reportEventStage(eventContext(destination, SqsObservabilityConstants.STAGE_RECEIVED),
                    SqsObservabilityConstants.STAGE_RECEIVED, SqsObservabilityConstants.OUTCOME_SKIPPED, reason,
                    NONE, 1);
        } catch (Throwable t) {
            log.debug("Failed to record a skipped Amazon SQS message", t);
        }
    }

    /**
     * Returns the delivery of a receipt handle that is not settled yet, or {@code null}.
     */
    Delivery delivery(String receiptHandle) {
        return receiptHandle == null ? null : unsettled.get(receiptHandle);
    }

    /**
     * Records that a settlement or visibility change of a message is about to be sent. Until
     * {@link #operationFinished} is called for it, neither closing nor a lapsed deadline decides the message's fate:
     * SQS may already have deleted it or extended its visibility.
     */
    public void operationStarted(String receiptHandle) {
        if (!enabled || receiptHandle == null) {
            return;
        }
        synchronized (trackingLock) {
            inProgress.merge(receiptHandle, 1, Integer::sum);
        }
    }

    /**
     * Records that a settlement or visibility change has completed, after {@link #settled} or
     * {@link #visibilityChanged} has recorded its result. A message the operation left unsettled is released if the
     * client or listener closed meanwhile, and expired at once if its deadline passed meanwhile.
     */
    public void operationFinished(String receiptHandle) {
        if (!enabled || receiptHandle == null) {
            return;
        }
        try {
            synchronized (trackingLock) {
                Integer pending = inProgress.get(receiptHandle);
                if (pending == null) {
                    return;
                }
                if (pending > 1) {
                    inProgress.put(receiptHandle, pending - 1);
                    return;
                }
                inProgress.remove(receiptHandle);
                Delivery delivery = unsettled.get(receiptHandle);
                if (delivery == null) {
                    return;
                }
                if (closed) {
                    unsettled.remove(receiptHandle);
                    if (delivery.inflight()) {
                        markCountedLocked(receiptHandle);
                        reportSettled(delivery.destination(), SqsObservabilityConstants.OUTCOME_RELEASED, NONE, 1);
                        reportInflight(delivery.destination(), -1);
                    }
                } else {
                    // The sweep skipped this message while the operation ran; make sure one runs at its deadline
                    scheduleSweep(delivery.deadline());
                }
            }
        } catch (Throwable t) {
            log.debug("Failed to record a finished Amazon SQS operation", t);
        }
    }

    // Called with trackingLock held
    private boolean isCountedLocked(String receiptHandle) {
        if (isExactlyCountedLocked(receiptHandle)) {
            return true;
        }
        return countedOverflow != null && countedOverflow.mightContain(receiptHandle, clock.instant());
    }

    // Called with trackingLock held. Only the exact record, never the approximate overflow filter, which can match
    // a receipt handle it never saw
    private boolean isExactlyCountedLocked(String receiptHandle) {
        Instant countedAt = counted.get(receiptHandle);
        return countedAt != null
                && clock.instant().isBefore(countedAt.plus(SqsObservabilityConstants.COUNTED_RETENTION));
    }

    // Called with trackingLock held. Records are kept exactly for COUNTED_RETENTION, oldest first, up to
    // COUNTED_LIMIT. A record pushed out by the limit before its retention ends moves to a fixed-size filter that
    // keeps it for the rest of the retention period, so suppression never ends early; the filter is created only
    // when the limit is first reached.
    private void markCountedLocked(String receiptHandle) {
        Instant now = clock.instant();
        counted.remove(receiptHandle);
        counted.put(receiptHandle, now);
        Instant oldestKept = now.minus(SqsObservabilityConstants.COUNTED_RETENTION);
        var iterator = counted.entrySet().iterator();
        while (iterator.hasNext()) {
            Map.Entry<String, Instant> eldest = iterator.next();
            boolean retained = eldest.getValue().isAfter(oldestKept);
            if (retained && counted.size() <= SqsObservabilityConstants.COUNTED_LIMIT) {
                break;
            }
            if (retained) {
                if (countedOverflow == null) {
                    countedOverflow = new SqsReceiptFilter(SqsObservabilityConstants.COUNTED_RETENTION,
                            SqsObservabilityConstants.COUNTED_FILTER_BUCKET,
                            SqsObservabilityConstants.COUNTED_FILTER_BITS);
                }
                countedOverflow.add(eldest.getKey(), eldest.getValue(), now);
            }
            iterator.remove();
        }
    }

    int countedOverflowBuckets() {
        synchronized (trackingLock) {
            return countedOverflow == null ? 0 : countedOverflow.bucketCount();
        }
    }

    /**
     * Records a changeMessageVisibility with a timeout above zero, which moves the message's deadline.
     */
    public void visibilityChanged(String receiptHandle, long visibilitySeconds) {
        if (!enabled || receiptHandle == null) {
            return;
        }
        try {
            Instant deadline = clock.instant().plus(Duration.ofSeconds(Math.max(0, visibilitySeconds)));
            synchronized (trackingLock) {
                Delivery current = unsettled.get(receiptHandle);
                if (current == null) {
                    return;
                }
                unsettled.put(receiptHandle, current.withDeadline(deadline, clock.instant()));
                if (!current.inflight()) {
                    reportInflight(current.destination(), 1);
                }
                scheduleSweep(deadline);
            }
        } catch (Throwable t) {
            log.debug("Failed to record an Amazon SQS visibility change", t);
        }
    }

    /**
     * Records the outcome of a deleteMessage (accepted) or a changeMessageVisibility to zero (released). A receipt
     * handle that no longer holds the message counts as released, as SQS delivers the message again; any other
     * failure leaves the message in flight until it is settled again or its visibility timeout lapses.
     */
    public void settled(String destination, String receiptHandle, String outcome, Throwable error) {
        if (!enabled || receiptHandle == null) {
            return;
        }
        try {
            if (error != null && !isLockLost(error)) {
                return;
            }
            Delivery delivery;
            boolean alreadyCounted;
            String overflowQueue;
            synchronized (trackingLock) {
                delivery = unsettled.remove(receiptHandle);
                overflowQueue = overflowed.remove(receiptHandle);
                // A receipt handle is settled at most once: a repeated delete, or a delete after the visibility
                // timeout lapsed or the client closed, is not counted again. A lost lock is counted only for a
                // message this observer received, tracked or beyond the tracking limit: SQS reports a receipt
                // handle that was never valid the same way.
                // A pending receipt, tracked or beyond the limit, is known exactly not to be counted yet: the
                // approximate history is consulted only when there is no pending record.
                boolean pending = delivery != null || overflowQueue != null;
                alreadyCounted = (!pending && isCountedLocked(receiptHandle)) || (error != null && !pending);
                if (!alreadyCounted) {
                    markCountedLocked(receiptHandle);
                }
            }
            if (alreadyCounted) {
                return;
            }
            String queue = delivery != null ? delivery.destination()
                    : overflowQueue != null ? overflowQueue : destination;
            if (error == null) {
                reportSettled(queue, outcome, NONE, 1);
            } else {
                reportSettled(queue, SqsObservabilityConstants.OUTCOME_RELEASED,
                        SqsObservabilityConstants.REASON_LOCK_LOST, 1);
            }
            if (delivery != null && delivery.inflight()) {
                reportInflight(queue, -1);
            }
        } catch (Throwable t) {
            log.debug("Failed to record an Amazon SQS settlement", t);
        }
    }

    /**
     * Records a deleteMessage the listener makes itself when autoDelete is enabled, which the runtime does not time.
     */
    public void autoSettled(String destination, String receiptHandle, long startNanos, Throwable error) {
        if (!enabled) {
            return;
        }
        try {
            SqsMetricsUtil.reportInternalOperationDuration(destinationContext(destination),
                    SqsObservabilityConstants.OPERATION_SETTLE, errorType(error), seconds(startNanos));
        } catch (Throwable t) {
            log.debug("Failed to time an Amazon SQS auto-delete", t);
        }
        settled(destination, receiptHandle, SqsObservabilityConstants.OUTCOME_ACCEPTED, error);
    }

    /**
     * Records a receive the listener makes on its own to poll a queue.
     */
    public void polled(String destination, long startNanos, Throwable error) {
        if (!enabled) {
            return;
        }
        try {
            SqsMetricsUtil.reportInternalOperationDuration(destinationContext(destination),
                    SqsObservabilityConstants.OPERATION_POLL, errorType(error), seconds(startNanos));
        } catch (Throwable t) {
            log.debug("Failed to time an Amazon SQS poll", t);
        }
        if (error == null) {
            linkState(true);
        } else {
            failed(error);
        }
    }

    /**
     * Records the client or listener being closed. Messages in flight are counted released: nothing will settle them
     * any more, and SQS delivers them again once their visibility timeout lapses. Messages kept for span links only
     * were never in flight and are dropped without being counted. A message whose delete or visibility change is
     * still in progress is left to that operation, which counts what actually happened to it.
     */
    public void closed() {
        if (!enabled) {
            return;
        }
        try {
            Map<String, Integer> releasedPerQueue = new HashMap<>();
            Map<String, Integer> inflightPerQueue = new HashMap<>();
            synchronized (trackingLock) {
                closed = true;
                if (sweep != null) {
                    sweep.cancel(false);
                    sweep = null;
                }
                for (Map.Entry<String, Delivery> entry : unsettled.entrySet()) {
                    Delivery delivery = entry.getValue();
                    if (inProgress.containsKey(entry.getKey())) {
                        continue;
                    }
                    if (unsettled.remove(entry.getKey(), delivery) && delivery.inflight()) {
                        markCountedLocked(entry.getKey());
                        releasedPerQueue.merge(delivery.destination(), 1, Integer::sum);
                        inflightPerQueue.merge(delivery.destination(), 1, Integer::sum);
                    }
                }
            }
            releasedPerQueue.forEach((queue, released) -> reportSettled(queue,
                    SqsObservabilityConstants.OUTCOME_RELEASED, NONE, released));
            inflightPerQueue.forEach((queue, inflight) -> reportInflight(queue, -inflight));
        } catch (Throwable t) {
            log.debug("Failed to record an Amazon SQS close", t);
        }
        linkClosed();
    }

    void expireLapsedDeliveries() {
        Instant now = clock.instant();
        Map<String, Integer> expiredPerQueue = new HashMap<>();
        synchronized (trackingLock) {
            for (Map.Entry<String, Delivery> entry : unsettled.entrySet()) {
                Delivery delivery = entry.getValue();
                // A message with a visibility change or delete in progress may no longer have this deadline;
                // operationFinished schedules a sweep for it if it lapsed meanwhile
                if (inProgress.containsKey(entry.getKey())) {
                    continue;
                }
                if (delivery.deadline().isBefore(now) && unsettled.remove(entry.getKey(), delivery)
                        && delivery.inflight()) {
                    markCountedLocked(entry.getKey());
                    expiredPerQueue.merge(delivery.destination(), 1, Integer::sum);
                }
            }
        }
        expiredPerQueue.forEach((queue, expired) -> {
            reportSettled(queue, SqsObservabilityConstants.OUTCOME_RELEASED,
                    SqsObservabilityConstants.REASON_LOCK_LOST, expired);
            reportInflight(queue, -expired);
        });
    }

    private void reportSettled(String queue, String outcome, String reason, int count) {
        settledCount.addAndGet(count);
        SqsMetricsUtil.reportEventStage(eventContext(queue, SqsObservabilityConstants.STAGE_SETTLED),
                SqsObservabilityConstants.STAGE_SETTLED, outcome, reason, handlerName(), count);
    }

    // The number of settlements counted, so tests can check each message is counted exactly once
    long settledCount() {
        return settledCount.get();
    }

    // Called with trackingLock held. Only an earlier deadline replaces the pending sweep.
    private void scheduleSweep(Instant deadline) {
        if (closed || (sweep != null && !deadline.isBefore(sweepAt))) {
            return;
        }
        try {
            if (sweep != null) {
                sweep.cancel(false);
            }
            long delayMillis = Math.max(0, Duration.between(clock.instant(), deadline).toMillis()) + 1;
            sweep = VISIBILITY_EXPIRY.schedule(this::runSweep, delayMillis, TimeUnit.MILLISECONDS);
            sweepAt = deadline;
        } catch (Throwable t) {
            sweep = null;
        }
    }

    private void runSweep() {
        try {
            synchronized (trackingLock) {
                sweep = null;
            }
            expireLapsedDeliveries();
            synchronized (trackingLock) {
                // A message with an operation in progress is not expired, so its deadline must not set the next
                // sweep; operationFinished schedules it when the operation ends
                unsettled.entrySet().stream().filter(entry -> !inProgress.containsKey(entry.getKey()))
                        .map(entry -> entry.getValue().deadline()).min(Instant::compareTo)
                        .ifPresent(this::scheduleSweep);
            }
        } catch (Throwable t) {
            log.debug("Failed to expire Amazon SQS deliveries", t);
        }
    }

    int inflight() {
        return (int) unsettled.values().stream().filter(Delivery::inflight).count();
    }

    int tracked() {
        return unsettled.size();
    }

    boolean isCounted(String receiptHandle) {
        synchronized (trackingLock) {
            return isCountedLocked(receiptHandle);
        }
    }

    synchronized String linkStateName() {
        return linkState.name();
    }

    // A delta, not a value: several clients on one queue share the series
    private void reportInflight(String destination, int delta) {
        if (delta == 0) {
            return;
        }
        SqsEventObserverContext observerContext = destinationContext(destination);
        observerContext.addTag(SqsObservabilityConstants.TAG_CONSUMER_GROUP, NONE);
        observerContext.addTag(SqsObservabilityConstants.TAG_DESTINATION_PARTITION, NONE);
        SqsMetricsUtil.reportInProgress(observerContext, SqsObservabilityConstants.INPROGRESS_INFLIGHT, delta);
    }

    /**
     * Records whether an operation reached the SQS endpoint. SQS is called over HTTP, so a link is up once a call has
     * succeeded and down once a call could not reach the endpoint.
     */
    public synchronized void linkState(boolean up) {
        if (!enabled || linkState == LinkState.CLOSED) {
            return;
        }
        try {
            if (up && linkState != LinkState.UP) {
                SqsMetricsUtil.reportLinksActive(context(), 1);
                linkState = LinkState.UP;
            } else if (!up && linkState == LinkState.UP) {
                SqsMetricsUtil.reportLinksActive(context(), -1);
                linkState = LinkState.DOWN;
            }
        } catch (Throwable t) {
            log.debug("Failed to record the Amazon SQS link state", t);
        }
    }

    /**
     * Records a failed call: the link is down when the endpoint could not be reached. A call SQS answered with an
     * error shows the endpoint is up.
     */
    public void failed(Throwable error) {
        if (!enabled || error == null) {
            return;
        }
        try {
            if (isCommunicationError(error)) {
                linkState(false);
            } else if (isServiceError(error)) {
                linkState(true);
            }
        } catch (Throwable t) {
            log.debug("Failed to record a failed Amazon SQS call", t);
        }
    }

    private synchronized void linkClosed() {
        if (!enabled || linkState == LinkState.CLOSED) {
            return;
        }
        try {
            if (linkState == LinkState.UP) {
                SqsMetricsUtil.reportLinksActive(context(), -1);
            }
        } catch (Throwable t) {
            log.debug("Failed to record the Amazon SQS link closing", t);
        }
        linkState = LinkState.CLOSED;
    }

    private void registerLink() {
        if (enabled) {
            SqsMetricsUtil.reportLinksActive(context(), 0);
        }
    }

    private SqsEventObserverContext context() {
        return new SqsEventObserverContext(type, serverAddress, serverPort);
    }

    private SqsEventObserverContext destinationContext(String destination) {
        return new SqsEventObserverContext(type, serverAddress, serverPort, destination);
    }

    private SqsEventObserverContext eventContext(String destination, String stage) {
        SqsEventObserverContext observerContext = destinationContext(destination);
        // SQS has no consumer groups and does not expose partitions
        observerContext.addTag(SqsObservabilityConstants.TAG_CONSUMER_GROUP, NONE);
        observerContext.addTag(SqsObservabilityConstants.TAG_DESTINATION_PARTITION, NONE);
        return observerContext;
    }

    /**
     * Adds the standard tags to the runtime's observer context of a handler run or client call, so the runtime's
     * own metrics can be filtered like the {@code event_*} metrics.
     */
    public void tagRuntimeContext(ObserverContext context, String destination) {
        if (context == null) {
            return;
        }
        context.addTag(SqsObservabilityConstants.TAG_MODULE, SqsObservabilityConstants.MODULE_SQS);
        context.addTag(SqsObservabilityConstants.TAG_PROTOCOL, SqsObservabilityConstants.PROTOCOL_HTTP);
        context.addTag(SqsObservabilityConstants.TAG_TYPE, type);
        context.addTag(SqsObservabilityConstants.TAG_DESTINATION_TEMPLATE,
                destination == null || destination.isEmpty() ? NONE : destination);
        String instanceUrl = SqsMetricsUtil.getInstanceUrl();
        if (instanceUrl != null) {
            context.addTag(SqsObservabilityConstants.TAG_INSTANCE_URL, instanceUrl);
        }
    }

    /**
     * Tags the observer context of the client call running now and returns it, or {@code null} when the call is
     * not observed.
     */
    public ObserverContext tagRuntimeCall(Environment env, String destination) {
        if (!enabled || env == null) {
            return null;
        }
        try {
            ObserverContext context = ObserveUtils.getObserverContextOfCurrentFrame(env);
            tagRuntimeContext(context, destination);
            return context;
        } catch (Throwable t) {
            return null;
        }
    }

    private static double seconds(long startNanos) {
        return (System.nanoTime() - startNanos) / 1_000_000_000.0;
    }

    static int sizeOf(Message message) {
        return message == null ? 0 : sizeOf(message.body());
    }

    /**
     * Returns the payload size of a message body: its UTF-8 bytes.
     */
    public static int sizeOf(String body) {
        return body == null ? 0 : body.getBytes(StandardCharsets.UTF_8).length;
    }

    static String errorType(Throwable error) {
        if (error == null) {
            return NONE;
        }
        if (error instanceof BError bError) {
            String name = TypeUtils.getType(bError).getName();
            return name == null || name.isEmpty() ? SqsObservabilityConstants.OTHER_ERROR : name;
        }
        String name = error.getClass().getSimpleName();
        return name.isEmpty() ? SqsObservabilityConstants.OTHER_ERROR : name;
    }

    /**
     * Whether SQS reported that a receipt handle no longer holds its message, because its visibility timeout lapsed
     * or another consumer received it since.
     */
    static boolean isLockLost(Throwable error) {
        Throwable cause = error;
        for (int depth = 0; cause != null && depth < 10; depth++) {
            if (cause instanceof ReceiptHandleIsInvalidException || cause instanceof MessageNotInflightException) {
                return true;
            }
            if (cause instanceof SqsException sqsException && sqsException.awsErrorDetails() != null) {
                String code = sqsException.awsErrorDetails().errorCode();
                if (SqsObservabilityConstants.ERROR_RECEIPT_HANDLE_INVALID.equals(code)
                        || SqsObservabilityConstants.ERROR_MESSAGE_NOT_INFLIGHT.equals(code)
                        || SqsObservabilityConstants.ERROR_INVALID_RECEIPT_HANDLE.equals(code)) {
                    return true;
                }
            }
            cause = cause.getCause();
        }
        return false;
    }

    static boolean isCommunicationError(Throwable error) {
        Throwable cause = error;
        for (int depth = 0; cause != null && depth < 10; depth++) {
            if (cause instanceof IOException || cause instanceof ApiCallTimeoutException
                    || cause instanceof ApiCallAttemptTimeoutException) {
                return true;
            }
            cause = cause.getCause();
        }
        return false;
    }

    private static boolean isServiceError(Throwable error) {
        Throwable cause = error;
        for (int depth = 0; cause != null && depth < 10; depth++) {
            if (cause instanceof SqsException) {
                return true;
            }
            cause = cause.getCause();
        }
        return false;
    }

    /**
     * Returns the queue name of a queue URL ({@code https://sqs.<region>.amazonaws.com/<account>/<queue>}), or of a
     * queue ARN ({@code arn:aws:sqs:<region>:<account>:<queue>}). The account id never reaches a tag.
     */
    public static String queueNameOf(String queueUrlOrArn) {
        if (queueUrlOrArn == null || queueUrlOrArn.isBlank()) {
            return NONE;
        }
        String value = queueUrlOrArn.trim();
        if (value.startsWith("arn:")) {
            int colon = value.lastIndexOf(':');
            String name = value.substring(colon + 1);
            return name.isEmpty() ? NONE : name;
        }
        int query = value.indexOf('?');
        if (query >= 0) {
            value = value.substring(0, query);
        }
        while (value.endsWith("/")) {
            value = value.substring(0, value.length() - 1);
        }
        int slash = value.lastIndexOf('/');
        String name = slash >= 0 ? value.substring(slash + 1) : value;
        return name.isEmpty() ? NONE : name;
    }

    /**
     * Returns the lower-cased host and the port of the endpoint the SQS client calls: the custom endpoint when one is
     * configured, otherwise the one the SDK resolves for the region, FIPS and dual-stack settings.
     */
    static String[] resolveServer(String region, String customEndpoint, boolean fips, boolean dualstack) {
        String url = customEndpoint;
        if ((url == null || url.isBlank()) && region != null && !region.isBlank()) {
            try {
                url = SqsEndpointProvider.defaultProvider().resolveEndpoint(SqsEndpointParams.builder()
                        .region(Region.of(region)).useFips(fips).useDualStack(dualstack).build())
                        .join().url().toString();
            } catch (Throwable t) {
                url = "https://sqs." + region + ".amazonaws.com";
            }
        }
        return parseServer(url);
    }

    /**
     * Returns the lower-cased host and the port of an endpoint URL. The user info, path and query are dropped, so
     * no credential reaches a tag.
     */
    static String[] parseServer(String url) {
        if (url == null || url.isBlank()) {
            return new String[]{NONE, NONE};
        }
        String value = url.trim();
        if (!value.contains("://")) {
            value = "https://" + value;
        }
        try {
            URI uri = URI.create(value);
            String host = uri.getHost();
            if (host == null || host.isEmpty()) {
                return new String[]{NONE, NONE};
            }
            if (host.startsWith("[") && host.endsWith("]")) {
                host = host.substring(1, host.length() - 1);
            }
            String port;
            if (uri.getPort() > 0) {
                port = String.valueOf(uri.getPort());
            } else {
                port = "http".equalsIgnoreCase(uri.getScheme()) ? SqsObservabilityConstants.PORT_HTTP
                        : SqsObservabilityConstants.PORT_HTTPS;
            }
            return new String[]{host.toLowerCase(Locale.ROOT), port};
        } catch (Throwable t) {
            return new String[]{NONE, NONE};
        }
    }

    private static String stringOf(BMap<BString, Object> config, BString key) {
        if (config == null || !config.containsKey(key)) {
            return null;
        }
        Object value = config.get(key);
        return value instanceof BString bString ? bString.getValue() : null;
    }

    private static boolean booleanOf(BMap<BString, Object> config, BString key) {
        if (config == null || !config.containsKey(key)) {
            return false;
        }
        return config.get(key) instanceof Boolean value && value;
    }
}
