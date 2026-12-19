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

// Drives the client and the listener against the in-memory SQS of mock_sqs_server.bal, with metrics and the mock
// tracer turned on (tests/resources/config-test.toml), and asserts the event_* metrics and the spans the connector
// produces. No AWS credentials are needed.

import ballerina/lang.runtime;
import ballerina/observe;
import ballerina/observe.mockextension;
import ballerina/test;
import ballerina/time;
import ballerinax/aws.auth;

const string OBS_CLIENT_QUEUE = "obs-client-q";
const string OBS_ATTRIBUTES_QUEUE = "obs-attributes-q";
const string OBS_AUTO_QUEUE = "obs-listener-auto";
const string OBS_CALLER_QUEUE = "obs-listener-caller";
const string OBS_PANIC_QUEUE = "obs-listener-panic";
const string OBS_SPAN_QUEUE = "obs-span-q";
const string OBS_SPAN_CALLER_QUEUE = "obs-span-caller";
const string OBS_ADMIN_QUEUE = "obs-admin-q";
const string OBS_MISSING_QUEUE = "obs-missing-q";
const string OBS_VISIBILITY_QUEUE = "obs-visibility-q";
const string OBS_IMMEDIATE_QUEUE = "obs-listener-immediate";
const string OBS_UNDELETABLE_QUEUE = "obs-listener-undeletable";
const string OBS_CALLER_UNDELETABLE_QUEUE = "obs-caller-undeletable";
const string OBS_NEVER_CREATED_QUEUE = "obs-never-created-q";
const string MOCK_HOST = "localhost";
const string MOCK_PORT = "9590";

final readonly & auth:StaticAuthConfig obsAuth = {accessKeyId: "test", secretAccessKey: "test"};
final readonly & ConnectionConfig obsConnection = {
    region: "us-east-1",
    auth: obsAuth,
    endpoint: {customEndpoint: MOCK_SQS_ENDPOINT}
};
final Client obsClient = check new (obsConnection);

// The mock tracer keeps the finished spans of each service name apart: client calls made by the test functions
// are under Ballerina
final readonly & string[] SPAN_SERVICE_NAMES = ["Ballerina"];
final readonly & string[] IDENTITY_TAGS = ["module", "protocol", "type", "server.address", "server.port"];
final readonly & string[] EVENT_SCOPED_TAGS = ["event.id", "event.position", "event.size", "event.created",
    "event.key", "event.redelivery_count", "event.batch_size", "event.correlation_id"];

// --- Client ----------------------------------------------------------------------------------------------------

@test:Config {
    groups: ["observability"]
}
function testClientEventMetrics() returns error? {
    string queueUrl = check obsClient->createQueue(OBS_CLIENT_QUEUE);
    check obsClient->purgeQueue(queueUrl);
    map<string> queue = {"type": "client", "destination.template": OBS_CLIENT_QUEUE};
    float publishedBefore = eventTotal(merged(queue, {"event.stage": "published", "event.outcome": "success"}));
    float failedBefore = eventTotal(merged(queue, {"event.stage": "published", "event.outcome": "failure"}));
    float receivedBefore = eventTotal(merged(queue, {"event.stage": "received", "event.outcome": "success"}));
    float acceptedBefore = eventTotal(merged(queue, {"event.stage": "settled", "event.outcome": "accepted"}));
    float releasedBefore = eventTotal(merged(queue, {"event.stage": "settled", "event.outcome": "released"}));
    float outboundBefore = metricSum("event_bytes_transferred_total", merged(queue, {"direction": "outbound"}));
    float inboundBefore = metricSum("event_bytes_transferred_total", merged(queue, {"direction": "inbound"}));

    _ = check obsClient->sendMessage(queueUrl, "one");
    _ = check obsClient->sendMessage(queueUrl, "two", messageAttributes = {
        orderId: {dataType: "String", stringValue: "42"}
    });
    _ = check obsClient->sendMessage(queueUrl, "three");
    SendMessageBatchResponse batch = check obsClient->sendMessageBatch(queueUrl, [
        {id: "b1", body: "four"},
        {id: "b2", body: "five"},
        {id: "b3", body: MOCK_FAIL_BODY}
    ]);
    test:assertEquals(batch.successful.length(), 2);
    test:assertEquals(batch.failed.length(), 1);

    Message[] messages = check obsClient->receiveMessage(queueUrl, maxNumberOfMessages = 10,
        visibilityTimeout = 30);
    test:assertEquals(messages.length(), 5);
    // The trace context attributes the connector asked for are not handed to the application
    foreach Message message in messages {
        test:assertTrue(message.messageAttributes is (), "unrequested attributes reached the application");
    }
    test:assertEquals(inflight(OBS_CLIENT_QUEUE, "client"), 5.0);

    string[] handles = from Message message in messages select message.receiptHandle ?: "";
    check obsClient->deleteMessage(queueUrl, handles[0]);
    check obsClient->deleteMessage(queueUrl, handles[1]);
    check obsClient->deleteMessage(queueUrl, handles[2]);
    check obsClient->changeMessageVisibility(queueUrl, handles[3], 0);
    DeleteMessageBatchResponse deleted = check obsClient->deleteMessageBatch(queueUrl, [
        {id: "d1", receiptHandle: handles[4]},
        {id: "d2", receiptHandle: "not-a-handle"}
    ]);
    test:assertEquals(deleted.successful.length(), 1);
    test:assertEquals(deleted.failed.length(), 1);
    // A receipt handle that holds no message is an error, and nothing is counted for it
    Error? invalid = obsClient->deleteMessage(queueUrl, "not-a-handle");
    test:assertTrue(invalid is Error);

    test:assertEquals(eventTotal(merged(queue, {"event.stage": "published", "event.outcome": "success"}))
        - publishedBefore, 5.0);
    test:assertEquals(eventTotal(merged(queue, {"event.stage": "published", "event.outcome": "failure"}))
        - failedBefore, 1.0);
    test:assertEquals(eventTotal(merged(queue, {"event.stage": "received", "event.outcome": "success"}))
        - receivedBefore, 5.0);
    test:assertEquals(eventTotal(merged(queue, {"event.stage": "settled", "event.outcome": "accepted"}))
        - acceptedBefore, 4.0);
    test:assertEquals(eventTotal(merged(queue, {"event.stage": "settled", "event.outcome": "released"}))
        - releasedBefore, 1.0);
    // one, two, three, four and five: 19 bytes each way. The failed batch entry moved nothing.
    test:assertEquals(metricSum("event_bytes_transferred_total", merged(queue, {"direction": "outbound"}))
        - outboundBefore, 19.0);
    test:assertEquals(metricSum("event_bytes_transferred_total", merged(queue, {"direction": "inbound"}))
        - inboundBefore, 19.0);
    test:assertEquals(inflight(OBS_CLIENT_QUEUE, "client"), 0.0);

    observe:Metric[] series = metricsOf("event_total", merged(queue, {"event.stage": "settled"}));
    test:assertTrue(series.length() > 0);
    foreach observe:Metric metric in series {
        test:assertEquals(metric.tags["module"], "aws.sqs");
        test:assertEquals(metric.tags["protocol"], "http");
        test:assertEquals(metric.tags["server.address"], MOCK_HOST);
        test:assertEquals(metric.tags["server.port"], MOCK_PORT);
        test:assertEquals(metric.tags["destination.kind"], "queue");
        test:assertEquals(metric.tags["handler.name"], "none");
        test:assertEquals(metric.tags["consumer.group"], "none");
    }
    test:assertEquals(linksActive("client"), 1.0);
}

