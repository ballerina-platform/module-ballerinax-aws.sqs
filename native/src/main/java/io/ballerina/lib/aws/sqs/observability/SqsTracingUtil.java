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

import io.ballerina.lib.aws.sqs.ModuleUtils;
import io.ballerina.runtime.api.Environment;
import io.ballerina.runtime.api.Module;
import io.ballerina.runtime.api.values.BObject;
import io.ballerina.runtime.observability.ObservabilityConstants;
import io.ballerina.runtime.observability.ObserveUtils;
import io.ballerina.runtime.observability.ObserverContext;
import io.ballerina.runtime.observability.tracer.BSpan;
import io.opentelemetry.api.trace.StatusCode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.services.sqs.model.BatchResultErrorEntry;
import software.amazon.awssdk.services.sqs.model.Message;
import software.amazon.awssdk.services.sqs.model.MessageAttributeValue;
import software.amazon.awssdk.services.sqs.model.ReceiveMessageRequest;
import software.amazon.awssdk.services.sqs.model.SendMessageBatchRequest;
import software.amazon.awssdk.services.sqs.model.SendMessageBatchRequestEntry;
import software.amazon.awssdk.services.sqs.model.SendMessageBatchResponse;
import software.amazon.awssdk.services.sqs.model.SendMessageBatchResultEntry;
import software.amazon.awssdk.services.sqs.model.SendMessageRequest;
import software.amazon.awssdk.services.sqs.model.SendMessageResponse;
import software.amazon.awssdk.services.sqs.model.SqsException;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Function;

import static io.ballerina.lib.aws.sqs.observability.SqsObservabilityConstants.NONE;

/**
 * Distributed tracing of the Amazon SQS connector. The trace context travels in the {@code traceparent},
 * {@code tracestate} and {@code baggage} String message attributes. Failures are logged at debug level and never
 * affect messaging.
 *
 * @since 5.1.0
 */
public final class SqsTracingUtil {

    private static final Logger log = LoggerFactory.getLogger(SqsTracingUtil.class);

    private static final List<String> TRACE_ATTRIBUTES = List.of(SqsObservabilityConstants.TRACEPARENT,
            SqsObservabilityConstants.TRACESTATE, SqsObservabilityConstants.BAGGAGE);
    private static final String ATTRIBUTE_TYPE_STRING = "String";
    // Error codes with which SQS rejects a batch, or a message in one, as too large
    private static final Set<String> SIZE_ERROR_CODES = Set.of("BatchRequestTooLong",
            "BatchRequestTooLongException", "MessageTooLong", "BatchEntryTooLong");
    // The handler observer context of a listener delivery, kept on the Caller passed to the handler
    private static final String NATIVE_HANDLER_CONTEXT = "SqsHandlerContext";

    private SqsTracingUtil() {
    }

    /**
     * Tags the call that is running now and returns its observer context. Call it before the call yields, as the
     * context belongs to the calling strand.
     */
    public static ObserverContext startCall(Environment env, SqsEventObserver observer, String destination) {
        ObserverContext context = observer.tagRuntimeCall(env, destination);
        BSpan span = spanOf(context);
        if (span != null) {
            try {
                span.addTags(standardSpanTags(observer, destination));
            } catch (Throwable t) {
                log.debug("Failed to tag an Amazon SQS call", t);
            }
        }
        return context;
    }

    /**
     * Returns the send request with the trace context of the call added to its message attributes.
     */
    public static SendMessageRequest injectTraceContext(ObserverContext context, SendMessageRequest request) {
        BSpan span = spanOf(context);
        if (span == null || request == null) {
            return request;
        }
        try {
            long available = SqsObservabilityConstants.MAX_MESSAGE_BYTES
                    - messageSize(request.messageBody(), request.messageAttributes());
            Map<String, MessageAttributeValue> attributes = withTraceContext(span.extractContextAsHttpHeaders(),
                    request.messageAttributes(), available);
            return attributes == request.messageAttributes() ? request
                    : request.toBuilder().messageAttributes(attributes).build();
        } catch (Throwable t) {
            log.debug("Failed to inject the trace context into an Amazon SQS message", t);
            return request;
        }
    }

