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

import io.ballerina.runtime.observability.ObservabilityConstants;
import org.testng.Assert;
import org.testng.annotations.Test;
import software.amazon.awssdk.awscore.exception.AwsErrorDetails;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.core.exception.ApiCallTimeoutException;
import software.amazon.awssdk.core.exception.SdkClientException;
import software.amazon.awssdk.services.sqs.model.BatchResultErrorEntry;
import software.amazon.awssdk.services.sqs.model.Message;
import software.amazon.awssdk.services.sqs.model.MessageAttributeValue;
import software.amazon.awssdk.services.sqs.model.MessageNotInflightException;
import software.amazon.awssdk.services.sqs.model.QueueDoesNotExistException;
import software.amazon.awssdk.services.sqs.model.ReceiptHandleIsInvalidException;
import software.amazon.awssdk.services.sqs.model.ReceiveMessageRequest;
import software.amazon.awssdk.services.sqs.model.SendMessageBatchRequest;
import software.amazon.awssdk.services.sqs.model.SendMessageBatchRequestEntry;
import software.amazon.awssdk.services.sqs.model.SendMessageBatchResponse;
import software.amazon.awssdk.services.sqs.model.SendMessageBatchResultEntry;
import software.amazon.awssdk.services.sqs.model.SendMessageRequest;
import software.amazon.awssdk.services.sqs.model.SendMessageResponse;
import software.amazon.awssdk.services.sqs.model.SqsException;

import java.io.IOException;
import java.net.ConnectException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Unit tests of the Amazon SQS observability helpers that do not need a running Ballerina program.
 */
public class SqsObservabilityTest {

    private static final String TRACEPARENT = "00-0af7651916cd43dd8448eb211c80319c-b7ad6b7169203331-01";
    private static final String OTHER_TRACEPARENT = "00-0af7651916cd43dd8448eb211c80319c-00f067aa0ba902b7-01";

    // --- Destination and server -------------------------------------------------------------------------------

    @Test
    public void testQueueNameOfUrl() {
        Assert.assertEquals(SqsEventObserver.queueNameOf("https://sqs.us-east-2.amazonaws.com/123456789012/orders"),
                "orders");
        Assert.assertEquals(SqsEventObserver.queueNameOf("https://sqs.us-east-2.amazonaws.com/123456789012/q.fifo/"),
                "q.fifo");
        Assert.assertEquals(SqsEventObserver.queueNameOf("http://localhost:4566/000000000000/q1?x=1"), "q1");
        Assert.assertEquals(SqsEventObserver.queueNameOf("plain-name"), "plain-name");
    }

    @Test
    public void testQueueNameOfArn() {
        Assert.assertEquals(SqsEventObserver.queueNameOf("arn:aws:sqs:us-east-2:123456789012:dlq"), "dlq");
        Assert.assertEquals(SqsEventObserver.queueNameOf("arn:aws:sqs:us-east-2:123456789012:"), "none");
    }

    @Test
    public void testQueueNameOfMissing() {
        Assert.assertEquals(SqsEventObserver.queueNameOf(null), "none");
        Assert.assertEquals(SqsEventObserver.queueNameOf("  "), "none");
        Assert.assertEquals(SqsEventObserver.queueNameOf("https://host/"), "host");
    }

    @Test
    public void testParseServer() {
        Assert.assertEquals(SqsEventObserver.parseServer("https://SQS.us-east-2.amazonaws.com"),
                new String[]{"sqs.us-east-2.amazonaws.com", "443"});
        Assert.assertEquals(SqsEventObserver.parseServer("http://localhost:4566"),
                new String[]{"localhost", "4566"});
        Assert.assertEquals(SqsEventObserver.parseServer("http://localhost"), new String[]{"localhost", "80"});
        Assert.assertEquals(SqsEventObserver.parseServer("vpce-1.sqs.us-east-1.vpce.amazonaws.com"),
                new String[]{"vpce-1.sqs.us-east-1.vpce.amazonaws.com", "443"});
        Assert.assertEquals(SqsEventObserver.parseServer("http://[::1]:9324/queue"), new String[]{"::1", "9324"});
    }

    @Test
    public void testParseServerDropsCredentials() {
        String[] server = SqsEventObserver.parseServer("https://user:secret@sqs.example.com:8443/path?token=abc");
        Assert.assertEquals(server, new String[]{"sqs.example.com", "8443"});
    }

    @Test
    public void testParseServerInvalid() {
        Assert.assertEquals(SqsEventObserver.parseServer(null), new String[]{"none", "none"});
        Assert.assertEquals(SqsEventObserver.parseServer(""), new String[]{"none", "none"});
        Assert.assertEquals(SqsEventObserver.parseServer("http://"), new String[]{"none", "none"});
        Assert.assertEquals(SqsEventObserver.parseServer("http://bad host"), new String[]{"none", "none"});
    }

    @Test
    public void testResolveServer() {
        Assert.assertEquals(SqsEventObserver.resolveServer("us-east-2", null, false, false),
                new String[]{"sqs.us-east-2.amazonaws.com", "443"});
        Assert.assertTrue(SqsEventObserver.resolveServer("us-east-2", null, true, false)[0].contains("fips"));
        Assert.assertTrue(SqsEventObserver.resolveServer("us-east-2", null, false, true)[0].endsWith("api.aws"));
        Assert.assertEquals(SqsEventObserver.resolveServer("us-east-2", "http://localhost:9324", false, false),
                new String[]{"localhost", "9324"});
        Assert.assertEquals(SqsEventObserver.resolveServer(null, null, false, false),
                new String[]{"none", "none"});
    }

    // --- Trace context propagation ----------------------------------------------------------------------------

    @Test
    public void testWithTraceContextAddsAttributes() {
        Map<String, String> trace = Map.of("traceparent", TRACEPARENT, "tracestate", "k=v", "baggage", "b=1");
        Map<String, MessageAttributeValue> result = withTraceContext(trace, null);
        Assert.assertEquals(result.size(), 3);
        Assert.assertEquals(result.get("traceparent").stringValue(), TRACEPARENT);
        Assert.assertEquals(result.get("traceparent").dataType(), "String");
        Assert.assertEquals(result.get("tracestate").stringValue(), "k=v");
        Assert.assertEquals(result.get("baggage").stringValue(), "b=1");
    }

    @Test
    public void testWithTraceContextKeepsUserAttributes() {
        Map<String, MessageAttributeValue> attributes = new HashMap<>();
        attributes.put("orderId", stringAttribute("42"));
        Map<String, MessageAttributeValue> result = withTraceContext(
                Map.of("traceparent", TRACEPARENT), attributes);
        Assert.assertEquals(result.size(), 2);
        Assert.assertEquals(result.get("orderId").stringValue(), "42");
        Assert.assertEquals(attributes.size(), 1, "the application's map must not change");
    }

    @Test
    public void testUserTraceparentWins() {
        Map<String, MessageAttributeValue> attributes = Map.of("traceparent", stringAttribute(OTHER_TRACEPARENT));
        Map<String, MessageAttributeValue> result = withTraceContext(
                Map.of("traceparent", TRACEPARENT, "tracestate", "k=v"), attributes);
        Assert.assertSame(result, attributes);
    }

    @Test
    public void testUserTracestateWins() {
        Map<String, MessageAttributeValue> attributes = Map.of("tracestate", stringAttribute("mine=1"));
        Map<String, MessageAttributeValue> result = withTraceContext(
                Map.of("traceparent", TRACEPARENT, "tracestate", "k=v"), attributes);
        Assert.assertEquals(result.get("tracestate").stringValue(), "mine=1");
        Assert.assertEquals(result.get("traceparent").stringValue(), TRACEPARENT);
    }

    @Test
    public void testWithTraceContextRespectsAttributeLimit() {
        Map<String, MessageAttributeValue> nine = new LinkedHashMap<>();
        for (int i = 0; i < 9; i++) {
            nine.put("a" + i, stringAttribute("v"));
        }
        Map<String, MessageAttributeValue> result = withTraceContext(
                Map.of("traceparent", TRACEPARENT, "tracestate", "k=v", "baggage", "b=1"), nine);
        Assert.assertEquals(result.size(), 10);
        Assert.assertTrue(result.containsKey("traceparent"), "the traceparent goes first");
        Assert.assertFalse(result.containsKey("tracestate"));

        Map<String, MessageAttributeValue> ten = new LinkedHashMap<>(nine);
        ten.put("a9", stringAttribute("v"));
        Assert.assertSame(withTraceContext(Map.of("traceparent", TRACEPARENT), ten), ten);
    }