@test:Config {
    groups: ["observability"],
    dependsOn: [testClientEventMetrics]
}
function testRequestedTraceAttributesReachApplication() returns error? {
    string queueUrl = check obsClient->createQueue(OBS_ATTRIBUTES_QUEUE);
    check obsClient->purgeQueue(queueUrl);
    // The mock tracer propagates no context, so the message carries a traceparent the application set itself
    _ = check obsClient->sendMessage(queueUrl, "with attributes", messageAttributes = {
        orderId: {dataType: "String", stringValue: "7"},
        traceparent: {dataType: "String", stringValue: "00-11111111111111111111111111111111-2222222222222222-01"}
    });
    // The connector asks for the trace context too, but returns only the attribute the application asked for
    Message[] named = check obsClient->receiveMessage(queueUrl, messageAttributeNames = ["orderId"],
        visibilityTimeout = 0);
    test:assertEquals(named.length(), 1);
    map<MessageAttributeValue> namedAttributes = named[0].messageAttributes ?: {};
    test:assertEquals(namedAttributes.keys(), ["orderId"]);
    // The digest covers the attributes the application gets, not the trace context removed from them
    test:assertEquals(named[0].md5OfMessageAttributes,
        attributesMd5({orderId: {DataType: "String", StringValue: "7"}}));
    // Asking for nothing returns no attributes and no attributes digest, as without tracing
    Message[] none = check obsClient->receiveMessage(queueUrl, visibilityTimeout = 0);
    test:assertEquals(none.length(), 1);
    test:assertTrue(none[0].messageAttributes is ());
    test:assertTrue(none[0].md5OfMessageAttributes is ());

    // With All, the application asked for every attribute, so it gets the trace context too
    Message[] all = check obsClient->receiveMessage(queueUrl, messageAttributeNames = ["All"],
        visibilityTimeout = 30, messageSystemAttributeNames = [APPROXIMATE_RECEIVE_COUNT]);
    test:assertEquals(all.length(), 1);
    map<MessageAttributeValue> allAttributes = all[0].messageAttributes ?: {};
    test:assertTrue(allAttributes.hasKey("traceparent"));
    test:assertTrue(allAttributes.hasKey("orderId"));
    check obsClient->deleteMessage(queueUrl, all[0].receiptHandle ?: "");
    test:assertEquals(mockQueueDepth(OBS_ATTRIBUTES_QUEUE), 0);
}

@test:Config {
    groups: ["observability"],
    dependsOn: [testClientEventMetrics]
}
function testUserTraceparentIsKept() returns error? {
    string queueUrl = check obsClient->createQueue(OBS_ATTRIBUTES_QUEUE);
    check obsClient->purgeQueue(queueUrl);
    string userTraceparent = "00-11111111111111111111111111111111-2222222222222222-01";
    _ = check obsClient->sendMessage(queueUrl, "own context", messageAttributes = {
        traceparent: {dataType: "String", stringValue: userTraceparent}
    });
    Message[] messages = check obsClient->receiveMessage(queueUrl, messageAttributeNames = ["All"]);
    test:assertEquals(messages.length(), 1);
    map<MessageAttributeValue> attributes = messages[0].messageAttributes ?: {};
    test:assertEquals(attributes["traceparent"]?.stringValue, userTraceparent);
    check obsClient->deleteMessage(queueUrl, messages[0].receiptHandle ?: "");
}