    /**
     * Returns the batch send request with the trace context of the call added to the message attributes of every
     * entry, as long as each message and the batch as a whole stay within the SQS size limit.
     */
    public static SendMessageBatchRequest injectTraceContext(ObserverContext context,
                                                             SendMessageBatchRequest request) {
        BSpan span = spanOf(context);
        if (span == null || request == null) {
            return request;
        }
        try {
            Map<String, String> traceContext = span.extractContextAsHttpHeaders();
            long batchSize = 0;
            for (SendMessageBatchRequestEntry entry : request.entries()) {
                batchSize += messageSize(entry.messageBody(), entry.messageAttributes());
            }
            List<SendMessageBatchRequestEntry> entries = new ArrayList<>(request.entries().size());
            for (SendMessageBatchRequestEntry entry : request.entries()) {
                long entrySize = messageSize(entry.messageBody(), entry.messageAttributes());
                long available = Math.min(SqsObservabilityConstants.MAX_MESSAGE_BYTES - entrySize,
                        SqsObservabilityConstants.MAX_MESSAGE_BYTES - batchSize);
                Map<String, MessageAttributeValue> attributes = withTraceContext(traceContext,
                        entry.messageAttributes(), available);
                if (attributes == entry.messageAttributes()) {
                    entries.add(entry);
                } else {
                    batchSize += messageSize(null, attributes) - messageSize(null, entry.messageAttributes());
                    entries.add(entry.toBuilder().messageAttributes(attributes).build());
                }
            }
            return request.toBuilder().entries(entries).build();
        } catch (Throwable t) {
            log.debug("Failed to inject the trace context into an Amazon SQS batch", t);
            return request;
        }
    }

    /**
     * Sends a message with its trace context, and sends it again without it when SQS rejects it as too large: the
     * queue's {@code MaximumMessageSize} can be below the 1 MiB checked before injection, and the trace context must
     * never make a message fail that would have been accepted without it. The attributes digest of the response
     * covers the application's attributes only, as it would without tracing.
     *
     * @param sent     the request with the trace context, or {@code original} when nothing was injected
     * @param original the request as the application built it
     */
    public static SendMessageResponse sendWithFallback(SendMessageRequest sent, SendMessageRequest original,
                                                       Function<SendMessageRequest, SendMessageResponse> send) {
        if (sent == original) {
            return send.apply(original);
        }
        SendMessageResponse response;
        try {
            response = send.apply(sent);
        } catch (RuntimeException e) {
            if (!isSizeRejection(e)) {
                throw e;
            }
            log.debug("Amazon SQS rejected a message with its trace context as too large; sending it without", e);
            return send.apply(original);
        }
        try {
            return response.toBuilder()
                    .md5OfMessageAttributes(attributesMd5(original.messageAttributes())).build();
        } catch (Throwable t) {
            log.debug("Failed to restore the attributes digest of an Amazon SQS send", t);
            return response;
        }
    }

    /**
     * Sends a batch with its trace context. When SQS rejects the whole batch as too large it is sent again without
     * the trace context, and so are the entries it rejected as too large that the trace context had changed. The
     * attributes digests of the successful entries cover the application's attributes only.
     *
     * @param sent     the request with the trace context, or {@code original} when nothing was injected
     * @param original the request as the application built it
     */
    public static SendMessageBatchResponse sendBatchWithFallback(
            SendMessageBatchRequest sent, SendMessageBatchRequest original,
            Function<SendMessageBatchRequest, SendMessageBatchResponse> send) {
        if (sent == original) {
            return send.apply(original);
        }
        SendMessageBatchResponse response;
        try {
            response = send.apply(sent);
        } catch (RuntimeException e) {
            if (!isSizeRejection(e)) {
                throw e;
            }
            log.debug("Amazon SQS rejected a batch with its trace context as too large; sending it without", e);
            return send.apply(original);
        }
        Map<String, SendMessageBatchRequestEntry> originals = new HashMap<>();
        for (SendMessageBatchRequestEntry entry : original.entries()) {
            originals.put(entry.id(), entry);
        }
        Map<String, SendMessageBatchRequestEntry> traced = new HashMap<>();
        for (SendMessageBatchRequestEntry entry : sent.entries()) {
            traced.put(entry.id(), entry);
        }
        List<SendMessageBatchResultEntry> successful = new ArrayList<>();
        for (SendMessageBatchResultEntry entry : response.successful()) {
            successful.add(withApplicationDigest(entry, originals.get(entry.id()), traced.get(entry.id())));
        }
        List<BatchResultErrorEntry> failed = new ArrayList<>();
        List<SendMessageBatchRequestEntry> resend = new ArrayList<>();
        for (BatchResultErrorEntry entry : response.failed()) {
            SendMessageBatchRequestEntry originalEntry = originals.get(entry.id());
            if (originalEntry != null && originalEntry != traced.get(entry.id()) && isSizeRejection(entry)) {
                resend.add(originalEntry);
            } else {
                failed.add(entry);
            }
        }
        if (!resend.isEmpty()) {
            try {
                SendMessageBatchResponse retried = send.apply(original.toBuilder().entries(resend).build());
                successful.addAll(retried.successful());
                failed.addAll(retried.failed());
            } catch (RuntimeException e) {
                // The first attempt's results stand; the resent entries fail with the error of the resend
                boolean senderFault = isSenderFault(e);
                for (SendMessageBatchRequestEntry entry : resend) {
                    failed.add(BatchResultErrorEntry.builder().id(entry.id()).code(errorCodeOf(e))
                            .senderFault(senderFault).message(e.getMessage()).build());
                }
            }
        }
        if (resend.isEmpty() && successful.equals(response.successful())) {
            return response;
        }
        return response.toBuilder().successful(successful).failed(failed).build();
    }