    @Test
    public void testWithTraceContextWithoutTraceparent() {
        Map<String, MessageAttributeValue> attributes = Map.of();
        Assert.assertSame(withTraceContext(Map.of("tracestate", "k=v"), attributes), attributes);
        Assert.assertSame(withTraceContext(Map.of("traceparent", " "), attributes), attributes);
        Assert.assertSame(withTraceContext(null, attributes), attributes);
        Map<String, MessageAttributeValue> result = withTraceContext(
                Map.of("traceparent", TRACEPARENT, "tracestate", ""), null);
        Assert.assertEquals(result.keySet(), java.util.Set.of("traceparent"), "blank values are not sent");
    }

    @Test
    public void testInjectWithoutObservedCall() {
        SendMessageRequest request = SendMessageRequest.builder().queueUrl("q").messageBody("b").build();
        Assert.assertSame(SqsTracingUtil.injectTraceContext(null, request), request);
        SendMessageBatchRequest batch = SendMessageBatchRequest.builder().queueUrl("q")
                .entries(SendMessageBatchRequestEntry.builder().id("1").messageBody("b").build()).build();
        Assert.assertSame(SqsTracingUtil.injectTraceContext(null, batch), batch);
    }

    @Test
    public void testTraceContextOfMessage() {
        Message message = Message.builder().messageAttributes(Map.of(
                "traceparent", stringAttribute(TRACEPARENT),
                "tracestate", stringAttribute("k=v"),
                "orderId", stringAttribute("1"))).build();
        Map<String, String> trace = SqsTracingUtil.traceContextOf(message);
        Assert.assertEquals(trace, Map.of("traceparent", TRACEPARENT, "tracestate", "k=v"));
    }

    @Test
    public void testTraceContextOfBinaryAttribute() {
        Message message = Message.builder().messageAttributes(Map.of("traceparent", MessageAttributeValue.builder()
                .dataType("Binary").binaryValue(SdkBytes.fromUtf8String(TRACEPARENT)).build())).build();
        Assert.assertEquals(SqsTracingUtil.traceContextOf(message).get("traceparent"), TRACEPARENT);
    }

    @Test
    public void testTraceContextOfMessageWithoutTraceparent() {
        Assert.assertTrue(SqsTracingUtil.traceContextOf(null).isEmpty());
        Assert.assertTrue(SqsTracingUtil.traceContextOf(Message.builder().build()).isEmpty());
        Message onlyState = Message.builder().messageAttributes(Map.of("tracestate", stringAttribute("k=v")))
                .build();
        Assert.assertTrue(SqsTracingUtil.traceContextOf(onlyState).isEmpty());
        Message empty = Message.builder().messageAttributes(Map.of("traceparent",
                MessageAttributeValue.builder().dataType("String").build())).build();
        Assert.assertTrue(SqsTracingUtil.traceContextOf(empty).isEmpty());
    }

    // --- Receiving the trace context without changing what the application gets ------------------------------

    @Test
    public void testAddedTraceAttributes() {
        Assert.assertEquals(SqsTracingUtil.addedTraceAttributes(null),
                List.of("traceparent", "tracestate", "baggage"));
        Assert.assertTrue(SqsTracingUtil.addedTraceAttributes(List.of("All")).isEmpty());
        Assert.assertTrue(SqsTracingUtil.addedTraceAttributes(List.of(".*")).isEmpty());
        Assert.assertEquals(SqsTracingUtil.addedTraceAttributes(List.of("traceparent", "orderId")),
                List.of("tracestate", "baggage"));
        // SQS matches a prefix up to its dot, so trace.* does not cover traceparent
        Assert.assertEquals(SqsTracingUtil.addedTraceAttributes(List.of("trace.*")),
                List.of("traceparent", "tracestate", "baggage"));
        // Attribute names are case-sensitive: ALL is an ordinary name, not the All wildcard
        Assert.assertEquals(SqsTracingUtil.addedTraceAttributes(List.of("ALL", "baggage")),
                List.of("traceparent", "tracestate"));
    }

    @Test
    public void testWithTraceAttributeNamesWhenTracingIsOff() {
        ReceiveMessageRequest request = ReceiveMessageRequest.builder().queueUrl("q").build();
        Assert.assertSame(SqsTracingUtil.withTraceAttributeNames(request), request);
    }

    @Test
    public void testWithoutAddedAttributes() {
        Message message = Message.builder().messageId("m1").md5OfMessageAttributes("abc")
                .messageAttributes(Map.of("traceparent", stringAttribute(TRACEPARENT),
                        "orderId", stringAttribute("1"))).build();
        Message stripped = SqsTracingUtil.withoutAddedAttributes(message, List.of("traceparent", "tracestate"));
        Assert.assertEquals(stripped.messageAttributes().keySet(), java.util.Set.of("orderId"));
        // The digest covers only the attributes the application gets, as the SDK computes it
        Assert.assertEquals(stripped.md5OfMessageAttributes(), sdkAttributesMd5(stripped.messageAttributes()));
        Assert.assertEquals(stripped.messageId(), "m1");
    }

    @Test
    public void testWithoutAddedAttributesKeepsMissingDigest() {
        Message message = Message.builder().messageAttributes(Map.of("traceparent", stringAttribute(TRACEPARENT),
                "orderId", stringAttribute("1"))).build();
        Assert.assertNull(SqsTracingUtil.withoutAddedAttributes(message, List.of("traceparent"))
                .md5OfMessageAttributes());
    }

    @Test
    public void testAttributesMd5MatchesSdk() throws Exception {
        Map<String, MessageAttributeValue> attributes = new LinkedHashMap<>();
        attributes.put("orderId", stringAttribute("42"));
        attributes.put("amount", MessageAttributeValue.builder().dataType("Number").stringValue("10.5").build());
        attributes.put("blob", MessageAttributeValue.builder().dataType("Binary")
                .binaryValue(SdkBytes.fromUtf8String("bytes")).build());
        attributes.put("ünïcode", stringAttribute("välue"));
        Assert.assertEquals(SqsTracingUtil.attributesMd5(attributes), sdkAttributesMd5(attributes));
        Assert.assertNull(SqsTracingUtil.attributesMd5(Map.of()));
        Assert.assertNull(SqsTracingUtil.attributesMd5(null));
    }

    // --- Message size limit -------------------------------------------------------------------------------------

    @Test
    public void testMessageSize() {
        Assert.assertEquals(SqsTracingUtil.messageSize("abc", null), 3);
        // name + data type + value
        Assert.assertEquals(SqsTracingUtil.messageSize("", Map.of("k", stringAttribute("vv"))), 1 + 6 + 2);
        Assert.assertEquals(SqsTracingUtil.messageSize(null, Map.of("b", MessageAttributeValue.builder()
                .dataType("Binary").binaryValue(SdkBytes.fromByteArray(new byte[5])).build())), 1 + 6 + 5);
    }

    @Test
    public void testNoTraceContextWhenMessageIsFull() {
        Map<String, String> trace = Map.of("traceparent", TRACEPARENT, "tracestate", "k=v");
        long traceparentCost = "traceparent".length() + "String".length() + TRACEPARENT.length();
        Assert.assertNull(SqsTracingUtil.withTraceContext(trace, null, traceparentCost - 1));
        Map<String, MessageAttributeValue> onlyParent = SqsTracingUtil.withTraceContext(trace, null,
                traceparentCost);
        Assert.assertEquals(onlyParent.keySet(), java.util.Set.of("traceparent"));
    }

    @Test
    public void testInjectSkipsMessageAtSizeLimit() {
        // Without an observed call there is nothing to inject; the size check itself is covered below
        String body = "x".repeat((int) SqsObservabilityConstants.MAX_MESSAGE_BYTES);
        long available = SqsObservabilityConstants.MAX_MESSAGE_BYTES - SqsTracingUtil.messageSize(body, null);
        Assert.assertEquals(available, 0);
        Assert.assertNull(SqsTracingUtil.withTraceContext(Map.of("traceparent", TRACEPARENT), null, available));
    }

    // --- Sending again without the trace context -----------------------------------------------------------------

    @Test
    public void testSendWithoutInjectionSendsOnce() {
        SendMessageRequest request = sendRequest("body", Map.of());
        List<SendMessageRequest> sent = new java.util.ArrayList<>();
        SendMessageResponse response = SqsTracingUtil.sendWithFallback(request, request, r -> {
            sent.add(r);
            return SendMessageResponse.builder().messageId("m1").md5OfMessageAttributes("broker").build();
        });
        Assert.assertEquals(sent, List.of(request));
        Assert.assertEquals(response.md5OfMessageAttributes(), "broker", "nothing injected, nothing to restore");
    }