@test:Config {
    groups: ["observability"],
    dependsOn: [testClientEventMetrics]
}
function testClientSendFailure() returns error? {
    map<string> queue = {"type": "client", "destination.template": OBS_MISSING_QUEUE};
    float failedBefore = eventTotal(merged(queue, {"event.stage": "published", "event.outcome": "failure"}));
    SendMessageResponse|Error result = obsClient->sendMessage(mockUrlOf(OBS_MISSING_QUEUE), "lost");
    test:assertTrue(result is Error);
    test:assertEquals(eventTotal(merged(queue, {"event.stage": "published", "event.outcome": "failure"}))
        - failedBefore, 1.0);
}

@test:Config {
    groups: ["observability"],
    dependsOn: [testClientEventMetrics]
}
function testRuntimeClientMetricsCarryIdentity() {
    observe:Metric[] requests = from observe:Metric metric in observe:getAllMetrics()
        where metric.name == "requests_total" && metric.tags["module"] == "aws.sqs" && metric.tags["type"] == "client"
        select metric;
    test:assertTrue(requests.length() > 0, "the runtime's client metrics have no aws.sqs identity tags");
    foreach observe:Metric metric in requests {
        test:assertEquals(metric.tags["protocol"], "http");
        test:assertTrue(metric.tags.hasKey("destination.template"));
        test:assertTrue(metric.tags.hasKey("host"));
    }
}

@test:Config {
    groups: ["observability"],
    dependsOn: [testClientEventMetrics]
}
function testQueueOperationsAreTagged() returns error? {
    string queueUrl = check obsClient->createQueue(OBS_ADMIN_QUEUE);
    string resolvedUrl = check obsClient->getQueueUrl(OBS_ADMIN_QUEUE);
    test:assertEquals(resolvedUrl, queueUrl);
    ListQueuesResponse queues = check obsClient->listQueues();
    test:assertTrue(queues.queueUrls.indexOf(queueUrl) !is ());
    _ = check obsClient->getQueueAttributes(queueUrl);
    check obsClient->setQueueAttributes(queueUrl, {visibilityTimeout: 45});
    check obsClient->tagQueue(queueUrl, {team: "observability"});
    _ = check obsClient->listQueueTags(queueUrl);
    check obsClient->untagQueue(queueUrl, ["team"]);
    StartMessageMoveTaskResponse task = check obsClient->startMessageMoveTask(
        string `arn:aws:sqs:us-east-1:${MOCK_ACCOUNT}:${OBS_ADMIN_QUEUE}`);
    _ = check obsClient->cancelMessageMoveTask(task.taskHandle);
    check obsClient->deleteQueue(queueUrl);

    // Each call is a runtime client call tagged with the queue it concerns; the account id never reaches a tag
    observe:Metric[] calls = metricsOf("requests_total", {"module": "aws.sqs", "type": "client",
        "destination.template": OBS_ADMIN_QUEUE});
    test:assertTrue(calls.length() >= 9, string `only ${calls.length()} tagged queue calls`);
    observe:Metric[] untargeted = metricsOf("requests_total", {"module": "aws.sqs", "type": "client",
        "destination.template": "none"});
    test:assertTrue(untargeted.length() >= 2, "listQueues and cancelMessageMoveTask concern no queue");
    foreach observe:Metric metric in observe:getAllMetrics() {
        if metric.tags["module"] == "aws.sqs" {
            test:assertFalse((metric.tags["destination.template"] ?: "").includes(MOCK_ACCOUNT));
        }
    }
}

@test:Config {
    groups: ["observability"],
    dependsOn: [testClientEventMetrics]
}
function testClientFailuresAreRecorded() returns error? {
    string missing = mockUrlOf(OBS_MISSING_QUEUE);
    map<string> queue = {"type": "client", "destination.template": OBS_MISSING_QUEUE};
    float failedBefore = eventTotal(merged(queue, {"event.stage": "published", "event.outcome": "failure"}));
    SendMessageBatchResponse|Error batch = obsClient->sendMessageBatch(missing, [
        {id: "1", body: "x"},
        {id: "2", body: "y"}
    ]);
    test:assertTrue(batch is Error);
    test:assertEquals(eventTotal(merged(queue, {"event.stage": "published", "event.outcome": "failure"}))
        - failedBefore, 2.0);
    Message[]|Error received = obsClient->receiveMessage(missing);
    test:assertTrue(received is Error);
    DeleteMessageBatchResponse|Error deleted = obsClient->deleteMessageBatch(missing, [{id: "1", receiptHandle: "rh"}]);
    test:assertTrue(deleted is Error);
    Error? visibility = obsClient->changeMessageVisibility(missing, "rh", 10);
    test:assertTrue(visibility is Error);
    string|Error url = obsClient->getQueueUrl(OBS_MISSING_QUEUE);
    test:assertTrue(url is Error);
    GetQueueAttributesResponse|Error attributes = obsClient->getQueueAttributes(missing);
    test:assertTrue(attributes is Error);
    Error? setAttributes = obsClient->setQueueAttributes(missing, {delaySeconds: 1});
    test:assertTrue(setAttributes is Error);
    Error? tagged = obsClient->tagQueue(missing, {a: "b"});
    test:assertTrue(tagged is Error);
    Error? untagged = obsClient->untagQueue(missing, ["a"]);
    test:assertTrue(untagged is Error);
    ListQueueTagsResponse|Error tags = obsClient->listQueueTags(missing);
    test:assertTrue(tags is Error);
    // Nothing was handed out, so nothing is settled or in flight for the queue
    test:assertEquals(eventTotal(merged(queue, {"event.stage": "settled"})), 0.0);
    test:assertEquals(inflight(OBS_MISSING_QUEUE, "client"), 0.0);
    // An answer from SQS, even an error, shows the endpoint is up
    test:assertEquals(linksActive("client"), 1.0);
}