    private static SendMessageBatchResultEntry withApplicationDigest(SendMessageBatchResultEntry entry,
                                                                     SendMessageBatchRequestEntry original,
                                                                     SendMessageBatchRequestEntry traced) {
        if (original == null || original == traced) {
            return entry;
        }
        try {
            return entry.toBuilder().md5OfMessageAttributes(attributesMd5(original.messageAttributes())).build();
        } catch (Throwable t) {
            log.debug("Failed to restore the attributes digest of an Amazon SQS batch entry", t);
            return entry;
        }
    }

    /**
     * Whether SQS rejected a send, or a whole batch, because the message or the batch is too large.
     */
    static boolean isSizeRejection(Throwable error) {
        Throwable cause = error;
        for (int depth = 0; cause != null && depth < 10; depth++) {
            if (cause instanceof SqsException sqsException) {
                String code = sqsException.awsErrorDetails() == null ? null
                        : sqsException.awsErrorDetails().errorCode();
                return isSizeRejection(code, sqsException.getMessage());
            }
            cause = cause.getCause();
        }
        return false;
    }

    static boolean isSizeRejection(BatchResultErrorEntry entry) {
        return entry != null && isSizeRejection(entry.code(), entry.message());
    }

    private static boolean isSizeRejection(String code, String message) {
        // An error with no code is not one we recognise; Set.of rejects a null lookup, so check first
        if (code == null) {
            return false;
        }
        if (SIZE_ERROR_CODES.contains(code)) {
            return true;
        }
        if (!"InvalidParameterValue".equals(code) && !"InvalidParameterValueException".equals(code)) {
            return false;
        }
        String text = message == null ? "" : message.toLowerCase(java.util.Locale.ROOT);
        return text.contains("shorter than") || text.contains("too long") || text.contains("maximum message size");
    }

    // A request SQS rejected as invalid (HTTP 4xx, not throttling) is the sender's fault; a server error, throttling,
    // a timeout or a connection failure is not
    static boolean isSenderFault(Throwable error) {
        if (error instanceof SqsException sqsException) {
            int status = sqsException.statusCode();
            return status >= 400 && status < 500 && !sqsException.isThrottlingException();
        }
        return false;
    }

    private static String errorCodeOf(Throwable error) {
        if (error instanceof SqsException sqsException && sqsException.awsErrorDetails() != null
                && sqsException.awsErrorDetails().errorCode() != null) {
            return sqsException.awsErrorDetails().errorCode();
        }
        return error.getClass().getSimpleName();
    }

    /**
     * Returns the message attributes with the trace context added, or the same map when nothing was added. An
     * attribute the application set wins, so a {@code traceparent} of its own leaves the attributes unchanged. SQS
     * rejects a message with more than ten attributes, or larger than its size limit, so attributes are added only
     * while there is room, the {@code traceparent} first.
     *
     * @param availableBytes how many more bytes the message, and its batch, can take
     */
    static Map<String, MessageAttributeValue> withTraceContext(Map<String, String> traceContext,
                                                               Map<String, MessageAttributeValue> attributes,
                                                               long availableBytes) {
        Map<String, MessageAttributeValue> current = attributes == null ? Map.of() : attributes;
        if (traceContext == null || isBlank(traceContext.get(SqsObservabilityConstants.TRACEPARENT))
                || current.containsKey(SqsObservabilityConstants.TRACEPARENT)) {
            return attributes;
        }
        long available = availableBytes;
        Map<String, MessageAttributeValue> result = new LinkedHashMap<>(current);
        for (String key : TRACE_ATTRIBUTES) {
            String value = traceContext.get(key);
            if (isBlank(value) || result.containsKey(key)) {
                continue;
            }
            if (result.size() >= SqsObservabilityConstants.MAX_MESSAGE_ATTRIBUTES) {
                break;
            }
            MessageAttributeValue attribute = MessageAttributeValue.builder().dataType(ATTRIBUTE_TYPE_STRING)
                    .stringValue(value).build();
            long cost = attributeSize(key, attribute);
            if (cost > available) {
                // Without the traceparent the other two mean nothing, so stop at the first that does not fit
                break;
            }
            result.put(key, attribute);
            available -= cost;
        }
        return result.size() == current.size() ? attributes : result;
    }

    /**
     * Returns the size SQS counts against its message size limit: the body and, for each attribute, its name, data
     * type and value.
     */
    static long messageSize(String body, Map<String, MessageAttributeValue> attributes) {
        long size = body == null ? 0 : body.getBytes(StandardCharsets.UTF_8).length;
        if (attributes != null) {
            for (Map.Entry<String, MessageAttributeValue> entry : attributes.entrySet()) {
                size += attributeSize(entry.getKey(), entry.getValue());
            }
        }
        return size;
    }