    @Test
    public void testSendRestoresApplicationDigest() {
        SendMessageRequest original = sendRequest("body", Map.of("orderId", stringAttribute("1")));
        SendMessageRequest traced = withTrace(original);
        SendMessageResponse response = SqsTracingUtil.sendWithFallback(traced, original,
                r -> SendMessageResponse.builder().messageId("m1").md5OfMessageAttributes("over-all").build());
        Assert.assertEquals(response.md5OfMessageAttributes(), sdkAttributesMd5(original.messageAttributes()));
        SendMessageRequest bare = sendRequest("body", Map.of());
        Assert.assertNull(SqsTracingUtil.sendWithFallback(withTrace(bare), bare,
                r -> SendMessageResponse.builder().md5OfMessageAttributes("x").build()).md5OfMessageAttributes(),
                "the application sent no attributes, so it gets no digest");
    }

    @Test
    public void testSendTooLargeIsSentAgainWithoutTraceContext() {
        SendMessageRequest original = sendRequest("body", Map.of());
        SendMessageRequest traced = withTrace(original);
        List<SendMessageRequest> sent = new java.util.ArrayList<>();
        SendMessageResponse response = SqsTracingUtil.sendWithFallback(traced, original, r -> {
            sent.add(r);
            if (r == traced) {
                throw sqsError("InvalidParameterValue",
                        "One or more parameters are invalid. Reason: Message must be shorter than 1024 bytes.");
            }
            return SendMessageResponse.builder().messageId("m1").build();
        });
        Assert.assertEquals(sent, List.of(traced, original));
        Assert.assertEquals(response.messageId(), "m1");
    }

    @Test
    public void testSendOtherFailureIsNotRetried() {
        SendMessageRequest original = sendRequest("body", Map.of());
        SendMessageRequest traced = withTrace(original);
        List<SendMessageRequest> sent = new java.util.ArrayList<>();
        Assert.assertThrows(SqsException.class, () -> SqsTracingUtil.sendWithFallback(traced, original, r -> {
            sent.add(r);
            throw sqsError("AccessDenied", "no");
        }));
        Assert.assertEquals(sent.size(), 1);
    }

    @Test
    public void testBatchTooLargeIsSentAgainWithoutTraceContext() {
        SendMessageBatchRequest original = batchRequest(entry("1", "a"), entry("2", "b"));
        SendMessageBatchRequest traced = withTrace(original);
        List<SendMessageBatchRequest> sent = new java.util.ArrayList<>();
        SendMessageBatchResponse response = SqsTracingUtil.sendBatchWithFallback(traced, original, r -> {
            sent.add(r);
            if (r == traced) {
                throw sqsError("BatchRequestTooLong", "too long");
            }
            return SendMessageBatchResponse.builder().successful(success("1"), success("2")).build();
        });
        Assert.assertEquals(sent, List.of(traced, original));
        Assert.assertEquals(response.successful().size(), 2);
    }

    @Test
    public void testBatchEntriesTooLargeAreResentWithoutTraceContext() {
        SendMessageBatchRequest original = batchRequest(entry("1", "a"), entry("2", "b"), entry("3", "c"));
        SendMessageBatchRequest traced = withTrace(original);
        List<SendMessageBatchRequest> sent = new java.util.ArrayList<>();
        SendMessageBatchResponse response = SqsTracingUtil.sendBatchWithFallback(traced, original, r -> {
            sent.add(r);
            if (r == traced) {
                return SendMessageBatchResponse.builder()
                        .successful(SendMessageBatchResultEntry.builder().id("1").messageId("m1")
                                .md5OfMessageAttributes("over-all").build())
                        .failed(failure("2", "InvalidParameterValue", "Message must be shorter than 10 bytes."),
                                failure("3", "InternalError", "boom"))
                        .build();
            }
            return SendMessageBatchResponse.builder().successful(success("2")).build();
        });
        Assert.assertEquals(sent.size(), 2);
        Assert.assertEquals(sent.get(1).entries(), List.of(original.entries().get(1)),
                "only the entry rejected for size is sent again, as the application built it");
        Assert.assertEquals(response.successful().stream().map(SendMessageBatchResultEntry::id).toList(),
                List.of("1", "2"));
        Assert.assertEquals(response.failed().stream().map(BatchResultErrorEntry::id).toList(), List.of("3"));
        Assert.assertNull(response.successful().get(0).md5OfMessageAttributes(),
                "the application sent no attributes, so it gets no digest");
    }

    @Test
    public void testBatchResendFailureKeepsFirstResults() {
        SendMessageBatchRequest original = batchRequest(entry("1", "a"), entry("2", "b"));
        SendMessageBatchRequest traced = withTrace(original);
        SendMessageBatchResponse response = SqsTracingUtil.sendBatchWithFallback(traced, original, r -> {
            if (r == traced) {
                return SendMessageBatchResponse.builder().successful(success("1"))
                        .failed(failure("2", "InvalidParameterValue", "Message must be shorter than 10 bytes."))
                        .build();
            }
            throw sqsError("RequestThrottled", "slow down");
        });
        Assert.assertEquals(response.successful().stream().map(SendMessageBatchResultEntry::id).toList(),
                List.of("1"));
        Assert.assertEquals(response.failed().get(0).id(), "2");
        Assert.assertEquals(response.failed().get(0).code(), "RequestThrottled");
        Assert.assertFalse(response.failed().get(0).senderFault(), "throttling is not the sender's fault");
    }

    @Test
    public void testBatchWithoutInjectionSendsOnce() {
        SendMessageBatchRequest original = batchRequest(entry("1", "a"));
        SendMessageBatchResponse expected = SendMessageBatchResponse.builder().successful(success("1")).build();
        Assert.assertSame(SqsTracingUtil.sendBatchWithFallback(original, original, r -> expected), expected);
    }

    @Test
    public void testIsSizeRejection() {
        Assert.assertTrue(SqsTracingUtil.isSizeRejection(sqsError("BatchRequestTooLong", "x")));
        Assert.assertTrue(SqsTracingUtil.isSizeRejection(new RuntimeException(
                sqsError("InvalidParameterValue", "Message must be shorter than 262144 bytes."))));
        Assert.assertFalse(SqsTracingUtil.isSizeRejection(sqsError("InvalidParameterValue", "bad delay")));
        Assert.assertFalse(SqsTracingUtil.isSizeRejection(new IllegalStateException("x")));
        Assert.assertTrue(SqsTracingUtil.isSizeRejection(failure("1", "InvalidParameterValue", "Message too long")));
        Assert.assertFalse(SqsTracingUtil.isSizeRejection(failure("1", "InternalError", "too long")));
        Assert.assertFalse(SqsTracingUtil.isSizeRejection((BatchResultErrorEntry) null));
        // An error with no SQS error code is not recognised, and does not throw
        Assert.assertFalse(SqsTracingUtil.isSizeRejection(SqsException.builder().message("502").statusCode(502)
                .build()));
        Assert.assertFalse(SqsTracingUtil.isSizeRejection(failure("1", null, "too long")));
    }

    @Test
    public void testIsSenderFault() {
        Assert.assertTrue(SqsTracingUtil.isSenderFault(SqsException.builder().statusCode(400).message("x").build()));
        Assert.assertFalse(SqsTracingUtil.isSenderFault(SqsException.builder().statusCode(500).message("x")
                .build()));
        Assert.assertFalse(SqsTracingUtil.isSenderFault(SdkClientException.builder().message("timeout").build()));
    }

    @Test
    public void testBatchResendWithoutCodeIsNotRetried() {
        SendMessageBatchRequest original = batchRequest(entry("1", "a"));
        SendMessageBatchRequest traced = withTrace(original);
        List<SendMessageBatchRequest> sent = new java.util.ArrayList<>();
        Assert.assertThrows(SqsException.class, () -> SqsTracingUtil.sendBatchWithFallback(traced, original, r -> {
            sent.add(r);
            throw SqsException.builder().message("bad gateway").statusCode(502).build();
        }));
        Assert.assertEquals(sent.size(), 1, "an unrecognised error is returned as it is");
    }