@test:Config {
    groups: ["observability"],
    dependsOn: [testClientEventMetrics]
}
function testVisibilityChangeKeepsMessageInFlight() returns error? {
    string queueUrl = check obsClient->createQueue(OBS_VISIBILITY_QUEUE);
    check obsClient->purgeQueue(queueUrl);
    _ = check obsClient->sendMessage(queueUrl, "slow");
    // Without a visibility timeout in the request the queue's own applies, which the connector does not know
    Message[] messages = check obsClient->receiveMessage(queueUrl);
    test:assertEquals(messages.length(), 1);
    test:assertEquals(inflight(OBS_VISIBILITY_QUEUE, "client"), 0.0);
    string receiptHandle = messages[0].receiptHandle ?: "";
    // Extending the visibility timeout gives the message a known deadline
    check obsClient->changeMessageVisibility(queueUrl, receiptHandle, 60);
    test:assertEquals(inflight(OBS_VISIBILITY_QUEUE, "client"), 1.0);
    test:assertEquals(eventTotal({"type": "client", "destination.template": OBS_VISIBILITY_QUEUE,
        "event.stage": "settled"}), 0.0, "a visibility extension is not a settlement");
    check obsClient->deleteMessage(queueUrl, receiptHandle);
    test:assertEquals(inflight(OBS_VISIBILITY_QUEUE, "client"), 0.0);
    test:assertEquals(eventTotal({"type": "client", "destination.template": OBS_VISIBILITY_QUEUE,
        "event.stage": "settled", "event.outcome": "accepted"}), 1.0);
}

// --- Listener --------------------------------------------------------------------------------------------------

isolated int immediateHandled = 0;

@test:Config {
    groups: ["observability"],
    dependsOn: [testListenerEventMetrics]
}
function testImmediateStopReleasesUnsettledMessages() returns error? {
    string queueUrl = check obsClient->createQueue(OBS_IMMEDIATE_QUEUE);
    check obsClient->purgeQueue(queueUrl);
    Service keepService = @ServiceConfig {queueUrl, autoDelete: false} service object {
        remote function onMessage(Message message) {
            if message.body == "never deleted" {
                lock {
                    immediateHandled += 1;
                }
            }
        }
    };
    Listener immediateListener = check new (obsConnection, {pollInterval: 0.1, waitTime: 1});
    check immediateListener.attach(keepService);
    return withListener(immediateListener, function() returns error? {
        _ = check obsClient->sendMessage(queueUrl, "never deleted");
        test:assertTrue(waitUntil(function() returns boolean {
            lock {
                return immediateHandled >= 1;
            }
        }), "the listener did not handle the message in time");
        test:assertEquals(inflight(OBS_IMMEDIATE_QUEUE, "listener"), 1.0);
        check immediateListener.immediateStop();
        test:assertEquals(listenerSettled(OBS_IMMEDIATE_QUEUE, "released"), 1.0);
        test:assertEquals(inflight(OBS_IMMEDIATE_QUEUE, "listener"), 0.0);
        test:assertEquals(linksActive("listener"), 0.0);
    });
}

isolated int autoHandled = 0;
isolated int callerHandled = 0;
isolated int panicErrors = 0;