    private static long attributeSize(String name, MessageAttributeValue value) {
        long size = utf8Length(name);
        if (value == null) {
            return size;
        }
        size += utf8Length(value.dataType()) + utf8Length(value.stringValue());
        if (value.binaryValue() != null) {
            size += value.binaryValue().asByteArrayUnsafe().length;
        }
        if (value.hasStringListValues()) {
            for (String item : value.stringListValues()) {
                size += utf8Length(item);
            }
        }
        if (value.hasBinaryListValues()) {
            for (SdkBytes item : value.binaryListValues()) {
                size += item.asByteArrayUnsafe().length;
            }
        }
        return size;
    }

    private static long utf8Length(String value) {
        return value == null ? 0 : value.getBytes(StandardCharsets.UTF_8).length;
    }

    /**
     * Returns the digest SQS gives for message attributes ({@code MD5OfMessageAttributes}): for each attribute in
     * name order, the length-prefixed name and data type, then a transport type byte and the length-prefixed
     * value or values. Lower-case hex, or {@code null} when there are no attributes.
     */
    static String attributesMd5(Map<String, MessageAttributeValue> attributes) {
        if (attributes == null || attributes.isEmpty()) {
            return null;
        }
        try {
            MessageDigest digest = MessageDigest.getInstance("MD5");
            for (String name : new TreeMap<>(attributes).keySet()) {
                MessageAttributeValue value = attributes.get(name);
                updateLengthAndBytes(digest, name.getBytes(StandardCharsets.UTF_8));
                updateLengthAndBytes(digest, value.dataType().getBytes(StandardCharsets.UTF_8));
                if (value.stringValue() != null) {
                    digest.update((byte) 1);
                    updateLengthAndBytes(digest, value.stringValue().getBytes(StandardCharsets.UTF_8));
                } else if (value.binaryValue() != null) {
                    digest.update((byte) 2);
                    updateLengthAndBytes(digest, value.binaryValue().asByteArrayUnsafe());
                } else if (value.hasStringListValues()) {
                    digest.update((byte) 3);
                    for (String item : value.stringListValues()) {
                        updateLengthAndBytes(digest, item.getBytes(StandardCharsets.UTF_8));
                    }
                } else if (value.hasBinaryListValues()) {
                    digest.update((byte) 4);
                    for (SdkBytes item : value.binaryListValues()) {
                        updateLengthAndBytes(digest, item.asByteArrayUnsafe());
                    }
                }
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (Throwable t) {
            log.debug("Failed to compute the digest of Amazon SQS message attributes", t);
            return null;
        }
    }

    private static void updateLengthAndBytes(MessageDigest digest, byte[] bytes) {
        digest.update(ByteBuffer.allocate(4).putInt(bytes.length).array());
        digest.update(bytes);
    }

    /**
     * Tags the span of a send with its message, or with the batch size when one call sends several.
     */
    public static void tracePublish(ObserverContext context, Collection<String> bodies, String messageGroupId) {
        BSpan span = spanOf(context);
        if (span == null || bodies == null) {
            return;
        }
        try {
            if (bodies.size() == 1) {
                Map<String, String> tags = new HashMap<>();
                tags.put(SqsObservabilityConstants.TAG_EVENT_SIZE,
                        String.valueOf(SqsEventObserver.sizeOf(bodies.iterator().next())));
                putIfPresent(tags, SqsObservabilityConstants.TAG_EVENT_KEY, messageGroupId);
                span.addTags(tags);
            } else {
                span.addTag(SqsObservabilityConstants.TAG_EVENT_BATCH_SIZE, String.valueOf(bodies.size()));
            }
        } catch (Throwable t) {
            log.debug("Failed to trace an Amazon SQS publish", t);
        }
    }

    /**
     * Tags the span of a send with the id and sequence number SQS gave the message.
     */
    public static void tracePublished(ObserverContext context, String messageId, String sequenceNumber) {
        BSpan span = spanOf(context);
        if (span == null) {
            return;
        }
        try {
            Map<String, String> tags = new HashMap<>();
            putIfPresent(tags, SqsObservabilityConstants.TAG_EVENT_ID, messageId);
            putIfPresent(tags, SqsObservabilityConstants.TAG_EVENT_POSITION, sequenceNumber);
            span.addTags(tags);
        } catch (Throwable t) {
            log.debug("Failed to trace an Amazon SQS publish", t);
        }
    }

    /**
     * Tags the span of a receive with the messages it returned and links it to the span that sent each of them. A
     * link is used because the receive span already has its own parent.
     */
    public static void traceReceive(ObserverContext context, List<Message> messages) {
        BSpan span = spanOf(context);
        if (span == null || messages == null) {
            return;
        }
        try {
            if (messages.size() == 1) {
                span.addTags(deliveryTags(messages.get(0)));
            } else if (messages.size() > 1) {
                span.addTag(SqsObservabilityConstants.TAG_EVENT_BATCH_SIZE, String.valueOf(messages.size()));
            }
            messages.stream().limit(SqsObservabilityConstants.MAX_SPAN_LINKS).forEach(message -> {
                Map<String, String> traceContext = traceContextOf(message);
                if (!traceContext.isEmpty()) {
                    new SqsSpanLink(traceContext, linkAttributes(message.messageId())).addTo(span);
                }
            });
        } catch (Throwable t) {
            log.debug("Failed to trace an Amazon SQS receive", t);
        }
    }

    /**
     * Returns the trace context of the span of a call, for a settlement to link back to, or an empty map.
     */
    public static Map<String, String> traceContextOfCall(ObserverContext context) {
        BSpan span = spanOf(context);
        if (span == null) {
            return Map.of();
        }
        try {
            return span.extractContextAsHttpHeaders();
        } catch (Throwable t) {
            return Map.of();
        }
    }

    /**
     * Links the span of a client deleteMessage or changeMessageVisibility(0) to the spans that sent and received the
     * message. Call it before the settlement, while the message is still tracked; {@link #traceSettled} tags the
     * outcome once it is known.
     */
    public static void traceSettlement(ObserverContext context, SqsEventObserver observer, String receiptHandle) {
        if (spanOf(context) == null) {
            return;
        }
        SqsEventObserver.Delivery delivery = observer.delivery(receiptHandle);
        traceSettlement(context, delivery == null ? null : delivery.messageId(),
                delivery == null ? Map.of() : delivery.publishContext(),
                delivery == null ? Map.of() : delivery.handOutContext());
    }

    /**
     * Links the span of a Caller delete to the span that sent the message and to the handler span, unless one of
     * them is already its parent. {@link #traceSettled} tags the outcome once it is known.
     */
    public static void traceCallerSettlement(ObserverContext context, SqsEventObserver observer,
                                             String receiptHandle, BObject caller) {
        if (spanOf(context) == null) {
            return;
        }
        SqsEventObserver.Delivery delivery = observer.delivery(receiptHandle);
        traceSettlement(context, delivery == null ? null : delivery.messageId(),
                delivery == null ? Map.of() : delivery.publishContext(), handlerContextOf(caller));
    }

    static void traceSettlement(ObserverContext context, String messageId, Map<String, String> publishContext,
                                Map<String, String> handOutContext) {
        BSpan span = spanOf(context);
        if (span == null) {
            return;
        }
        try {
            if (messageId != null && !messageId.isEmpty()) {
                span.addTag(SqsObservabilityConstants.TAG_EVENT_ID, messageId);
            }
            Map<String, String> parentContext = traceContextOfParent(context);
            addLinkUnlessParent(span, publishContext, parentContext, messageId);
            addLinkUnlessParent(span, handOutContext, parentContext, messageId);
        } catch (Throwable t) {
            log.debug("Failed to trace an Amazon SQS settlement", t);
        }
    }

    /**
     * Tags the span of a settlement with what actually happened: the intended outcome when it succeeded, released
     * with {@code lock_lost} when SQS reported the receipt handle no longer valid, and nothing when the message stays
     * in flight after another failure.
     */
    public static void traceSettled(ObserverContext context, String outcome, Throwable error) {
        BSpan span = spanOf(context);
        if (span != null) {
            tagSettled(span, outcome, error);
        }
    }

    private static void tagSettled(BSpan span, String outcome, Throwable error) {
        try {
            Map<String, String> tags = settledTags(outcome, error);
            if (!tags.isEmpty()) {
                span.addTags(tags);
            }
        } catch (Throwable t) {
            log.debug("Failed to tag the outcome of an Amazon SQS settlement", t);
        }
    }

    static Map<String, String> settledTags(String outcome, Throwable error) {
        Map<String, String> tags = new HashMap<>();
        if (error == null) {
            tags.put(SqsObservabilityConstants.TAG_EVENT_STAGE, SqsObservabilityConstants.STAGE_SETTLED);
            tags.put(SqsObservabilityConstants.TAG_EVENT_OUTCOME, outcome);
        } else if (SqsEventObserver.isLockLost(error)) {
            tags.put(SqsObservabilityConstants.TAG_EVENT_STAGE, SqsObservabilityConstants.STAGE_SETTLED);
            tags.put(SqsObservabilityConstants.TAG_EVENT_OUTCOME, SqsObservabilityConstants.OUTCOME_RELEASED);
            tags.put(SqsObservabilityConstants.TAG_EVENT_OUTCOME_REASON, SqsObservabilityConstants.REASON_LOCK_LOST);
        }
        return tags;
    }

    /**
     * Tags the span of a deleteMessageBatch with its outcome: accepted only when SQS deleted every message.
     */
    public static void traceBatchSettled(ObserverContext context, int succeeded, int total, Throwable error) {
        BSpan span = spanOf(context);
        if (span != null && error == null && total > 0 && succeeded == total) {
            tagSettled(span, SqsObservabilityConstants.OUTCOME_ACCEPTED, null);
        }
    }

    /**
     * Links the span of a deleteMessageBatch to the spans that sent and received each message. The batch size is set
     * only when every message was still tracked, as otherwise it would be wrong. {@link #traceBatchSettled} tags the
     * outcome once it is known.
     */
    public static void traceBatchSettlement(ObserverContext context, SqsEventObserver observer,
                                            List<String> receiptHandles) {
        BSpan span = spanOf(context);
        if (span == null || receiptHandles == null) {
            return;
        }
        try {
            Map<String, String> tags = new HashMap<>();
            List<SqsEventObserver.Delivery> deliveries = new ArrayList<>(receiptHandles.size());
            for (String receiptHandle : receiptHandles) {
                SqsEventObserver.Delivery delivery = observer.delivery(receiptHandle);
                if (delivery != null) {
                    deliveries.add(delivery);
                }
            }
            if (!receiptHandles.isEmpty() && deliveries.size() == receiptHandles.size()) {
                tags.put(SqsObservabilityConstants.TAG_EVENT_BATCH_SIZE, String.valueOf(receiptHandles.size()));
            }
            span.addTags(tags);
            Map<String, String> parentContext = traceContextOfParent(context);
            int links = 0;
            for (SqsEventObserver.Delivery delivery : deliveries) {
                if (links >= SqsObservabilityConstants.MAX_SPAN_LINKS) {
                    break;
                }
                links += addLinkUnlessParent(span, delivery.publishContext(), parentContext, delivery.messageId());
                if (links < SqsObservabilityConstants.MAX_SPAN_LINKS) {
                    links += addLinkUnlessParent(span, delivery.handOutContext(), parentContext,
                            delivery.messageId());
                }
            }
        } catch (Throwable t) {
            log.debug("Failed to trace an Amazon SQS batch settlement", t);
        }
    }

    private static int addLinkUnlessParent(BSpan span, Map<String, String> linked, Map<String, String> parentContext,
                                           String messageId) {
        if (linked == null || linked.isEmpty() || SqsSpanLink.sameSpan(linked, parentContext)) {
            return 0;
        }
        new SqsSpanLink(linked, linkAttributes(messageId)).addTo(span);
        return 1;
    }

    /**
     * Creates the observer context of a listener handler run, for the strand properties under
     * {@link ObservabilityConstants#KEY_OBSERVER_CONTEXT}. The runtime starts the handler span from it, as a child
     * of the span that sent the message.
     */
    public static ObserverContext createHandlerContext(SqsEventObserver observer, String destination,
                                                       Message message, String handlerName) {
        if (!observer.isEnabled() || !ObserveUtils.isObservabilityEnabled()) {
            return null;
        }
        try {
            // With tracing off no tracer runs, so a context without a span only carries tags to the runtime metrics
            ObserverContext context = ObserveUtils.isTracingEnabled()
                    ? new SqsDeliveryObserverContext(observer, destination, message)
                    : new ObserverContext();
            observer.tagRuntimeContext(context, destination);
            context.addTag(SqsObservabilityConstants.TAG_HANDLER_NAME, handlerName);
            return context;
        } catch (Throwable t) {
            log.debug("Failed to create the observer context of an Amazon SQS handler", t);
            return null;
        }
    }

    /**
     * Keeps the handler observer context on the Caller passed to it, so that a delete through the Caller can link
     * to the handler span.
     */
    public static void rememberHandler(ObserverContext handlerContext, BObject caller) {
        if (handlerContext instanceof SqsDeliveryObserverContext && caller != null) {
            caller.addNativeData(NATIVE_HANDLER_CONTEXT, handlerContext);
        }
    }

    private static Map<String, String> handlerContextOf(BObject caller) {
        try {
            Object value = caller == null ? null : caller.getNativeData(NATIVE_HANDLER_CONTEXT);
            if (value instanceof ObserverContext handlerContext) {
                BSpan span = spanOf(handlerContext);
                return span == null ? Map.of() : span.extractContextAsHttpHeaders();
            }
        } catch (Throwable t) {
            log.debug("Failed to read the handler span of an Amazon SQS Caller", t);
        }
        return Map.of();
    }

    /**
     * Starts the span of a deleteMessage the listener makes on its own when autoDelete is enabled. The handler has
     * returned, so the span starts after its parent ends.
     */
    public static BSpan startAutoDeleteSpan(ObserverContext handlerContext, SqsEventObserver observer,
                                            String destination, Message message) {
        try {
            BSpan parent = spanOf(handlerContext);
            if (parent == null) {
                return null;
            }
            String serviceName = handlerContext.getServiceName();
            BSpan span = BSpan.start(parent, serviceName == null ? SqsObservabilityConstants.SERVICE_NAME
                    : serviceName, operationName(SqsObservabilityConstants.OBJECT_LISTENER,
                    SqsObservabilityConstants.ACTION_DELETE), true);
            Map<String, String> tags = standardSpanTags(observer, destination);
            tags.put(SqsObservabilityConstants.TAG_MODULE, SqsObservabilityConstants.MODULE_SQS);
            tags.put(SqsObservabilityConstants.TAG_PROTOCOL, SqsObservabilityConstants.PROTOCOL_HTTP);
            tags.put(SqsObservabilityConstants.TAG_TYPE, observer.getType());
            tags.put(SqsObservabilityConstants.TAG_DESTINATION_TEMPLATE, destination == null ? NONE : destination);
            if (message != null) {
                putIfPresent(tags, SqsObservabilityConstants.TAG_EVENT_ID, message.messageId());
            }
            span.addTags(tags);
            if (message != null) {
                addLinkUnlessParent(span, traceContextOf(message), parent.extractContextAsHttpHeaders(),
                        message.messageId());
            }
            return span;
        } catch (Throwable t) {
            log.debug("Failed to start the span of an Amazon SQS auto-delete", t);
            return null;
        }
    }

    /**
     * Tags the auto-delete span with the outcome of the delete and finishes it.
     */
    public static void finishAutoDeleteSpan(BSpan span, Throwable error) {
        if (span == null) {
            return;
        }
        tagSettled(span, SqsObservabilityConstants.OUTCOME_ACCEPTED, error);
        finishSpan(span, error != null);
    }

    /**
     * Finishes a span the connector started.
     */
    public static void finishSpan(BSpan span, boolean failed) {
        if (span == null) {
            return;
        }
        try {
            if (failed) {
                span.addTag(ObservabilityConstants.TAG_KEY_ERROR, ObservabilityConstants.TAG_TRUE_VALUE);
                span.setStatus(StatusCode.ERROR);
            }
            span.finishSpan();
        } catch (Throwable t) {
            log.debug("Failed to finish an Amazon SQS span", t);
        }
    }

    /**
     * Returns the receive request with the trace context attributes added to the attribute names it asks for, when
     * tracing is on. {@link #addedTraceAttributes} tells which names were added, so that they can be removed from
     * what the application gets.
     */
    public static ReceiveMessageRequest withTraceAttributeNames(ReceiveMessageRequest request) {
        if (!ObserveUtils.isTracingEnabled() || request == null) {
            return request;
        }
        try {
            List<String> added = addedTraceAttributes(request.messageAttributeNames());
            if (added.isEmpty()) {
                return request;
            }
            List<String> names = new ArrayList<>(request.messageAttributeNames());
            names.addAll(added);
            return request.toBuilder().messageAttributeNames(names).build();
        } catch (Throwable t) {
            log.debug("Failed to ask for the trace context of Amazon SQS messages", t);
            return request;
        }
    }

    /**
     * Returns the trace context attribute names that the requested names do not already cover. A name is covered
     * by {@code All}, {@code .*}, the name itself or a prefix wildcard such as {@code trace.*}.
     */
    public static List<String> addedTraceAttributes(List<String> requestedNames) {
        List<String> added = new ArrayList<>();
        for (String attribute : TRACE_ATTRIBUTES) {
            if (!isCovered(attribute, requestedNames)) {
                added.add(attribute);
            }
        }
        return added;
    }

    private static boolean isCovered(String attribute, List<String> requestedNames) {
        if (requestedNames == null) {
            return false;
        }
        for (String name : requestedNames) {
            if (name == null) {
                continue;
            }
            // Attribute names are case-sensitive: only All is the wildcard, ALL is an ordinary name
            if ("All".equals(name) || ".*".equals(name) || attribute.equals(name)) {
                return true;
            }
            if (name.endsWith(".*") && attribute.startsWith(name.substring(0, name.length() - 1))) {
                return true;
            }
        }
        return false;
    }

    /**
     * Returns the message as the application would have got it without tracing: the attributes added only for the
     * trace context are removed, and the attributes digest is computed again over the attributes that remain, or
     * removed when none remains.
     */
    public static Message withoutAddedAttributes(Message message, Collection<String> addedAttributes) {
        if (message == null || addedAttributes == null || addedAttributes.isEmpty()
                || message.messageAttributes().isEmpty()) {
            return message;
        }
        try {
            Map<String, MessageAttributeValue> attributes = new LinkedHashMap<>(message.messageAttributes());
            boolean removed = attributes.keySet().removeAll(Set.copyOf(addedAttributes));
            if (!removed) {
                return message;
            }
            return message.toBuilder().messageAttributes(attributes)
                    .md5OfMessageAttributes(message.md5OfMessageAttributes() == null ? null
                            : attributesMd5(attributes))
                    .build();
        } catch (Throwable t) {
            log.debug("Failed to remove the trace context from an Amazon SQS message", t);
            return message;
        }
    }

    static Map<String, String> standardSpanTags(SqsEventObserver observer, String destination) {
        Map<String, String> tags = new HashMap<>();
        tags.put(SqsObservabilityConstants.TAG_SERVER_ADDRESS, observer.getServerAddress());
        tags.put(SqsObservabilityConstants.TAG_SERVER_PORT, observer.getServerPort());
        tags.put(SqsObservabilityConstants.TAG_DESTINATION_KIND, SqsObservabilityConstants.DESTINATION_KIND_QUEUE);
        tags.put(SqsObservabilityConstants.TAG_DESTINATION_NAME,
                destination == null || destination.isEmpty() ? NONE : destination);
        tags.put(SqsObservabilityConstants.TAG_EVENT_TYPE, SqsObservabilityConstants.EVENT_TYPE_MESSAGE);
        return tags;
    }

    static Map<String, String> deliveryTags(Message message) {
        Map<String, String> tags = new HashMap<>();
        tags.put(SqsObservabilityConstants.TAG_EVENT_SIZE, String.valueOf(SqsEventObserver.sizeOf(message)));
        putIfPresent(tags, SqsObservabilityConstants.TAG_EVENT_ID, message.messageId());
        // System attributes are present only when the receive asked for them
        Map<String, String> system = message.attributesAsStrings();
        putIfPresent(tags, SqsObservabilityConstants.TAG_EVENT_KEY, system.get("MessageGroupId"));
        putIfPresent(tags, SqsObservabilityConstants.TAG_EVENT_POSITION, system.get("SequenceNumber"));
        putIfPresent(tags, SqsObservabilityConstants.TAG_EVENT_CREATED, system.get("SentTimestamp"));
        String receiveCount = system.get("ApproximateReceiveCount");
        if (receiveCount != null) {
            try {
                // SQS counts the first receive, so a message received once has been redelivered zero times
                tags.put(SqsObservabilityConstants.TAG_EVENT_REDELIVERY_COUNT,
                        String.valueOf(Math.max(0, Integer.parseInt(receiveCount) - 1)));
            } catch (NumberFormatException e) {
                // not a count; leave the tag out
            }
        }
        return tags;
    }

    /**
     * Returns the W3C trace context carried in a message's String attributes, or an empty map when it has no
     * {@code traceparent}.
     */
    static Map<String, String> traceContextOf(Message message) {
        Map<String, String> traceContext = new HashMap<>();
        if (message == null || !message.hasMessageAttributes()) {
            return traceContext;
        }
        Map<String, MessageAttributeValue> attributes = message.messageAttributes();
        if (stringValueOf(attributes.get(SqsObservabilityConstants.TRACEPARENT)) == null) {
            return traceContext;
        }
        for (String key : TRACE_ATTRIBUTES) {
            String value = stringValueOf(attributes.get(key));
            if (value != null) {
                traceContext.put(key, value);
            }
        }
        return traceContext;
    }

    private static String stringValueOf(MessageAttributeValue value) {
        if (value == null) {
            return null;
        }
        if (value.stringValue() != null && !value.stringValue().isEmpty()) {
            return value.stringValue();
        }
        if (value.binaryValue() != null) {
            String decoded = value.binaryValue().asUtf8String();
            return decoded.isEmpty() ? null : decoded;
        }
        return null;
    }

    static String operationName(String objectName, String action) {
        Module module = ModuleUtils.getModule();
        String prefix = module == null ? "ballerinax/" + SqsObservabilityConstants.MODULE_SQS
                : module.getOrg() + "/" + module.getName();
        return prefix + "/" + objectName + ":" + action;
    }

    private static Map<String, String> linkAttributes(String messageId) {
        Map<String, String> attributes = new HashMap<>();
        putIfPresent(attributes, SqsObservabilityConstants.TAG_EVENT_ID, messageId);
        return attributes;
    }

    private static void putIfPresent(Map<String, String> tags, String key, String value) {
        if (value != null && !value.isEmpty()) {
            tags.put(key, value);
        }
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    private static Map<String, String> traceContextOfParent(ObserverContext context) {
        BSpan parentSpan = spanOf(context.getParent());
        return parentSpan == null ? Map.of() : parentSpan.extractContextAsHttpHeaders();
    }

    // Null when tracing is off or the call is not observed. A new context is never created: one without a span
    // becomes the parent of the next observed call on the strand, which then fails to start.
    private static BSpan spanOf(ObserverContext context) {
        return context == null || !ObserveUtils.isTracingEnabled() ? null : context.getSpan();
    }
}