    @Test
    public void testSettledTags() {
        Assert.assertEquals(SqsTracingUtil.settledTags("accepted", null),
                Map.of("event.stage", "settled", "event.outcome", "accepted"));
        Assert.assertEquals(SqsTracingUtil.settledTags("accepted",
                        ReceiptHandleIsInvalidException.builder().message("x").build()),
                Map.of("event.stage", "settled", "event.outcome", "released", "event.outcome_reason", "lock_lost"));
        Assert.assertTrue(SqsTracingUtil.settledTags("accepted", new IllegalStateException("throttled")).isEmpty(),
                "a message still in flight has no settlement outcome");
        SqsTracingUtil.traceSettled(null, "accepted", null);
        SqsTracingUtil.traceBatchSettled(null, 1, 1, null);
        SqsTracingUtil.finishAutoDeleteSpan(null, null);
    }

    @Test
    public void testWithoutAddedAttributesClearsDigest() {
        Message message = Message.builder().md5OfMessageAttributes("abc")
                .messageAttributes(Map.of("traceparent", stringAttribute(TRACEPARENT))).build();
        Message stripped = SqsTracingUtil.withoutAddedAttributes(message, List.of("traceparent"));
        Assert.assertFalse(stripped.hasMessageAttributes() && !stripped.messageAttributes().isEmpty());
        Assert.assertNull(stripped.md5OfMessageAttributes());
    }

    @Test
    public void testWithoutAddedAttributesUnchanged() {
        Message message = Message.builder().messageAttributes(Map.of("orderId", stringAttribute("1"))).build();
        Assert.assertSame(SqsTracingUtil.withoutAddedAttributes(message, List.of("traceparent")), message);
        Assert.assertSame(SqsTracingUtil.withoutAddedAttributes(message, List.of()), message);
        Assert.assertNull(SqsTracingUtil.withoutAddedAttributes(null, List.of("traceparent")));
        Message noAttributes = Message.builder().build();
        Assert.assertSame(SqsTracingUtil.withoutAddedAttributes(noAttributes, List.of("traceparent")),
                noAttributes);
    }

    // --- Span tags ----------------------------------------------------------------------------------------------

    @Test
    public void testDeliveryTags() {
        Message message = Message.builder().messageId("m1").body("héllo")
                .attributesWithStrings(Map.of("ApproximateReceiveCount", "3", "MessageGroupId", "g1",
                        "SequenceNumber", "1001", "SentTimestamp", "1700000000000")).build();
        Map<String, String> tags = SqsTracingUtil.deliveryTags(message);
        Assert.assertEquals(tags.get("event.id"), "m1");
        Assert.assertEquals(tags.get("event.size"), "6");
        Assert.assertEquals(tags.get("event.redelivery_count"), "2");
        Assert.assertEquals(tags.get("event.key"), "g1");
        Assert.assertEquals(tags.get("event.position"), "1001");
        Assert.assertEquals(tags.get("event.created"), "1700000000000");
    }

    @Test
    public void testDeliveryTagsWithoutSystemAttributes() {
        Map<String, String> tags = SqsTracingUtil.deliveryTags(Message.builder().messageId("m1").build());
        Assert.assertEquals(tags, Map.of("event.id", "m1", "event.size", "0"));
        Map<String, String> badCount = SqsTracingUtil.deliveryTags(Message.builder()
                .attributesWithStrings(Map.of("ApproximateReceiveCount", "x")).build());
        Assert.assertFalse(badCount.containsKey("event.redelivery_count"));
    }

    @Test
    public void testStandardSpanTags() {
        SqsEventObserver observer = new SqsEventObserver(true, "client", "sqs.us-east-2.amazonaws.com", "443");
        Map<String, String> tags = SqsTracingUtil.standardSpanTags(observer, "orders");
        Assert.assertEquals(tags, Map.of("server.address", "sqs.us-east-2.amazonaws.com", "server.port", "443",
                "destination.kind", "queue", "destination.name", "orders", "event.type", "message"));
        Assert.assertEquals(SqsTracingUtil.standardSpanTags(observer, null).get("destination.name"), "none");
    }

    @Test
    public void testOperationNameWithoutModule() {
        Assert.assertEquals(SqsTracingUtil.operationName("Listener", "delete"), "ballerinax/aws.sqs/Listener:delete");
    }

    @Test
    public void testDeliveryObserverContextTags() {
        SqsEventObserver observer = new SqsEventObserver(true, "listener", "localhost", "9324");
        Message message = Message.builder().messageId("m1").body("b")
                .messageAttributes(Map.of("traceparent", stringAttribute(TRACEPARENT))).build();
        SqsDeliveryObserverContext context = new SqsDeliveryObserverContext(observer, "orders", message);
        Assert.assertEquals(context.getSpanTags().get("event.id"), "m1");
        Assert.assertEquals(context.getSpanTags().get("destination.name"), "orders");
        Assert.assertEquals(context.getProperty(ObservabilityConstants.PROPERTY_TRACE_PROPERTIES),
                Map.of("traceparent", TRACEPARENT));
        context.setSpan(null);

        SqsDeliveryObserverContext withoutMessage = new SqsDeliveryObserverContext(observer, "orders", null);
        Assert.assertNull(withoutMessage.getProperty(ObservabilityConstants.PROPERTY_TRACE_PROPERTIES));
    }

    @Test
    public void testTracingWithoutObservedCall() {
        SqsEventObserver observer = new SqsEventObserver(true, "client", "h", "443");
        SqsTracingUtil.tracePublish(null, List.of("b"), "g");
        SqsTracingUtil.tracePublished(null, "m1", null);
        SqsTracingUtil.traceReceive(null, List.of(Message.builder().build()));
        SqsTracingUtil.traceSettlement(null, observer, "r1");
        SqsTracingUtil.traceCallerSettlement(null, observer, "r1", null);
        SqsTracingUtil.traceBatchSettlement(null, observer, List.of("r1"));
        SqsTracingUtil.rememberHandler(null, null);
        SqsTracingUtil.finishSpan(null, true);
        Assert.assertTrue(SqsTracingUtil.traceContextOfCall(null).isEmpty());
        Assert.assertNull(SqsTracingUtil.startAutoDeleteSpan(null, observer, "q", null));
        Assert.assertNull(SqsTracingUtil.createHandlerContext(observer, "q", null, "onMessage"));
    }

    // --- Span links ---------------------------------------------------------------------------------------------

    @Test
    public void testSameSpan() {
        Map<String, String> a = Map.of("traceparent", TRACEPARENT);
        Assert.assertTrue(SqsSpanLink.sameSpan(a, Map.of("traceparent", TRACEPARENT)));
        Assert.assertFalse(SqsSpanLink.sameSpan(a, Map.of("traceparent", OTHER_TRACEPARENT)));
        Assert.assertFalse(SqsSpanLink.sameSpan(a, Map.of()));
        Assert.assertFalse(SqsSpanLink.sameSpan(null, a));
        Assert.assertFalse(SqsSpanLink.sameSpan(Map.of("traceparent", "bad"), Map.of("traceparent", "bad")));
    }

    @Test
    public void testSpanLinkSkippedWhenUnsupported() {
        boolean before = SqsSpanLink.isSupported();
        try {
            SqsSpanLink.setSupported(false);
            // With links unsupported the span is never touched, so even a null span is safe
            new SqsSpanLink(Map.of("traceparent", TRACEPARENT), Map.of()).addTo(null);
            Assert.assertFalse(SqsSpanLink.isSupported());
        } finally {
            SqsSpanLink.setSupported(before);
        }
    }

    // --- Error classification -----------------------------------------------------------------------------------

    @Test
    public void testIsLockLost() {
        Assert.assertTrue(SqsEventObserver.isLockLost(ReceiptHandleIsInvalidException.builder().message("x").build()));
        Assert.assertTrue(SqsEventObserver.isLockLost(MessageNotInflightException.builder().message("x").build()));
        Assert.assertTrue(SqsEventObserver.isLockLost(sqsError("ReceiptHandleIsInvalid")));
        Assert.assertTrue(SqsEventObserver.isLockLost(sqsError("InvalidReceiptHandle")));
        Assert.assertTrue(SqsEventObserver.isLockLost(new RuntimeException(
                ReceiptHandleIsInvalidException.builder().message("x").build())));
        Assert.assertFalse(SqsEventObserver.isLockLost(sqsError("AccessDenied")));
        Assert.assertFalse(SqsEventObserver.isLockLost(SqsException.builder().message("x").build()));
        Assert.assertFalse(SqsEventObserver.isLockLost(new IllegalStateException("x")));
        Assert.assertFalse(SqsEventObserver.isLockLost(null));
    }