@test:Config {
    groups: ["observability"],
    dependsOn: [testClientEventMetrics]
}
function testListenerEventMetrics() returns error? {
    string autoUrl = check obsClient->createQueue(OBS_AUTO_QUEUE);
    string callerUrl = check obsClient->createQueue(OBS_CALLER_QUEUE);
    string panicUrl = check obsClient->createQueue(OBS_PANIC_QUEUE);
    check obsClient->purgeQueue(autoUrl);
    check obsClient->purgeQueue(callerUrl);
    check obsClient->purgeQueue(panicUrl);

    Service autoService = @ServiceConfig {queueUrl: autoUrl} service object {
        remote function onMessage(Message message) returns error? {
            lock {
                autoHandled += 1;
            }
            if message.body == "fail" {
                return error("the handler failed");
            }
        }
    };
    Service callerService = @ServiceConfig {queueUrl: callerUrl, autoDelete: false} service object {
        remote function onMessage(Message message, Caller caller) returns error? {
            if message.body != "keep" {
                check caller->delete();
            }
            lock {
                callerHandled += 1;
            }
        }
    };
    Service panicService = @ServiceConfig {queueUrl: panicUrl} service object {
        remote function onMessage(Message message) {
            panic error("the handler panicked on " + (message.body ?: ""));
        }

        remote function onError(Error err) {
            if err.message().includes("panicked") {
                lock {
                    panicErrors += 1;
                }
            }
        }
    };

    Listener obsListener = check new (obsConnection, {pollInterval: 0.1, waitTime: 1});
    check obsListener.attach(autoService);
    check obsListener.attach(callerService);
    check obsListener.attach(panicService);
    test:assertEquals(linksActive("listener"), 0.0, "a listener that has not polled yet has no link");
    return withListener(obsListener, function() returns error? {
        _ = check obsClient->sendMessage(autoUrl, "a1");
        _ = check obsClient->sendMessage(autoUrl, "a2");
        _ = check obsClient->sendMessage(autoUrl, "fail");
        _ = check obsClient->sendMessage(callerUrl, "c1");
        _ = check obsClient->sendMessage(callerUrl, "c2");
        _ = check obsClient->sendMessage(callerUrl, "keep");
        _ = check obsClient->sendMessage(panicUrl, "p1");

        boolean done = waitUntil(function() returns boolean {
            lock {
                if autoHandled < 3 {
                    return false;
                }
            }
            lock {
                if callerHandled < 3 {
                    return false;
                }
            }
            lock {
                return panicErrors >= 1;
            }
        });
        test:assertTrue(done, "the listener did not handle every message in time");
        // A settlement is counted before the in-flight gauge goes down, so wait for both
        test:assertTrue(waitUntil(() => listenerSettled(OBS_AUTO_QUEUE, "accepted") >= 3.0
            && inflight(OBS_AUTO_QUEUE, "listener") == 0.0
            && listenerSettled(OBS_CALLER_QUEUE, "accepted") >= 2.0
            && inflight(OBS_CALLER_QUEUE, "listener") == 1.0));

        map<string> auto = {"type": "listener", "destination.template": OBS_AUTO_QUEUE};
        test:assertEquals(eventTotal(merged(auto, {"event.stage": "received", "event.outcome": "success",
            "handler.name": "none"})), 3.0);
        // The listener deletes a message whose handler returned an error, as it did before observability
        test:assertEquals(listenerSettled(OBS_AUTO_QUEUE, "accepted"), 3.0);
        test:assertEquals(listenerSettled(OBS_CALLER_QUEUE, "accepted"), 2.0);
        test:assertEquals(inflight(OBS_AUTO_QUEUE, "listener"), 0.0);
        test:assertEquals(inflight(OBS_CALLER_QUEUE, "listener"), 1.0);
        test:assertEquals(inflight(OBS_PANIC_QUEUE, "listener"), 1.0);
        test:assertEquals(linksActive("listener"), 1.0);

        observe:Metric[] polls = metricsOf("event_internal_operation_duration_seconds",
            {"type": "listener", "operation.type": "poll", "error.type": "none"});
        test:assertTrue(polls.length() >= 3, "every queue's poll is timed");
        observe:Metric[] settles = metricsOf("event_internal_operation_duration_seconds",
            merged(auto, {"operation.type": "settle", "error.type": "none"}));
        test:assertEquals(settles.length(), 1);

        observe:Metric[] handlers = from observe:Metric metric in observe:getAllMetrics()
            where metric.name == "requests_total" && metric.tags["module"] == "aws.sqs"
                && metric.tags["type"] == "listener"
            select metric;
        test:assertTrue(handlers.length() > 0, "the runtime's handler metrics have no aws.sqs identity tags");

        check obsListener.gracefulStop();

        // Messages still unsettled when the listener stops go back to the queue, and nothing stays in flight
        test:assertEquals(listenerSettled(OBS_CALLER_QUEUE, "released"), 1.0);
        test:assertEquals(listenerSettled(OBS_PANIC_QUEUE, "released"), 1.0);
        test:assertEquals(inflight(OBS_CALLER_QUEUE, "listener"), 0.0);
        test:assertEquals(inflight(OBS_PANIC_QUEUE, "listener"), 0.0);
        test:assertEquals(linksActive("listener"), 0.0);
        test:assertEquals(mockQueueDepth(OBS_AUTO_QUEUE), 0);
        test:assertEquals(mockQueueDepth(OBS_CALLER_QUEUE), 1);
    });
}

isolated int undeletableReceived = 0;
isolated int undeletableErrors = 0;
isolated int callerDeleteErrors = 0;

@test:Config {
    groups: ["observability"],
    dependsOn: [testListenerEventMetrics]
}
function testFailedDeletesReleaseMessages() returns error? {
    string autoUrl = check obsClient->createQueue(OBS_UNDELETABLE_QUEUE);
    string callerUrl = check obsClient->createQueue(OBS_CALLER_UNDELETABLE_QUEUE);
    check obsClient->purgeQueue(autoUrl);
    check obsClient->purgeQueue(callerUrl);
    Service autoService = @ServiceConfig {queueUrl: autoUrl} service object {
        remote function onMessage(Message message) {
            if message.body == MOCK_UNDELETABLE_BODY {
                lock {
                    undeletableReceived += 1;
                }
            }
        }

        remote function onError(Error err) {
            if err.message().startsWith("Failed to acknowledge") {
                lock {
                    undeletableErrors += 1;
                }
            }
        }
    };
    Service callerService = @ServiceConfig {queueUrl: callerUrl, autoDelete: false} service object {
        remote function onMessage(Message message, Caller caller) {
            Error? deleted = caller->delete();
            if deleted is Error && message.body == MOCK_UNDELETABLE_BODY {
                lock {
                    callerDeleteErrors += 1;
                }
            }
        }
    };
    Listener failingListener = check new (obsConnection, {pollInterval: 0.1, waitTime: 1});
    check failingListener.attach(autoService);
    check failingListener.attach(callerService);
    check withListener(failingListener, function() returns error? {
        _ = check obsClient->sendMessage(autoUrl, MOCK_UNDELETABLE_BODY);
        _ = check obsClient->sendMessage(callerUrl, MOCK_UNDELETABLE_BODY);
        test:assertTrue(waitUntil(function() returns boolean {
            lock {
                if undeletableErrors < 1 {
                    return false;
                }
            }
            lock {
                return callerDeleteErrors >= 1;
            }
        }), "the failed deletes were not reported in time");
    });
    lock {
        test:assertEquals(undeletableReceived, 1);
    }

    // SQS delivers a message again when its receipt handle is no longer valid: released, and counted only once
    foreach string queue in [OBS_UNDELETABLE_QUEUE, OBS_CALLER_UNDELETABLE_QUEUE] {
        map<string> released = {"type": "listener", "destination.template": queue, "event.stage": "settled",
            "event.outcome": "released"};
        test:assertEquals(eventTotal(merged(released, {"event.outcome_reason": "lock_lost"})), 1.0);
        test:assertEquals(eventTotal(released), 1.0, "a message released on lock loss was counted again on stop");
        test:assertEquals(listenerSettled(queue, "accepted"), 0.0);
        test:assertEquals(inflight(queue, "listener"), 0.0);
    }
    observe:Metric[] failedSettles = metricsOf("event_internal_operation_duration_seconds",
        {"type": "listener", "destination.template": OBS_UNDELETABLE_QUEUE, "operation.type": "settle",
        "error.type": "ReceiptHandleIsInvalidException"});
    test:assertEquals(failedSettles.length(), 1);
}

