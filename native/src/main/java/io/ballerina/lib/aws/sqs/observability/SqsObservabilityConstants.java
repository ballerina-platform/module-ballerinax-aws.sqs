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

/**
 * Metric names, tag keys and tag values of the Observability Standard for Event Integrations.
 *
 * @since 5.1.0
 */
public final class SqsObservabilityConstants {

    // No module prefix: the module is a tag, so one query spans every event connector
    static final String[] METRIC_EVENTS = {"event_total", "Events finishing each stage of their lifecycle"};
    static final String[] METRIC_EVENT_BYTES_TRANSFERRED = {
            "event_bytes_transferred_total", "Total payload bytes moved"};
    static final String[] METRIC_INTERNAL_OPERATION_DURATION = {
            "event_internal_operation_duration_seconds", "Time taken by calls the connector makes on its own"};
    static final String[] METRIC_INPROGRESS = {
            "event_inprogress", "Events taken from the source but not yet finished"};
    static final String[] METRIC_LINKS_ACTIVE = {
            "event_links_active", "Links to the Amazon SQS endpoint that are currently up"};

    // Universal tags
    static final String TAG_ERROR_TYPE = "error.type";
    static final String TAG_SERVER_ADDRESS = "server.address";
    static final String TAG_SERVER_PORT = "server.port";

    // Identity tags
    static final String TAG_MODULE = "module";
    static final String TAG_PROTOCOL = "protocol";
    static final String TAG_TYPE = "type";
    static final String TAG_DIRECTION = "direction";
    static final String TAG_INSTANCE_URL = "host";

    // Destination tags
    static final String TAG_DESTINATION_TEMPLATE = "destination.template";
    static final String TAG_DESTINATION_KIND = "destination.kind";
    static final String TAG_DESTINATION_NAME = "destination.name";
    static final String TAG_CONSUMER_GROUP = "consumer.group";
    static final String TAG_DESTINATION_PARTITION = "destination.partition";

    // Classification tags
    static final String TAG_EVENT_STAGE = "event.stage";
    static final String TAG_EVENT_OUTCOME = "event.outcome";
    static final String TAG_EVENT_OUTCOME_REASON = "event.outcome_reason";
    static final String TAG_HANDLER_NAME = "handler.name";
    static final String TAG_EVENT_TYPE = "event.type";
    static final String TAG_INPROGRESS_KIND = "inprogress.kind";
    static final String TAG_LINK_KIND = "link.kind";
    static final String TAG_OPERATION_TYPE = "operation.type";
    static final String TAG_EVENT_BACKFILL = "event.backfill";

    // Event-scoped tags, recorded on spans only
    static final String TAG_EVENT_ID = "event.id";
    static final String TAG_EVENT_SIZE = "event.size";
    static final String TAG_EVENT_KEY = "event.key";
    static final String TAG_EVENT_POSITION = "event.position";
    static final String TAG_EVENT_CREATED = "event.created";
    static final String TAG_EVENT_REDELIVERY_COUNT = "event.redelivery_count";
    static final String TAG_EVENT_BATCH_SIZE = "event.batch_size";

    /** Value of a tag that does not apply, so every increment of a metric has the same keys. */
    public static final String NONE = "none";
    static final String OTHER_ERROR = "_OTHER";

    static final String MODULE_SQS = "aws.sqs";
    static final String PROTOCOL_HTTP = "http";
    public static final String TYPE_CLIENT = "client";
    public static final String TYPE_LISTENER = "listener";
    static final String DESTINATION_KIND_QUEUE = "queue";
    static final String EVENT_TYPE_MESSAGE = "message";
    public static final String HANDLER_ON_MESSAGE = "onMessage";
    public static final String HANDLER_ON_ERROR = "onError";

    static final String DIRECTION_INBOUND = "inbound";
    static final String DIRECTION_OUTBOUND = "outbound";

    static final String STAGE_RECEIVED = "received";
    static final String STAGE_PUBLISHED = "published";
    static final String STAGE_SETTLED = "settled";

    static final String OUTCOME_SUCCESS = "success";
    static final String OUTCOME_FAILURE = "failure";
    static final String OUTCOME_SKIPPED = "skipped";
    // AMQP 1.0 terminal outcomes: deleteMessage is accepted, changeMessageVisibility(0) is released
    public static final String OUTCOME_ACCEPTED = "accepted";
    public static final String OUTCOME_RELEASED = "released";

    static final String REASON_LOCK_LOST = "lock_lost";
    public static final String REASON_VALIDATION_FAILED = "validation_failed";

    static final String INPROGRESS_INFLIGHT = "inflight";
    static final String LINK_CONNECTION = "connection";
    public static final String OPERATION_POLL = "poll";
    public static final String OPERATION_SETTLE = "settle";

    // Tracing
    static final String OBJECT_LISTENER = "Listener";
    static final String ACTION_DELETE = "delete";
    static final String SERVICE_NAME = "aws.sqs";
    static final int MAX_SPAN_LINKS = 128;
    static final int MAX_TRACKED_MESSAGES = 10000;
    // How long a counted receipt handle is remembered, so a repeated settlement is not counted again: the longest
    // visibility timeout SQS allows. COUNTED_LIMIT bounds the memory this takes.
    static final java.time.Duration COUNTED_RETENTION = java.time.Duration.ofHours(12);
    static final int COUNTED_LIMIT = 100000;
    // Beyond COUNTED_LIMIT, counted receipt handles are kept for the rest of COUNTED_RETENTION in hourly Bloom
    // filters of 2^21 bits (256 KiB) each: at most 13 of them, about 3.3 MiB, with a false positive rate near 1%
    // at about 200,000 handles an hour
    static final java.time.Duration COUNTED_FILTER_BUCKET = java.time.Duration.ofHours(1);
    static final int COUNTED_FILTER_BITS = 1 << 21;

    // Trace context carried as String message attributes. SQS allows at most ten attributes on a message.
    static final String TRACEPARENT = "traceparent";
    static final String TRACESTATE = "tracestate";
    static final String BAGGAGE = "baggage";
    static final int MAX_MESSAGE_ATTRIBUTES = 10;
    // The largest message SQS accepts, body and attributes together; also the largest batch
    static final long MAX_MESSAGE_BYTES = 1024L * 1024L;

    // SQS reports a receipt handle that no longer holds the message with these error codes
    static final String ERROR_RECEIPT_HANDLE_INVALID = "ReceiptHandleIsInvalid";
    static final String ERROR_MESSAGE_NOT_INFLIGHT = "MessageNotInflight";
    static final String ERROR_INVALID_RECEIPT_HANDLE = "InvalidReceiptHandle";

    static final String PORT_HTTPS = "443";
    static final String PORT_HTTP = "80";

    private SqsObservabilityConstants() {
    }
}