    @Test
    public void testIsCommunicationError() {
        Assert.assertTrue(SqsEventObserver.isCommunicationError(SdkClientException.builder()
                .message("Unable to execute HTTP request").cause(new ConnectException("refused")).build()));
        Assert.assertTrue(SqsEventObserver.isCommunicationError(new IOException("reset")));
        Assert.assertTrue(SqsEventObserver.isCommunicationError(ApiCallTimeoutException.builder().message("t")
                .build()));
        Assert.assertFalse(SqsEventObserver.isCommunicationError(QueueDoesNotExistException.builder()
                .message("x").build()));
        Assert.assertFalse(SqsEventObserver.isCommunicationError(null));
    }

    @Test
    public void testErrorType() {
        Assert.assertEquals(SqsEventObserver.errorType(null), "none");
        Assert.assertEquals(SqsEventObserver.errorType(new IllegalStateException()), "IllegalStateException");
        Assert.assertEquals(SqsEventObserver.errorType(new RuntimeException() { }), "_OTHER");
    }

    @Test
    public void testSizeOf() {
        Assert.assertEquals(SqsEventObserver.sizeOf((String) null), 0);
        Assert.assertEquals(SqsEventObserver.sizeOf("abc"), 3);
        Assert.assertEquals(SqsEventObserver.sizeOf("é"), 2);
        Assert.assertEquals(SqsEventObserver.sizeOf((Message) null), 0);
    }

    // --- Delivery tracking --------------------------------------------------------------------------------------

    @Test
    public void testDeleteSettlesTrackedMessage() {
        SqsEventObserver observer = observer(new MutableClock());
        observer.received("orders", message("r1", "m1"), 30, Map.of());
        Assert.assertEquals(observer.inflight(), 1);
        Assert.assertEquals(observer.delivery("r1").messageId(), "m1");
        observer.settled("orders", "r1", "accepted", null);
        Assert.assertEquals(observer.inflight(), 0);
        Assert.assertNull(observer.delivery("r1"));
        Assert.assertEquals(observer.settledCount(), 1);
    }

    @Test
    public void testDeadlineCountsFromWhenTheReceiveReturned() {
        MutableClock clock = new MutableClock();
        SqsEventObserver observer = observer(clock);
        Instant receivedAt = observer.now();
        // The receive returned, then the thread paused before recording it; the deadline is still ahead
        clock.advance(Duration.ofSeconds(10));
        observer.received("orders", message("r1", "m1"), 30, Map.of(), receivedAt);
        Assert.assertEquals(observer.delivery("r1").deadline(), receivedAt.plusSeconds(30));
        Assert.assertEquals(observer.inflight(), 1);
        clock.advance(Duration.ofSeconds(25));
        observer.expireLapsedDeliveries();
        Assert.assertEquals(observer.inflight(), 0, "the deadline counted from the receive, not from the record");
        Assert.assertEquals(observer.settledCount(), 1);
    }

    @Test
    public void testReceiptExpiredOnArrivalIsReleasedAtOnce() {
        MutableClock clock = new MutableClock();
        SqsEventObserver observer = observer(clock);
        Instant receivedAt = observer.now();
        // The thread paused for longer than the visibility timeout before recording the receive
        clock.advance(Duration.ofSeconds(2));
        observer.received("orders", message("r1", "m1"), 1, Map.of(), receivedAt);
        Assert.assertNull(observer.delivery("r1"), "an already lapsed receipt is never shown in flight");
        Assert.assertEquals(observer.inflight(), 0);
        Assert.assertEquals(observer.settledCount(), 1);
        // A late delete of it is not counted again
        observer.settled("orders", "r1", "accepted", null);
        Assert.assertEquals(observer.settledCount(), 1);
    }

    @Test
    public void testExpiredArrivalWaitsForOperationInProgress() {
        MutableClock clock = new MutableClock();
        SqsEventObserver observer = observer(clock);
        Instant receivedAt = observer.now();
        // A FIFO receive retry returns a receipt handle whose delete is still in progress
        observer.operationStarted("r1");
        clock.advance(Duration.ofSeconds(2));
        observer.received("orders", message("r1", "m1"), 1, Map.of(), receivedAt);
        Assert.assertEquals(observer.settledCount(), 0, "the delete in progress decides the receipt's fate");
        observer.settled("orders", "r1", "accepted", null);
        observer.operationFinished("r1");
        Assert.assertEquals(observer.settledCount(), 1);
        Assert.assertEquals(observer.inflight(), 0);
    }

    @Test
    public void testArrivalAfterSettlementInProgressIsNotTrackedAgain() {
        MutableClock clock = new MutableClock();
        SqsEventObserver observer = observer(clock);
        observer.received("orders", message("r1", "m1"), 30, Map.of());
        Instant retryReceivedAt = observer.now();
        // The delete is sent and SQS accepts it, then the late FIFO retry response for r1 is recorded, lapsed,
        // before the delete call returns
        observer.operationStarted("r1");
        observer.settled("orders", "r1", "accepted", null);
        clock.advance(Duration.ofSeconds(2));
        observer.received("orders", message("r1", "m1"), 1, Map.of(), retryReceivedAt);
        Assert.assertNull(observer.delivery("r1"), "an accepted receipt is not tracked again");
        observer.operationFinished("r1");
        observer.expireLapsedDeliveries();
        Assert.assertEquals(observer.settledCount(), 1, "accepted once, never released as well");
        Assert.assertEquals(observer.inflight(), 0);
    }

    @Test
    public void testLateReceiveKeepsExtendedDeadline() {
        MutableClock clock = new MutableClock();
        SqsEventObserver observer = observer(clock);
        Instant firstReceivedAt = observer.now();
        observer.received("orders", message("r1", "m1"), 30, Map.of(), firstReceivedAt);
        clock.advance(Duration.ofSeconds(2));
        Instant retryReceivedAt = observer.now();
        // The application extends the visibility, then the earlier FIFO retry response is recorded
        clock.advance(Duration.ofSeconds(3));
        observer.visibilityChanged("r1", 300);
        Instant extended = observer.delivery("r1").deadline();
        clock.advance(Duration.ofSeconds(5));
        observer.received("orders", message("r1", "m1"), 30, Map.of(), retryReceivedAt);
        Assert.assertEquals(observer.delivery("r1").deadline(), extended, "the later extension stands");
        // Even a retry response recorded after its own deadline does not release the extended message
        observer.received("orders", message("r1", "m1"), 1, Map.of(), retryReceivedAt);
        Assert.assertEquals(observer.delivery("r1").deadline(), extended);
        Assert.assertEquals(observer.settledCount(), 0);
        Assert.assertEquals(observer.inflight(), 1);
    }

    @Test
    public void testExpiredArrivalConsumesPendingRecords() {
        MutableClock clock = new MutableClock();
        SqsEventObserver observer = observer(clock);
        // The same receipt handle is first tracked, then returned again already expired
        observer.received("orders", message("r1", "m1"), 30, Map.of());
        Assert.assertEquals(observer.inflight(), 1);
        Instant receivedAt = observer.now();
        clock.advance(Duration.ofSeconds(2));
        observer.received("orders", message("r1", "m1"), 1, Map.of(), receivedAt);
        Assert.assertEquals(observer.inflight(), 0, "the in-flight count is balanced");
        Assert.assertEquals(observer.settledCount(), 1);
        observer.settled("orders", "r1", "accepted", null);
        Assert.assertEquals(observer.settledCount(), 1, "counted once");
    }

    @Test
    public void testExpiredArrivalConsumesOverflowRecord() {
        MutableClock clock = new MutableClock();
        SqsEventObserver observer = observer(clock);
        Instant deadline = clock.instant().plusSeconds(3600);
        for (int i = 0; i < SqsObservabilityConstants.MAX_TRACKED_MESSAGES; i++) {
            observer.track("r" + i, new SqsEventObserver.Delivery("orders", "m" + i, Map.of(), Map.of(), deadline,
                    true));
        }
        // x is received beyond the tracking limit, then returned again already expired
        observer.received("orders", message("x", "m"), 30, Map.of());
        Instant receivedAt = observer.now();
        clock.advance(Duration.ofSeconds(2));
        observer.received("orders", message("x", "m"), 1, Map.of(), receivedAt);
        Assert.assertEquals(observer.settledCount(), 1);
        // Its overflow record was consumed, so a later delete is not counted again
        observer.settled("orders", "x", "accepted", null);
        Assert.assertEquals(observer.settledCount(), 1);
        observer.closed();
    }