@test:Config {
    groups: ["observability"],
    dependsOn: [testListenerEventMetrics]
}
function testPollFailureStopsListener() returns error? {
    Service missingService = @ServiceConfig {queueUrl: mockUrlOf(OBS_NEVER_CREATED_QUEUE)} service object {
        remote function onMessage(Message message) {
            // The queue does not exist, so no message can arrive
            panic error("unexpected message: " + (message.body ?: ""));
        }
    };
    Listener missingListener = check new (obsConnection, {pollInterval: 0.1, waitTime: 1});
    check missingListener.attach(missingService);
    check withListener(missingListener, function() returns error? {
        // The listener stops itself when its queue does not exist, as it did before observability
        test:assertTrue(waitUntil(function() returns boolean {
            boolean|Error live = isLive(missingListener);
            return live is boolean && !live;
        }), "the listener did not stop");
    });
    // An error answer shows SQS was reached, so the link went up, and it is closed once the listener stops
    test:assertTrue(waitUntil(() => linksActive("listener") == 0.0), "the stopped listener still has a link");
    observe:Metric[] failedPolls = metricsOf("event_internal_operation_duration_seconds",
        {"type": "listener", "destination.template": OBS_NEVER_CREATED_QUEUE, "operation.type": "poll",
        "error.type": "QueueDoesNotExistException"});
    test:assertEquals(failedPolls.length(), 1);
}

@test:Config {
    groups: ["observability"],
    dependsOn: [testListenerEventMetrics, testRequestedTraceAttributesReachApplication, testUserTraceparentIsKept,
        testClientSendFailure, testRuntimeClientMetricsCarryIdentity, testQueueOperationsAreTagged,
        testClientFailuresAreRecorded, testVisibilityChangeKeepsMessageInFlight,
        testImmediateStopReleasesUnsettledMessages, testFailedDeletesReleaseMessages, testPollFailureStopsListener]
}
function testEventMetricTagSets() {
    string[] eventTotalTags = [...IDENTITY_TAGS, "destination.template", "destination.kind", "consumer.group",
        "destination.partition", "event.stage", "event.outcome", "event.outcome_reason", "handler.name",
        "event.type", "event.backfill"];
    assertTagSet("event_total", eventTotalTags);
    assertTagSet("event_bytes_transferred_total", [...IDENTITY_TAGS, "destination.template", "destination.kind",
        "direction"]);
    assertTagSet("event_internal_operation_duration_seconds", [...IDENTITY_TAGS, "destination.template",
        "destination.kind", "operation.type", "error.type"]);
    assertTagSet("event_inprogress", [...IDENTITY_TAGS, "destination.template", "destination.kind",
        "consumer.group", "destination.partition", "inprogress.kind"]);
    assertTagSet("event_links_active", [...IDENTITY_TAGS, "link.kind", "destination.template"]);

    foreach observe:Metric metric in observe:getAllMetrics() {
        if metric.name.startsWith("event_") && metric.tags["module"] == "aws.sqs" {
            foreach string tag in EVENT_SCOPED_TAGS {
                test:assertFalse(metric.tags.hasKey(tag), string `${metric.name} carries the event tag ${tag}`);
            }
        }
    }
}

// --- Spans -----------------------------------------------------------------------------------------------------

isolated int spanHandled = 0;

@test:Config {
    groups: ["observability-spans"],
    dependsOn: [testEventMetricTagSets]
}
function testHandlerSpansOnEveryDelivery() returns error? {
    string queueUrl = check obsClient->createQueue(OBS_SPAN_QUEUE);
    check obsClient->purgeQueue(queueUrl);
    Service spanService = @ServiceConfig {queueUrl} service object {
        remote function onMessage(Message message) {
            if (message.body ?: "").startsWith("s") {
                lock {
                    spanHandled += 1;
                }
            }
        }
    };
    Listener spanListener = check new (obsConnection, {pollInterval: 0.1, waitTime: 1});
    check spanListener.attach(spanService);
    string[] messageIds = [];
    check withListener(spanListener, function() returns error? {
        foreach string body in ["s1", "s2", "s3"] {
            SendMessageResponse sent = check obsClient->sendMessage(queueUrl, body);
            messageIds.push(sent.messageId);
        }
        test:assertTrue(waitUntil(function() returns boolean {
            lock {
                return spanHandled >= 3;
            }
        }), "the listener did not handle every message in time");
        test:assertTrue(waitUntil(() => listenerSettled(OBS_SPAN_QUEUE, "accepted") >= 3.0));
    });

    // The auto-delete span finishes after the settlement is counted, so wait for the spans themselves
    test:assertTrue(waitUntil(function() returns boolean {
        foreach string messageId in messageIds {
            if !hasSpan("ballerinax/aws.sqs/Listener:delete", {"event.id": messageId})
                    || !hasSpan("onMessage", {"event.id": messageId}) {
                return false;
            }
        }
        return true;
    }), "the handler and auto-delete spans did not finish in time");
    mockextension:Span[] spans = finishedSpans();
    // Every delivery, not only the first, gets a handler span tagged by the connector. The mock tracer propagates
    // no context, so that the handler span is the publisher's child is checked against a real tracer instead.
    foreach string messageId in messageIds {
        mockextension:Span send = check spanOf(spans, "sendMessage", {"event.id": messageId});
        mockextension:Span handler = check spanOf(spans, "onMessage", {"event.id": messageId});
        test:assertEquals(handler.tags["module"], "aws.sqs");
        test:assertEquals(handler.tags["type"], "listener");
        test:assertEquals(handler.tags["destination.template"], OBS_SPAN_QUEUE);
        test:assertEquals(handler.tags["event.size"], "2");
        test:assertEquals(handler.tags["handler.name"], "onMessage");
        test:assertEquals(handler.tags["destination.name"], OBS_SPAN_QUEUE);
        test:assertEquals(handler.tags["server.address"], MOCK_HOST);
        test:assertEquals(send.tags["destination.name"], OBS_SPAN_QUEUE);
        test:assertEquals(send.tags["server.port"], MOCK_PORT);
        test:assertEquals(send.tags["event.type"], "message");
        test:assertEquals(send.tags["event.size"], "2");

        mockextension:Span autoDelete = check spanOf(spans, "ballerinax/aws.sqs/Listener:delete",
            {"event.id": messageId});
        test:assertEquals(autoDelete.parentId, handler.spanId, "the auto-delete span is not the handler's child");
        test:assertEquals(autoDelete.traceId, handler.traceId);
        test:assertEquals(autoDelete.tags["destination.name"], OBS_SPAN_QUEUE);
        test:assertEquals(autoDelete.tags["event.stage"], "settled");
        test:assertEquals(autoDelete.tags["event.outcome"], "accepted");
    }
}