    @Test
    public void testEvictedDeliveryKeepsOwnership() {
        SqsEventObserver observer = observer(new MutableClock());
        Instant deadline = Instant.now().plusSeconds(3600);
        for (int i = 0; i < SqsObservabilityConstants.MAX_TRACKED_MESSAGES; i++) {
            observer.track("r" + i, new SqsEventObserver.Delivery("orders", "m" + i, Map.of(), Map.of(), deadline,
                    i != 7));
        }
        // r7, kept for links only, makes room for a message in flight
        observer.received("orders", message("in-flight", "m"), 30, Map.of());
        Assert.assertNull(observer.delivery("r7"));
        // Its lock loss is still counted, as it was ours
        observer.settled("orders", "r7", "accepted", ReceiptHandleIsInvalidException.builder().message("x").build());
        Assert.assertEquals(observer.settledCount(), 1);
        observer.closed();
    }

    @Test
    public void testPendingOverflowReceiptIsNotSuppressedByTheFilter() {
        SqsEventObserver observer = observer(new MutableClock());
        // x is counted, then pushed out of the exact record into the approximate filter
        observer.settled("orders", "x", "accepted", null);
        for (int i = 0; i < SqsObservabilityConstants.COUNTED_LIMIT + 5; i++) {
            observer.settled("orders", "other" + i, "accepted", null);
        }
        Assert.assertTrue(observer.isCounted("x"));
        // x then arrives again beyond the tracking limit, so it is pending but not tracked
        Instant deadline = Instant.now().plusSeconds(3600);
        for (int i = 0; i < SqsObservabilityConstants.MAX_TRACKED_MESSAGES; i++) {
            observer.track("r" + i, new SqsEventObserver.Delivery("orders", "m" + i, Map.of(), Map.of(), deadline,
                    true));
        }
        observer.received("orders", message("x", "m"), 30, Map.of());
        long before = observer.settledCount();
        // The exact pending record wins over the filter's match
        observer.settled("orders", "x", "accepted", null);
        Assert.assertEquals(observer.settledCount(), before + 1);
        observer.closed();
    }

    @Test
    public void testLockLossBeyondTrackingLimitIsCountedOnce() {
        SqsEventObserver observer = observer(new MutableClock());
        Instant deadline = Instant.now().plusSeconds(3600);
        for (int i = 0; i < SqsObservabilityConstants.MAX_TRACKED_MESSAGES; i++) {
            observer.track("r" + i, new SqsEventObserver.Delivery("orders", "m" + i, Map.of(), Map.of(), deadline,
                    true));
        }
        observer.received("payments", message("overflow", "m"), 30, Map.of());
        Assert.assertNull(observer.delivery("overflow"));
        Throwable lockLost = ReceiptHandleIsInvalidException.builder().message("x").build();
        observer.settled("payments", "overflow", "accepted", lockLost);
        observer.settled("payments", "overflow", "accepted", lockLost);
        Assert.assertEquals(observer.settledCount(), 1, "a message beyond the limit counts like a tracked one, once");
        observer.closed();
    }

    @Test
    public void testLockLossOfUnknownReceiptHandleIsNotCounted() {
        SqsEventObserver observer = observer(new MutableClock());
        // SQS reports a receipt handle that never held a message of ours the same way as a lost lock
        observer.settled("orders", "not-a-handle", "accepted",
                ReceiptHandleIsInvalidException.builder().message("x").build());
        Assert.assertEquals(observer.settledCount(), 0);
        Assert.assertFalse(observer.isCounted("not-a-handle"));
    }

    @Test
    public void testSettlementRecordIsNotEvictedByOtherSettlements() {
        SqsEventObserver observer = observer(new MutableClock());
        observer.settled("orders", "r1", "accepted", null);
        for (int i = 0; i < SqsObservabilityConstants.MAX_TRACKED_MESSAGES + 10; i++) {
            observer.settled("orders", "other" + i, "accepted", null);
        }
        long before = observer.settledCount();
        observer.settled("orders", "r1", "accepted", null);
        Assert.assertEquals(observer.settledCount(), before, "r1 was already counted");
    }

    @Test
    public void testSettlementRecordIsKeptThroughRetentionBeyondTheLimit() {
        MutableClock clock = new MutableClock();
        SqsEventObserver observer = observer(clock);
        observer.settled("orders", "r1", "accepted", null);
        Assert.assertEquals(observer.countedOverflowBuckets(), 0, "the filter exists only once the limit is reached");
        for (int i = 0; i < SqsObservabilityConstants.COUNTED_LIMIT + 5; i++) {
            observer.settled("orders", "other" + i, "accepted", null);
        }
        Assert.assertEquals(observer.countedOverflowBuckets(), 1);
        long before = observer.settledCount();
        // r1 was pushed out of the exact record by the limit, but is still within its retention period
        observer.settled("orders", "r1", "accepted", null);
        Assert.assertEquals(observer.settledCount(), before, "r1 was already counted");
        Assert.assertTrue(observer.isCounted("r1"));
        // A receipt handle never settled is still counted
        observer.settled("orders", "fresh", "accepted", null);
        Assert.assertEquals(observer.settledCount(), before + 1);
        // Once the retention period has passed, the record is gone from the filter too
        clock.advance(SqsObservabilityConstants.COUNTED_RETENTION
                .plus(SqsObservabilityConstants.COUNTED_FILTER_BUCKET).plusSeconds(1));
        Assert.assertFalse(observer.isCounted("r1"));
    }

    @Test
    public void testReceiptFilter() {
        Instant start = Instant.parse("2026-01-01T00:30:00Z");
        SqsReceiptFilter filter = new SqsReceiptFilter(Duration.ofHours(12), Duration.ofHours(1), 1 << 16);
        Assert.assertFalse(filter.mightContain("r1", start), "an empty filter contains nothing");
        filter.add("r1", start, start);
        Assert.assertTrue(filter.mightContain("r1", start));
        Assert.assertTrue(filter.mightContain("r1", start.plus(Duration.ofHours(12))),
                "kept for at least the retention period");
        int falsePositives = 0;
        for (int i = 0; i < 1000; i++) {
            if (filter.mightContain("never-added-" + i, start)) {
                falsePositives++;
            }
        }
        Assert.assertTrue(falsePositives < 5, falsePositives + " false positives in a nearly empty filter");
        Assert.assertFalse(filter.mightContain("r1", start.plus(Duration.ofHours(14))));
        Assert.assertEquals(filter.bucketCount(), 0, "expired buckets are dropped");
        // A handle counted longer ago than the retention period is not added
        filter.add("old", start, start.plus(Duration.ofHours(14)));
        Assert.assertEquals(filter.bucketCount(), 0);
    }

    @Test
    public void testSettlementRecordExpiresAfterRetention() {
        MutableClock clock = new MutableClock();
        SqsEventObserver observer = observer(clock);
        observer.settled("orders", "r1", "accepted", null);
        Assert.assertTrue(observer.isCounted("r1"));
        clock.advance(SqsObservabilityConstants.COUNTED_RETENTION.plusSeconds(1));
        Assert.assertFalse(observer.isCounted("r1"));
    }

    @Test
    public void testCloseLeavesSettlementInProgressToItsResult() {
        SqsEventObserver observer = observer(new MutableClock());
        observer.received("orders", message("r1", "m1"), 30, Map.of());
        observer.received("orders", message("r2", "m2"), 30, Map.of());
        observer.operationStarted("r1");
        observer.closed();
        // Only r2 is released; r1's delete is still in progress
        Assert.assertEquals(observer.settledCount(), 1);
        observer.settled("orders", "r1", "accepted", null);
        observer.operationFinished("r1");
        Assert.assertEquals(observer.settledCount(), 2);
        Assert.assertEquals(observer.inflight(), 0);
    }

    @Test
    public void testFailedSettlementAfterCloseReleasesMessage() {
        SqsEventObserver observer = observer(new MutableClock());
        observer.received("orders", message("r1", "m1"), 30, Map.of());
        observer.operationStarted("r1");
        observer.closed();
        Assert.assertEquals(observer.settledCount(), 0);
        // The delete failed for another reason: nothing will settle it now, so it goes back to the queue
        observer.settled("orders", "r1", "accepted", new IllegalStateException("throttled"));
        observer.operationFinished("r1");
        Assert.assertEquals(observer.settledCount(), 1);
        Assert.assertEquals(observer.tracked(), 0);
    }

    @Test
    public void testSweepWaitsForVisibilityChangeInProgress() {
        MutableClock clock = new MutableClock();
        SqsEventObserver observer = observer(clock);
        observer.received("orders", message("r1", "m1"), 30, Map.of());
        observer.operationStarted("r1");
        clock.advance(Duration.ofSeconds(31));
        observer.expireLapsedDeliveries();
        Assert.assertEquals(observer.inflight(), 1, "the extension may already be applied by SQS");
        observer.visibilityChanged("r1", 60);
        observer.operationFinished("r1");
        observer.expireLapsedDeliveries();
        Assert.assertEquals(observer.inflight(), 1);
        Assert.assertEquals(observer.settledCount(), 0);
        // Nested operations on one receipt handle
        observer.operationStarted("r1");
        observer.operationStarted("r1");
        observer.operationFinished("r1");
        observer.operationFinished("r1");
        observer.operationFinished("unknown");
        observer.operationStarted(null);
    }

    @Test
    public void testLapseDuringOperationIsExpiredAfterIt() {
        MutableClock clock = new MutableClock();
        SqsEventObserver observer = observer(clock);
        observer.received("orders", message("r1", "m1"), 30, Map.of());
        observer.operationStarted("r1");
        clock.advance(Duration.ofSeconds(31));
        // The visibility change failed for another reason, so the old deadline stands and has passed
        observer.operationFinished("r1");
        observer.expireLapsedDeliveries();
        Assert.assertEquals(observer.inflight(), 0);
        Assert.assertEquals(observer.settledCount(), 1);
    }

    @Test
    public void testRepeatedDeleteIsCountedOnce() {
        SqsEventObserver observer = observer(new MutableClock());
        observer.received("orders", message("r1", "m1"), 30, Map.of());
        observer.settled("orders", "r1", "accepted", null);
        // SQS accepts a second delete with the same receipt handle
        observer.settled("orders", "r1", "accepted", null);
        observer.settled("orders", "r1", "accepted", null);
        Assert.assertEquals(observer.settledCount(), 1);
        // An untracked message is counted once too
        observer.settled("orders", "untracked", "accepted", null);
        observer.settled("orders", "untracked", "accepted", null);
        Assert.assertEquals(observer.settledCount(), 2);
    }

    @Test
    public void testReceiveWithoutVisibilityIsTrackedForLinksOnly() {
        SqsEventObserver observer = observer(new MutableClock());
        observer.received("orders", message("r1", "m1"), null, Map.of("traceparent", TRACEPARENT));
        Assert.assertEquals(observer.tracked(), 1);
        Assert.assertEquals(observer.inflight(), 0);
        Assert.assertEquals(observer.delivery("r1").handOutContext(), Map.of("traceparent", TRACEPARENT));
        observer.visibilityChanged("r1", 60);
        Assert.assertEquals(observer.inflight(), 1, "a known deadline makes the message in flight");
        observer.settled("orders", "r1", "released", null);
        Assert.assertEquals(observer.tracked(), 0);
    }

    @Test
    public void testMessageWithoutReceiptHandleIsNotTracked() {
        SqsEventObserver observer = observer(new MutableClock());
        observer.received("orders", Message.builder().messageId("m1").build(), 30, Map.of());
        observer.received("orders", null, 30, Map.of());
        Assert.assertEquals(observer.tracked(), 0);
    }

    @Test
    public void testLockLostReleasesMessage() {
        SqsEventObserver observer = observer(new MutableClock());
        observer.received("orders", message("r1", "m1"), 30, Map.of());
        observer.settled("orders", "r1", "accepted", ReceiptHandleIsInvalidException.builder().message("x").build());
        Assert.assertEquals(observer.tracked(), 0);
    }

    @Test
    public void testOtherFailureLeavesMessageInFlight() {
        SqsEventObserver observer = observer(new MutableClock());
        observer.received("orders", message("r1", "m1"), 30, Map.of());
        observer.settled("orders", "r1", "accepted", new IllegalStateException("throttled"));
        Assert.assertEquals(observer.inflight(), 1);
    }

    @Test
    public void testVisibilityLapseIsCountedOnce() {
        MutableClock clock = new MutableClock();
        SqsEventObserver observer = observer(clock);
        observer.received("orders", message("r1", "m1"), 30, Map.of());
        observer.received("orders", message("r2", "m2"), 300, Map.of());
        clock.advance(Duration.ofSeconds(31));
        observer.expireLapsedDeliveries();
        Assert.assertEquals(observer.inflight(), 1);
        Assert.assertTrue(observer.isCounted("r1"));
        Assert.assertEquals(observer.settledCount(), 1);
        // Late deletes of the lapsed message are not counted again, however many there are
        observer.settled("orders", "r1", "accepted", null);
        observer.settled("orders", "r1", "accepted", null);
        Assert.assertEquals(observer.settledCount(), 1);
        Assert.assertNull(observer.delivery("r1"));
        Assert.assertNotNull(observer.delivery("r2"));
    }

    @Test
    public void testVisibilityChangeMovesDeadline() {
        MutableClock clock = new MutableClock();
        SqsEventObserver observer = observer(clock);
        observer.received("orders", message("r1", "m1"), 30, Map.of());
        observer.visibilityChanged("r1", 120);
        clock.advance(Duration.ofSeconds(60));
        observer.expireLapsedDeliveries();
        Assert.assertEquals(observer.inflight(), 1);
        observer.visibilityChanged("unknown", 120);
        observer.visibilityChanged(null, 120);
    }

    @Test
    public void testLapsedUnknownVisibilityIsDroppedSilently() {
        MutableClock clock = new MutableClock();
        SqsEventObserver observer = observer(clock);
        observer.received("orders", message("r1", "m1"), null, Map.of());
        clock.advance(Duration.ofHours(13));
        observer.expireLapsedDeliveries();
        Assert.assertEquals(observer.tracked(), 0);
        Assert.assertFalse(observer.isCounted("r1"));
    }

    @Test
    public void testSettlementAfterCloseIsNotCountedTwice() {
        SqsEventObserver observer = observer(new MutableClock());
        observer.received("orders", message("r1", "m1"), 30, Map.of());
        observer.received("payments", message("r2", "m2"), null, Map.of());
        observer.closed();
        Assert.assertEquals(observer.tracked(), 0);
        // Only the message in flight is released; the one kept for links only was never in flight
        Assert.assertEquals(observer.settledCount(), 1);
        Assert.assertTrue(observer.isCounted("r1"));
        Assert.assertFalse(observer.isCounted("r2"));
        observer.settled("orders", "r1", "accepted", null);
        Assert.assertEquals(observer.settledCount(), 1);
        // Nothing is tracked once closed
        observer.received("orders", message("r3", "m3"), 30, Map.of());
        Assert.assertEquals(observer.tracked(), 0);
        Assert.assertEquals(observer.linkStateName(), "CLOSED");
    }

    @Test
    public void testRedeliveredReceiptHandleReplacesDelivery() {
        SqsEventObserver observer = observer(new MutableClock());
        observer.received("orders", message("r1", "m1"), 30, Map.of());
        observer.received("orders", message("r1", "m1"), 30, Map.of());
        Assert.assertEquals(observer.inflight(), 1);
    }

    @Test
    public void testTrackingLimit() {
        SqsEventObserver observer = observer(new MutableClock());
        Instant deadline = Instant.now().plusSeconds(3600);
        for (int i = 0; i < SqsObservabilityConstants.MAX_TRACKED_MESSAGES; i++) {
            observer.track("r" + i, new SqsEventObserver.Delivery("orders", "m" + i, Map.of(), Map.of(), deadline,
                    true));
        }
        observer.received("orders", message("over", "m"), 30, Map.of());
        observer.received("orders", message("over-links", "m"), null, Map.of());
        Assert.assertNull(observer.delivery("over"));
        Assert.assertNull(observer.delivery("over-links"));
        Assert.assertEquals(observer.tracked(), SqsObservabilityConstants.MAX_TRACKED_MESSAGES);
        // An untracked message is still counted when settled
        observer.settled("orders", "over", "accepted", null);
        Assert.assertEquals(observer.settledCount(), 1);
        observer.closed();
    }

    @Test
    public void testTrackingLimitPrefersMessagesInFlight() {
        SqsEventObserver observer = observer(new MutableClock());
        Instant deadline = Instant.now().plusSeconds(3600);
        for (int i = 0; i < SqsObservabilityConstants.MAX_TRACKED_MESSAGES; i++) {
            observer.track("r" + i, new SqsEventObserver.Delivery("orders", "m" + i, Map.of(), Map.of(), deadline,
                    i != 7));
        }
        // A message with a known deadline takes the place of the one kept for links only
        observer.received("orders", message("in-flight", "m"), 30, Map.of());
        Assert.assertNotNull(observer.delivery("in-flight"));
        Assert.assertNull(observer.delivery("r7"));
        Assert.assertEquals(observer.tracked(), SqsObservabilityConstants.MAX_TRACKED_MESSAGES);
        Assert.assertEquals(observer.inflight(), SqsObservabilityConstants.MAX_TRACKED_MESSAGES);
        // Now every message is in flight, so another one is not tracked
        observer.received("orders", message("more", "m"), 30, Map.of());
        Assert.assertNull(observer.delivery("more"));
        observer.closed();
    }