isolated int spanCallerHandled = 0;

@test:Config {
    groups: ["observability-spans"],
    dependsOn: [testHandlerSpansOnEveryDelivery]
}
function testSettlementAndReceiveSpans() returns error? {
    string queueUrl = check obsClient->createQueue(OBS_SPAN_CALLER_QUEUE);
    check obsClient->purgeQueue(queueUrl);
    Service callerService = @ServiceConfig {queueUrl, autoDelete: false} service object {
        remote function onMessage(Message message, Caller caller) returns error? {
            check caller->delete();
            if message.body == "settle me" {
                lock {
                    spanCallerHandled += 1;
                }
            }
        }
    };
    Listener callerListener = check new (obsConnection, {pollInterval: 0.1, waitTime: 1});
    check callerListener.attach(callerService);
    string[] listenerMessageIds = [];
    check withListener(callerListener, function() returns error? {
        SendMessageResponse sent = check obsClient->sendMessage(queueUrl, "settle me");
        listenerMessageIds.push(sent.messageId);
        test:assertTrue(waitUntil(function() returns boolean {
            lock {
                return spanCallerHandled >= 1;
            }
        }), "the listener did not handle the message in time");
    });
    string viaListenerId = listenerMessageIds[0];

    // A client receive and delete, outside any listener
    SendMessageResponse viaClient = check obsClient->sendMessage(queueUrl, "receive me");
    Message[] received = check obsClient->receiveMessage(queueUrl, visibilityTimeout = 30);
    test:assertEquals(received.length(), 1);
    check obsClient->deleteMessage(queueUrl, received[0].receiptHandle ?: "");

    // A batch receive and a batch delete of messages that are all still tracked
    SendMessageBatchResponse sent = check obsClient->sendMessageBatch(queueUrl, [
        {id: "1", body: "batch one"},
        {id: "2", body: "batch two"}
    ]);
    test:assertEquals(sent.successful.length(), 2);
    Message[] batch = check obsClient->receiveMessage(queueUrl, maxNumberOfMessages = 10, visibilityTimeout = 30);
    test:assertEquals(batch.length(), 2);
    DeleteMessageBatchResponse deleted = check obsClient->deleteMessageBatch(queueUrl, [
        {id: "1", receiptHandle: batch[0].receiptHandle ?: ""},
        {id: "2", receiptHandle: batch[1].receiptHandle ?: ""}
    ]);
    test:assertEquals(deleted.successful.length(), 2);

    // A delete SQS rejects because the receipt handle no longer holds the message
    SendMessageResponse undeletable = check obsClient->sendMessage(queueUrl, MOCK_UNDELETABLE_BODY);
    Message[] lost = check obsClient->receiveMessage(queueUrl, visibilityTimeout = 30);
    test:assertEquals(lost.length(), 1);
    Error? failedDelete = obsClient->deleteMessage(queueUrl, lost[0].receiptHandle ?: "");
    test:assertTrue(failedDelete is Error);

    // The handler span finishes after the handler counted the message, so wait for the listener's spans themselves
    test:assertTrue(waitUntil(() => hasSpan("onMessage", {"event.id": viaListenerId})
        && hasSpan("Caller", {"event.id": viaListenerId, "event.stage": "settled"})),
        "the handler and Caller spans did not finish in time");
    mockextension:Span[] spans = finishedSpans();
    mockextension:Span handler = check spanOf(spans, "onMessage", {"event.id": viaListenerId});
    mockextension:Span callerDelete = check spanOf(spans, "Caller", {"event.id": viaListenerId,
        "event.stage": "settled", "event.outcome": "accepted"});
    test:assertEquals(callerDelete.parentId, handler.spanId, "the Caller delete span is not the handler's child");
    test:assertEquals(callerDelete.traceId, handler.traceId);
    test:assertEquals(callerDelete.tags["module"], "aws.sqs");
    test:assertEquals(callerDelete.tags["type"], "listener");

    mockextension:Span receive = check spanOf(spans, "receiveMessage", {"event.id": viaClient.messageId});
    test:assertEquals(receive.tags["type"], "client");
    test:assertEquals(receive.tags["destination.name"], OBS_SPAN_CALLER_QUEUE);
    test:assertEquals(receive.tags["event.size"], "10");
    mockextension:Span clientDelete = check spanOf(spans, "deleteMessage", {"event.id": viaClient.messageId});
    test:assertEquals(clientDelete.tags["event.stage"], "settled");
    test:assertEquals(clientDelete.tags["event.outcome"], "accepted");
    test:assertEquals(clientDelete.tags["destination.template"], OBS_SPAN_CALLER_QUEUE);

    mockextension:Span batchSend = check spanOf(spans, "sendMessageBatch", {"event.batch_size": "2",
        "destination.name": OBS_SPAN_CALLER_QUEUE});
    test:assertFalse(batchSend.tags.hasKey("event.id"), "a batch send is not tagged with one message");
    mockextension:Span batchReceive = check spanOf(spans, "receiveMessage", {"event.batch_size": "2",
        "destination.name": OBS_SPAN_CALLER_QUEUE});
    test:assertFalse(batchReceive.tags.hasKey("event.id"), "a batch receive is not tagged with one message");
    mockextension:Span batchDelete = check spanOf(spans, "deleteMessageBatch", {"event.batch_size": "2",
        "destination.name": OBS_SPAN_CALLER_QUEUE});
    test:assertEquals(batchDelete.tags["event.stage"], "settled");
    test:assertEquals(batchDelete.tags["event.outcome"], "accepted");

    // The span of the failed delete reports what happened: released because the lock was lost, not accepted
    mockextension:Span lostDelete = check spanOf(spans, "deleteMessage", {"event.id": undeletable.messageId});
    test:assertEquals(lostDelete.tags["event.outcome"], "released");
    test:assertEquals(lostDelete.tags["event.outcome_reason"], "lock_lost");
}

// --- Helpers ---------------------------------------------------------------------------------------------------

// Starts a listener, runs the body and stops the listener whatever the body did, so that a failed send or assertion
// does not leave it polling and holding a link in the shared metrics. Stopping a stopped listener does nothing, so
// the body may stop it itself to assert what stopping does.
function withListener(Listener 'listener, function () returns error? body) returns error? {
    check 'listener.'start();
    error? result = trap body();
    error? stopped = 'listener.gracefulStop();
    check result;
    return stopped;
}

function metricsOf(string name, map<string> filter) returns observe:Metric[] {
    return from observe:Metric metric in observe:getAllMetrics()
        where metric.name == name && matches(metric.tags, filter)
        select metric;
}

function metricSum(string name, map<string> filter) returns float {
    float sum = 0.0;
    foreach observe:Metric metric in metricsOf(name, filter) {
        int|float value = metric.value;
        sum += value is int ? <float>value : value;
    }
    return sum;
}

function eventTotal(map<string> filter) returns float => metricSum("event_total", filter);

function listenerSettled(string queue, string outcome) returns float => eventTotal({"type": "listener",
    "destination.template": queue, "event.stage": "settled", "event.outcome": outcome, "handler.name": "onMessage"});

function inflight(string queue, string 'type) returns float => metricSum("event_inprogress", {"type": 'type,
    "destination.template": queue, "inprogress.kind": "inflight"});

function linksActive(string 'type) returns float => metricSum("event_links_active", {"type": 'type,
    "server.address": MOCK_HOST, "server.port": MOCK_PORT});

function merged(map<string> base, map<string> extra) returns map<string> {
    map<string> result = base.clone();
    foreach [string, string] [key, value] in extra.entries() {
        result[key] = value;
    }
    return result;
}

function matches(map<string> tags, map<string> filter) returns boolean {
    foreach [string, string] [key, value] in filter.entries() {
        if tags[key] != value {
            return false;
        }
    }
    return true;
}

function assertTagSet(string name, string[] expected) {
    observe:Metric[] series = metricsOf(name, {"module": "aws.sqs"});
    test:assertTrue(series.length() > 0, string `no ${name} series was recorded`);
    string[] sortedExpected = expected.sort();
    foreach observe:Metric metric in series {
        test:assertEquals(metric.tags.keys().sort(), sortedExpected, string `unexpected tags on ${name}`);
    }
}

function waitUntil(function () returns boolean condition, decimal timeoutSeconds = 20) returns boolean {
    decimal deadline = time:monotonicNow() + timeoutSeconds;
    while time:monotonicNow() < deadline {
        if condition() {
            return true;
        }
        runtime:sleep(0.1);
    }
    return condition();
}

function finishedSpans() returns mockextension:Span[] {
    mockextension:Span[] spans = [];
    foreach string serviceName in SPAN_SERVICE_NAMES {
        spans.push(...mockextension:getFinishedSpans(serviceName));
    }
    // The handler spans of the anonymous services of these tests, named in the order the services were created
    foreach int i in 0 ..< 20 {
        spans.push(...mockextension:getFinishedSpans(string `ballerinax_aws.sqs_svc_${i}`));
    }
    return spans;
}

function hasSpan(string operation, map<string> tags) returns boolean =>
    spanOf(finishedSpans(), operation, tags) is mockextension:Span;

// Returns the span whose operation name contains `operation` and whose tags include every given tag
function spanOf(mockextension:Span[] spans, string operation, map<string> tags) returns mockextension:Span|error {
    foreach mockextension:Span span in spans {
        if span.operationName.includes(operation) && matches(span.tags, tags) {
            return span;
        }
    }
    string[] names = from mockextension:Span span in spans select span.operationName;
    return error(string `no ${operation} span with tags ${tags.toString()}; spans: ${names.toString()}`);
}