    @Test
    public void testSettledIgnoresMissingReceiptHandle() {
        SqsEventObserver observer = observer(new MutableClock());
        observer.settled("orders", null, "accepted", null);
        observer.autoSettled("orders", null, System.nanoTime(), null);
        Assert.assertEquals(observer.tracked(), 0);
    }

    @Test
    public void testAutoSettled() {
        SqsEventObserver observer = observer(new MutableClock());
        observer.received("orders", message("r1", "m1"), 30, Map.of());
        observer.autoSettled("orders", "r1", System.nanoTime(), null);
        Assert.assertEquals(observer.tracked(), 0);
    }

    // --- Link state ---------------------------------------------------------------------------------------------

    @Test
    public void testLinkState() {
        SqsEventObserver observer = observer(new MutableClock());
        Assert.assertEquals(observer.linkStateName(), "NEW");
        observer.failed(SdkClientException.builder().cause(new ConnectException("refused")).build());
        Assert.assertEquals(observer.linkStateName(), "NEW", "a client still connecting has no link to lose");
        observer.polled("orders", System.nanoTime(), null);
        Assert.assertEquals(observer.linkStateName(), "UP");
        observer.polled("orders", System.nanoTime(),
                SdkClientException.builder().cause(new ConnectException("refused")).build());
        Assert.assertEquals(observer.linkStateName(), "DOWN");
        observer.failed(QueueDoesNotExistException.builder().message("x").build());
        Assert.assertEquals(observer.linkStateName(), "UP", "an answer from SQS shows the endpoint is up");
        observer.failed(new IllegalStateException("local"));
        Assert.assertEquals(observer.linkStateName(), "UP");
        observer.failed(null);
        observer.closed();
        Assert.assertEquals(observer.linkStateName(), "CLOSED");
        observer.linkState(true);
        Assert.assertEquals(observer.linkStateName(), "CLOSED");
    }

    // --- Disabled observer --------------------------------------------------------------------------------------

    @Test
    public void testDisabledObserverRecordsNothing() {
        SqsEventObserver observer = SqsEventObserver.of(null);
        Assert.assertFalse(observer.isEnabled());
        observer.published("orders", 1, true, 10);
        observer.received("orders", message("r1", "m1"), 30, Map.of());
        observer.skipped("orders", "validation_failed");
        observer.visibilityChanged("r1", 10);
        observer.settled("orders", "r1", "accepted", null);
        observer.autoSettled("orders", "r1", System.nanoTime(), null);
        observer.polled("orders", System.nanoTime(), null);
        observer.linkState(true);
        observer.failed(new IOException());
        observer.closed();
        observer.shareWith(null);
        Assert.assertEquals(observer.tracked(), 0);
        Assert.assertEquals(observer.linkStateName(), "NEW");
        Assert.assertNull(observer.tagRuntimeCall(null, "orders"));
        SqsEventObserver.attach(null, "client", null, null);
        SqsEventObserver.attach(null, "client", (io.ballerina.runtime.api.values.BMap<
                io.ballerina.runtime.api.values.BString, Object>) null);
    }

    @Test
    public void testEnabledObserverEntryPoints() {
        SqsEventObserver observer = observer(new MutableClock());
        observer.published("orders", 2, true, 10);
        observer.published("orders", 1, false, 0);
        observer.skipped("orders", "validation_failed");
        observer.tagRuntimeContext(null, "orders");
        Assert.assertNull(observer.tagRuntimeCall(null, "orders"));
        Assert.assertEquals(observer.getType(), "listener");
        Assert.assertEquals(observer.getServerAddress(), "localhost");
        Assert.assertEquals(observer.getServerPort(), "9324");
    }

    @Test
    public void testRuntimeContextTags() {
        SqsEventObserver observer = observer(new MutableClock());
        io.ballerina.runtime.observability.ObserverContext context =
                new io.ballerina.runtime.observability.ObserverContext();
        observer.tagRuntimeContext(context, "orders");
        Assert.assertEquals(context.getTag("module").getValue(), "aws.sqs");
        Assert.assertEquals(context.getTag("protocol").getValue(), "http");
        Assert.assertEquals(context.getTag("type").getValue(), "listener");
        Assert.assertEquals(context.getTag("destination.template").getValue(), "orders");
        io.ballerina.runtime.observability.ObserverContext noQueue =
                new io.ballerina.runtime.observability.ObserverContext();
        observer.tagRuntimeContext(noQueue, null);
        Assert.assertEquals(noQueue.getTag("destination.template").getValue(), "none");
    }

    // --- Helpers ------------------------------------------------------------------------------------------------

    private static SendMessageRequest sendRequest(String body, Map<String, MessageAttributeValue> attributes) {
        return SendMessageRequest.builder().queueUrl("q").messageBody(body).messageAttributes(attributes).build();
    }

    // The request as trace injection leaves it: a new request with the traceparent added
    private static SendMessageRequest withTrace(SendMessageRequest request) {
        return request.toBuilder().messageAttributes(withTraceContext(Map.of("traceparent", TRACEPARENT),
                request.messageAttributes())).build();
    }

    private static SendMessageBatchRequestEntry entry(String id, String body) {
        return SendMessageBatchRequestEntry.builder().id(id).messageBody(body).build();
    }

    private static SendMessageBatchRequest batchRequest(SendMessageBatchRequestEntry... entries) {
        return SendMessageBatchRequest.builder().queueUrl("q").entries(entries).build();
    }

    private static SendMessageBatchRequest withTrace(SendMessageBatchRequest request) {
        return request.toBuilder().entries(request.entries().stream()
                .map(e -> e.toBuilder().messageAttributes(withTraceContext(Map.of("traceparent", TRACEPARENT),
                        e.messageAttributes())).build())
                .toList()).build();
    }

    private static SendMessageBatchResultEntry success(String id) {
        return SendMessageBatchResultEntry.builder().id(id).messageId("m" + id).build();
    }

    private static BatchResultErrorEntry failure(String id, String code, String message) {
        return BatchResultErrorEntry.builder().id(id).code(code).message(message).senderFault(true).build();
    }

    private static SqsException sqsError(String code, String message) {
        return (SqsException) SqsException.builder().message(message)
                .awsErrorDetails(AwsErrorDetails.builder().errorCode(code).errorMessage(message).build()).build();
    }

    // Trace context injection with no size limit in the way
    private static Map<String, MessageAttributeValue> withTraceContext(Map<String, String> traceContext,
                                                                       Map<String, MessageAttributeValue> attributes) {
        return SqsTracingUtil.withTraceContext(traceContext, attributes, Long.MAX_VALUE);
    }

    // The attributes digest as the SDK computes it to check what SQS returns
    @SuppressWarnings("unchecked")
    private static String sdkAttributesMd5(Map<String, MessageAttributeValue> attributes) {
        try {
            Class<?> interceptor = Class.forName(
                    "software.amazon.awssdk.services.sqs.internal.MessageMD5ChecksumInterceptor");
            java.lang.reflect.Method method = interceptor.getDeclaredMethod("calculateMessageAttributesMd5",
                    Map.class);
            method.setAccessible(true);
            return (String) method.invoke(null, attributes);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError("Cannot compute the SDK attributes digest", e);
        }
    }

    private static SqsEventObserver observer(Clock clock) {
        return new SqsEventObserver(true, "listener", "localhost", "9324", clock);
    }

    private static Message message(String receiptHandle, String messageId) {
        return Message.builder().receiptHandle(receiptHandle).messageId(messageId).body("hello").build();
    }

    private static MessageAttributeValue stringAttribute(String value) {
        return MessageAttributeValue.builder().dataType("String").stringValue(value).build();
    }

    private static SqsException sqsError(String code) {
        return (SqsException) SqsException.builder().message(code)
                .awsErrorDetails(AwsErrorDetails.builder().errorCode(code).build()).build();
    }

    private static final class MutableClock extends Clock {
        private Instant now = Instant.parse("2026-01-01T00:00:00Z");

        void advance(Duration duration) {
            now = now.plus(duration);
        }

        @Override
        public ZoneOffset getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(java.time.ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }
}
