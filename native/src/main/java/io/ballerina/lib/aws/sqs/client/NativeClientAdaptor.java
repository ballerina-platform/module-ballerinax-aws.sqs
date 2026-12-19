// Copyright (c) 2025 WSO2 LLC. (http://www.wso2.com).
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

package io.ballerina.lib.aws.sqs.client;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;

import io.ballerina.lib.aws.EndpointConfigUtils;
import io.ballerina.lib.aws.auth.ProviderFactory;
import io.ballerina.lib.aws.sqs.CommonUtils;
import io.ballerina.lib.aws.sqs.auth.ConnectionConfig;
import io.ballerina.lib.aws.sqs.mappers.CancelMessageMoveTaskMapper;
import io.ballerina.lib.aws.sqs.mappers.CreateQueueMapper;
import io.ballerina.lib.aws.sqs.mappers.DeleteMessageBatchMapper;
import io.ballerina.lib.aws.sqs.mappers.GetQueueAttributesMapper;
import io.ballerina.lib.aws.sqs.mappers.GetQueueUrlMapper;
import io.ballerina.lib.aws.sqs.mappers.ListQueueTagsMapper;
import io.ballerina.lib.aws.sqs.mappers.ListQueuesMapper;
import io.ballerina.lib.aws.sqs.mappers.ReceiveMessageMapper;
import io.ballerina.lib.aws.sqs.mappers.SendMessageBatchMapper;
import io.ballerina.lib.aws.sqs.mappers.SendMessageMapper;
import io.ballerina.lib.aws.sqs.mappers.SetQueueAttributesMapper;
import io.ballerina.lib.aws.sqs.mappers.StartMessageMoveTaskMapper;
import io.ballerina.lib.aws.sqs.observability.SqsEventObserver;
import io.ballerina.lib.aws.sqs.observability.SqsObservabilityConstants;
import io.ballerina.lib.aws.sqs.observability.SqsTracingUtil;
import io.ballerina.runtime.api.Environment;
import io.ballerina.runtime.api.utils.StringUtils;
import io.ballerina.runtime.api.values.BArray;
import io.ballerina.runtime.api.values.BMap;
import io.ballerina.runtime.api.values.BObject;
import io.ballerina.runtime.api.values.BString;
import io.ballerina.runtime.observability.ObserverContext;

import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.SqsClientBuilder;
import software.amazon.awssdk.services.sqs.model.CancelMessageMoveTaskRequest;
import software.amazon.awssdk.services.sqs.model.CancelMessageMoveTaskResponse;
import software.amazon.awssdk.services.sqs.model.ChangeMessageVisibilityRequest;
import software.amazon.awssdk.services.sqs.model.CreateQueueRequest;
import software.amazon.awssdk.services.sqs.model.CreateQueueResponse;
import software.amazon.awssdk.services.sqs.model.BatchResultErrorEntry;
import software.amazon.awssdk.services.sqs.model.DeleteMessageBatchRequest;
import software.amazon.awssdk.services.sqs.model.DeleteMessageBatchRequestEntry;
import software.amazon.awssdk.services.sqs.model.DeleteMessageBatchResponse;
import software.amazon.awssdk.services.sqs.model.DeleteMessageBatchResultEntry;
import software.amazon.awssdk.services.sqs.model.DeleteMessageRequest;
import software.amazon.awssdk.services.sqs.model.DeleteQueueRequest;
import software.amazon.awssdk.services.sqs.model.GetQueueAttributesRequest;
import software.amazon.awssdk.services.sqs.model.GetQueueAttributesResponse;
import software.amazon.awssdk.services.sqs.model.GetQueueUrlRequest;
import software.amazon.awssdk.services.sqs.model.GetQueueUrlResponse;
import software.amazon.awssdk.services.sqs.model.ListQueueTagsRequest;
import software.amazon.awssdk.services.sqs.model.ListQueueTagsResponse;
import software.amazon.awssdk.services.sqs.model.ListQueuesRequest;
import software.amazon.awssdk.services.sqs.model.ListQueuesResponse;
import software.amazon.awssdk.services.sqs.model.Message;
import software.amazon.awssdk.services.sqs.model.PurgeQueueRequest;
import software.amazon.awssdk.services.sqs.model.ReceiptHandleIsInvalidException;
import software.amazon.awssdk.services.sqs.model.ReceiveMessageRequest;
import software.amazon.awssdk.services.sqs.model.ReceiveMessageResponse;
import software.amazon.awssdk.services.sqs.model.SendMessageBatchRequest;
import software.amazon.awssdk.services.sqs.model.SendMessageBatchRequestEntry;
import software.amazon.awssdk.services.sqs.model.SendMessageBatchResponse;
import software.amazon.awssdk.services.sqs.model.SendMessageBatchResultEntry;
import software.amazon.awssdk.services.sqs.model.SendMessageRequest;
import software.amazon.awssdk.services.sqs.model.SendMessageResponse;
import software.amazon.awssdk.services.sqs.model.SetQueueAttributesRequest;
import software.amazon.awssdk.services.sqs.model.StartMessageMoveTaskRequest;
import software.amazon.awssdk.services.sqs.model.StartMessageMoveTaskResponse;
import software.amazon.awssdk.services.sqs.model.TagQueueRequest;
import software.amazon.awssdk.services.sqs.model.UntagQueueRequest;

/**
 * Representation of {@link software.amazon.awssdk.services.sqs.SqsClient} with
 * utility methods to invoke as inter-op functions.
 */

public class NativeClientAdaptor {
    public static final String NATIVE_SQS_CLIENT = "nativeClient";
    public static final String NATIVE_CLIENT_CLOSED = "nativeClientClosed";

    private NativeClientAdaptor() {
    }

    public static SqsClient createSqsClient(BMap<BString, Object> bConnectionConfig) {
        ConnectionConfig connectionConfig = new ConnectionConfig(bConnectionConfig);
        try {
            return buildSqsClient(connectionConfig);
        } catch (Exception e) {
            // The credentials provider is built before the client, and it is the client
            // that releases it. Hence, it has to be released here when there is no client.
            releaseProvider(connectionConfig, e);
            throw e;
        }
    }

    /**
     * Releases the credentials provider of a configuration whose client could not be
     * built, recording any failure to do so on the originating exception.
     */
    private static void releaseProvider(ConnectionConfig connectionConfig, Exception failure) {
        if (connectionConfig == null) {
            return;
        }
        try {
            ProviderFactory.closeProvider(connectionConfig.credentialsProvider());
        } catch (Exception closeFailure) {
            failure.addSuppressed(closeFailure);
        }
    }

    private static SqsClient buildSqsClient(ConnectionConfig connectionConfig) {
        SqsClientBuilder builder = SqsClient.builder()
                .region(connectionConfig.region())
                .credentialsProvider(connectionConfig.credentialsProvider());
        EndpointConfigUtils.applyEndpointConfig(builder, connectionConfig.endpointConfig());
        return builder.build();
    }

    public static Object init(BObject bClient, BMap<BString, Object> bConnectionConfig) {
        // Registered before anything else so that close() always finds its guard, even if
        // initialization fails part-way through.
        bClient.addNativeData(NATIVE_CLIENT_CLOSED, new AtomicBoolean(false));
        ConnectionConfig connectionConfig = null;
        try {
            connectionConfig = new ConnectionConfig(bConnectionConfig);
            SqsClient nativeClient = buildSqsClient(connectionConfig);
            bClient.addNativeData(NATIVE_SQS_CLIENT, nativeClient);
            SqsEventObserver.attach(bClient, SqsObservabilityConstants.TYPE_CLIENT, connectionConfig.region(),
                    connectionConfig.endpointConfig());
        } catch (Exception e) {
            releaseProvider(connectionConfig, e);
            String errorMsg = String.format("Error occurred while initializing the SQS client: %s",
                    Objects.requireNonNullElse(e.getMessage(), "Unknown error"));
            return CommonUtils.createError(errorMsg, e);
        }
        return null;
    }

    public static Object sendMessage(Environment env, BObject bClient, BString queueUrl, BString messageBody,
            BMap<BString, Object> bConfig) {
        SqsClient sqsClient = (SqsClient) bClient.getNativeData(NATIVE_SQS_CLIENT);
        String destination = SqsEventObserver.queueNameOf(queueUrl.getValue());
        SqsEventObserver observer = SqsEventObserver.of(bClient);
        ObserverContext observerContext = SqsTracingUtil.startCall(env, observer, destination);

        return env.yieldAndRun(() -> {
            SendMessageRequest request = null;
            try {
                request = SendMessageMapper.getNativeSendMessageRequest(queueUrl, messageBody, bConfig);
                SendMessageRequest traced = SqsTracingUtil.injectTraceContext(observerContext, request);
                SqsTracingUtil.tracePublish(observerContext, List.of(messageBody.getValue()),
                        request.messageGroupId());
                SendMessageResponse response = SqsTracingUtil.sendWithFallback(traced, request,
                        sqsClient::sendMessage);
                SqsTracingUtil.tracePublished(observerContext, response.messageId(), response.sequenceNumber());
                observer.published(destination, 1, true,
                        observer.isEnabled() ? SqsEventObserver.sizeOf(request.messageBody()) : 0);
                observer.linkState(true);
                return SendMessageMapper.getNativeSendMessageResponse(response);
            } catch (Exception e) {
                observer.published(destination, request == null ? 0 : 1, false, 0);
                observer.failed(e);
                String msg = "Failed to send message: " + Objects.requireNonNullElse(e.getMessage(), "Unknown error");
                return CommonUtils.createError(msg, e);
            }
        });
    }

    public static Object receiveMessage(Environment env, BObject bClient, BString queueUrl,
            BMap<BString, Object> bConfig) {
        SqsClient sqsClient = (SqsClient) bClient.getNativeData(NATIVE_SQS_CLIENT);
        String destination = SqsEventObserver.queueNameOf(queueUrl.getValue());
        SqsEventObserver observer = SqsEventObserver.of(bClient);
        ObserverContext observerContext = SqsTracingUtil.startCall(env, observer, destination);

        return env.yieldAndRun(() -> {
            try {
                ReceiveMessageRequest request = ReceiveMessageMapper.getNativeReceiveMessageRequest(queueUrl, bConfig);
                ReceiveMessageRequest tracedRequest = SqsTracingUtil.withTraceAttributeNames(request);
                List<String> addedAttributes = tracedRequest == request ? List.of()
                        : SqsTracingUtil.addedTraceAttributes(request.messageAttributeNames());
                ReceiveMessageResponse response = sqsClient.receiveMessage(tracedRequest);
                Instant receivedAt = observer.now();
                observer.linkState(true);
                List<Message> messages = response.messages();
                SqsTracingUtil.traceReceive(observerContext, messages);
                Map<String, String> receiveContext = SqsTracingUtil.traceContextOfCall(observerContext);
                List<Message> forApplication = new ArrayList<>(messages.size());
                for (Message message : messages) {
                    observer.received(destination, message, request.visibilityTimeout(), receiveContext, receivedAt);
                    forApplication.add(SqsTracingUtil.withoutAddedAttributes(message, addedAttributes));
                }
                if (!addedAttributes.isEmpty()) {
                    response = response.toBuilder().messages(forApplication).build();
                }
                return ReceiveMessageMapper.getNativeReceiveMessageResponse(response);
            } catch (Exception e) {
                observer.failed(e);
                String msg = "Failed to receive message: "
                        + Objects.requireNonNullElse(e.getMessage(), "Unknown error");
                return CommonUtils.createError(msg, e);
            }
        });
    }

    public static Object deleteMessage(Environment env, BObject bClient, BString queueUrl, BString receiptHandle) {
        SqsClient sqsClient = (SqsClient) bClient.getNativeData(NATIVE_SQS_CLIENT);
        String destination = SqsEventObserver.queueNameOf(queueUrl.getValue());
        SqsEventObserver observer = SqsEventObserver.of(bClient);
        ObserverContext observerContext = SqsTracingUtil.startCall(env, observer, destination);
        SqsTracingUtil.traceSettlement(observerContext, observer, receiptHandle.getValue());

        return env.yieldAndRun(() -> {
            observer.operationStarted(receiptHandle.getValue());
            try {
                DeleteMessageRequest request = DeleteMessageRequest.builder()
                        .queueUrl(queueUrl.getValue())
                        .receiptHandle(receiptHandle.getValue())
                        .build();
                sqsClient.deleteMessage(request);
                SqsTracingUtil.traceSettled(observerContext, SqsObservabilityConstants.OUTCOME_ACCEPTED, null);
                observer.settled(destination, receiptHandle.getValue(), SqsObservabilityConstants.OUTCOME_ACCEPTED,
                        null);
                observer.linkState(true);
                return null;
            } catch (Exception e) {
                SqsTracingUtil.traceSettled(observerContext, SqsObservabilityConstants.OUTCOME_ACCEPTED, e);
                observer.settled(destination, receiptHandle.getValue(), SqsObservabilityConstants.OUTCOME_ACCEPTED,
                        e);
                observer.failed(e);
                String msg = "Failed to delete message: " + Objects.requireNonNullElse(e.getMessage(), "Unknown error");
                return CommonUtils.createError(msg, e);
            } finally {
                observer.operationFinished(receiptHandle.getValue());
            }
        });
    }

    public static Object sendMessageBatch(Environment env, BObject bClient, BString queueurl, BArray bEntries) {
        SqsClient sqsClient = (SqsClient) bClient.getNativeData(NATIVE_SQS_CLIENT);
        String destination = SqsEventObserver.queueNameOf(queueurl.getValue());
        SqsEventObserver observer = SqsEventObserver.of(bClient);
        ObserverContext observerContext = SqsTracingUtil.startCall(env, observer, destination);

        return env.yieldAndRun(() -> {
            SendMessageBatchRequest request = null;
            try {
                request = SendMessageBatchMapper.getNativeSendMessageBatchRequest(queueurl, bEntries);
                SendMessageBatchRequest traced = SqsTracingUtil.injectTraceContext(observerContext, request);
                SqsTracingUtil.tracePublish(observerContext,
                        request.entries().stream().map(SendMessageBatchRequestEntry::messageBody).toList(), null);
                SendMessageBatchResponse response = SqsTracingUtil.sendBatchWithFallback(traced, request,
                        sqsClient::sendMessageBatch);
                long bytes = 0;
                if (observer.isEnabled()) {
                    Map<String, String> bodies = new HashMap<>();
                    for (SendMessageBatchRequestEntry entry : request.entries()) {
                        bodies.put(entry.id(), entry.messageBody());
                    }
                    for (SendMessageBatchResultEntry entry : response.successful()) {
                        bytes += SqsEventObserver.sizeOf(bodies.get(entry.id()));
                    }
                }
                observer.published(destination, response.successful().size(), true, bytes);
                observer.published(destination, response.failed().size(), false, 0);
                observer.linkState(true);
                return SendMessageBatchMapper.getNativeSendMessageBatchResponse(response);
            } catch (Exception e) {
                observer.published(destination, request == null ? 0 : request.entries().size(), false, 0);
                observer.failed(e);
                String msg = "Failed to send batch message: "
                        + Objects.requireNonNullElse(e.getMessage(), "Unknown error");
                return CommonUtils.createError(msg, e);
            }
        });
    }

    public static Object deleteMessageBatch(Environment env, BObject bClient, BString queueUrl, BArray bEntries) {
        SqsClient sqsClient = (SqsClient) bClient.getNativeData(NATIVE_SQS_CLIENT);
        String destination = SqsEventObserver.queueNameOf(queueUrl.getValue());
        SqsEventObserver observer = SqsEventObserver.of(bClient);
        ObserverContext observerContext = SqsTracingUtil.startCall(env, observer, destination);

        return env.yieldAndRun(() -> {
            DeleteMessageBatchRequest request = null;
            try {
                request = DeleteMessageBatchMapper.getNativeDeleteMessageBatchRequest(queueUrl, bEntries);
                Map<String, String> receiptHandles = new HashMap<>();
                if (observer.isEnabled()) {
                    for (DeleteMessageBatchRequestEntry entry : request.entries()) {
                        receiptHandles.put(entry.id(), entry.receiptHandle());
                        observer.operationStarted(entry.receiptHandle());
                    }
                    SqsTracingUtil.traceBatchSettlement(observerContext, observer,
                            List.copyOf(receiptHandles.values()));
                }
                DeleteMessageBatchResponse response = sqsClient.deleteMessageBatch(request);
                SqsTracingUtil.traceBatchSettled(observerContext, response.successful().size(),
                        request.entries().size(), null);
                for (DeleteMessageBatchResultEntry entry : response.successful()) {
                    observer.settled(destination, receiptHandles.get(entry.id()),
                            SqsObservabilityConstants.OUTCOME_ACCEPTED, null);
                }
                for (BatchResultErrorEntry entry : response.failed()) {
                    observer.settled(destination, receiptHandles.get(entry.id()),
                            SqsObservabilityConstants.OUTCOME_ACCEPTED, batchEntryError(entry));
                }
                observer.linkState(true);
                return DeleteMessageBatchMapper.getNativeDeleteMessageBatchResponse(response);
            } catch (Exception e) {
                if (request != null) {
                    for (DeleteMessageBatchRequestEntry entry : request.entries()) {
                        observer.settled(destination, entry.receiptHandle(),
                                SqsObservabilityConstants.OUTCOME_ACCEPTED, e);
                    }
                }
                observer.failed(e);
                String msg = "Failed to delete batch message: "
                        + Objects.requireNonNullElse(e.getMessage(), "Unknown error");
                return CommonUtils.createError(msg, e);
            } finally {
                if (request != null && observer.isEnabled()) {
                    for (DeleteMessageBatchRequestEntry entry : request.entries()) {
                        observer.operationFinished(entry.receiptHandle());
                    }
                }
            }
        });
    }

    // The error of one failed entry of a batch, as the exception SQS raises for the same code on a single call
    private static Exception batchEntryError(BatchResultErrorEntry entry) {
        String message = Objects.requireNonNullElse(entry.message(), entry.code());
        if ("ReceiptHandleIsInvalid".equals(entry.code())) {
            return ReceiptHandleIsInvalidException.builder().message(message).build();
        }
        return new IllegalStateException(message);
    }

    public static Object createQueue(Environment env, BObject bClient, BString queueName,
            BMap<BString, Object> bConfig) {
        SqsClient sqsClient = (SqsClient) bClient.getNativeData(NATIVE_SQS_CLIENT);
        SqsEventObserver observer = SqsEventObserver.of(bClient);
        SqsTracingUtil.startCall(env, observer, queueName.getValue());

        return env.yieldAndRun(() -> {
            try {
                CreateQueueRequest request = CreateQueueMapper.getNativeCreateQueueRequest(queueName, bConfig);
                CreateQueueResponse response = sqsClient.createQueue(request);
                observer.linkState(true);
                return StringUtils.fromString(response.queueUrl());
            } catch (Exception e) {
                observer.failed(e);
                String msg = "Failed to create queue: " + Objects.requireNonNullElse(e.getMessage(), "Unknown error");
                return CommonUtils.createError(msg, e);
            }
        });

    }

    public static Object deleteQueue(Environment env, BObject bClient, BString queueUrl) {
        SqsClient sqsClient = (SqsClient) bClient.getNativeData(NATIVE_SQS_CLIENT);
        SqsEventObserver observer = SqsEventObserver.of(bClient);
        SqsTracingUtil.startCall(env, observer, SqsEventObserver.queueNameOf(queueUrl.getValue()));

        return env.yieldAndRun(() -> {
            try {
                DeleteQueueRequest request = DeleteQueueRequest.builder()
                        .queueUrl(queueUrl.getValue())
                        .build();
                sqsClient.deleteQueue(request);
                observer.linkState(true);
                return null;
            } catch (Exception e) {
                observer.failed(e);
                String msg = "Failed to delete queue: " + Objects.requireNonNullElse(e.getMessage(), "Unknown error");
                return CommonUtils.createError(msg, e);
            }
        });
    }

    public static Object getQueueUrl(Environment env, BObject bClient, BString queueName,
            BMap<BString, Object> bConfig) {
        SqsClient sqsClient = (SqsClient) bClient.getNativeData(NATIVE_SQS_CLIENT);
        SqsEventObserver observer = SqsEventObserver.of(bClient);
        SqsTracingUtil.startCall(env, observer, queueName.getValue());

        return env.yieldAndRun(() -> {
            try {
                GetQueueUrlRequest request = GetQueueUrlMapper.getNativeGetQueueUrlRequest(queueName, bConfig);
                GetQueueUrlResponse response = sqsClient.getQueueUrl(request);
                observer.linkState(true);
                return StringUtils.fromString(response.queueUrl());
            } catch (Exception e) {
                observer.failed(e);
                String msg = "Failed to get queue URL: " + Objects.requireNonNullElse(e.getMessage(), "Unknown error");
                return CommonUtils.createError(msg, e);
            }
        });
    }

    public static Object listQueues(Environment env, BObject bClient, BMap<BString, Object> bConfig) {
        SqsClient sqsClient = (SqsClient) bClient.getNativeData(NATIVE_SQS_CLIENT);
        SqsEventObserver observer = SqsEventObserver.of(bClient);
        SqsTracingUtil.startCall(env, observer, null);

        return env.yieldAndRun(() -> {
            try {
                ListQueuesRequest request = ListQueuesMapper.getNativeListQueuesRequest(bConfig);
                ListQueuesResponse response = sqsClient.listQueues(request);
                observer.linkState(true);
                return ListQueuesMapper.getNativeListQueuesResponse(response);
            } catch (Exception e) {
                observer.failed(e);
                String msg = "Failed to list queues: " + Objects.requireNonNullElse(e.getMessage(), "Unknown error");
                return CommonUtils.createError(msg, e);
            }
        });
    }

    public static Object getQueueAttributes(Environment env, BObject bClient, BString queueUrl,
            BMap<BString, Object> bConfig) {
        SqsClient sqsClient = (SqsClient) bClient.getNativeData(NATIVE_SQS_CLIENT);
        SqsEventObserver observer = SqsEventObserver.of(bClient);
        SqsTracingUtil.startCall(env, observer, SqsEventObserver.queueNameOf(queueUrl.getValue()));

        return env.yieldAndRun(() -> {
            try {
                GetQueueAttributesRequest request = GetQueueAttributesMapper
                        .getNativeGetQueueAttributesRequest(queueUrl, bConfig);
                GetQueueAttributesResponse response = sqsClient.getQueueAttributes(request);
                observer.linkState(true);
                return GetQueueAttributesMapper.getNativeGetQueueAttributesResponse(response);
            } catch (Exception e) {
                observer.failed(e);
                String msg = "Failed to get queue attributes: "
                        + Objects.requireNonNullElse(e.getMessage(), "Unknown error");
                return CommonUtils.createError(msg, e);
            }
        });
    }

    public static Object setQueueAttributes(Environment env, BObject bClient, BString queueUrl,
            BMap<BString, Object> bQueueAttributes) {
        SqsClient sqsClient = (SqsClient) bClient.getNativeData(NATIVE_SQS_CLIENT);
        SqsEventObserver observer = SqsEventObserver.of(bClient);
        SqsTracingUtil.startCall(env, observer, SqsEventObserver.queueNameOf(queueUrl.getValue()));

        return env.yieldAndRun(() -> {
            try {
                SetQueueAttributesRequest request = SetQueueAttributesMapper
                        .getNativeSetQueueAttributesRequest(queueUrl, bQueueAttributes);
                sqsClient.setQueueAttributes(request);
                observer.linkState(true);
                return null;
            } catch (Exception e) {
                observer.failed(e);
                String msg = "Failed to set queue attributes: "
                        + Objects.requireNonNullElse(e.getMessage(), "Unknown error");
                return CommonUtils.createError(msg, e);
            }
        });

    }

    public static Object changeMessageVisibility(Environment env, BObject bClient, BString queueUrl,
            BString receiptHandle, long visibilityTimeout) {
        SqsClient sqsClient = (SqsClient) bClient.getNativeData(NATIVE_SQS_CLIENT);
        String destination = SqsEventObserver.queueNameOf(queueUrl.getValue());
        SqsEventObserver observer = SqsEventObserver.of(bClient);
        ObserverContext observerContext = SqsTracingUtil.startCall(env, observer, destination);
        // A visibility timeout of zero returns the message to the queue at once: a release
        boolean release = visibilityTimeout == 0;
        if (release) {
            SqsTracingUtil.traceSettlement(observerContext, observer, receiptHandle.getValue());
        }

        return env.yieldAndRun(() -> {
            observer.operationStarted(receiptHandle.getValue());
            try {
                ChangeMessageVisibilityRequest request = ChangeMessageVisibilityRequest.builder()
                        .queueUrl(queueUrl.getValue())
                        .receiptHandle(receiptHandle.getValue())
                        .visibilityTimeout((int) visibilityTimeout)
                        .build();
                sqsClient.changeMessageVisibility(request);
                if (release) {
                    SqsTracingUtil.traceSettled(observerContext, SqsObservabilityConstants.OUTCOME_RELEASED, null);
                    observer.settled(destination, receiptHandle.getValue(),
                            SqsObservabilityConstants.OUTCOME_RELEASED, null);
                } else {
                    observer.visibilityChanged(receiptHandle.getValue(), visibilityTimeout);
                }
                observer.linkState(true);
                return null;

            } catch (Exception e) {
                // Only a receipt handle that no longer holds the message is counted: SQS delivers it again
                if (release) {
                    SqsTracingUtil.traceSettled(observerContext, SqsObservabilityConstants.OUTCOME_RELEASED, e);
                }
                observer.settled(destination, receiptHandle.getValue(), SqsObservabilityConstants.OUTCOME_RELEASED,
                        e);
                observer.failed(e);
                String msg = "Failed to change message visibility: "
                        + Objects.requireNonNullElse(e.getMessage(), "Unknown error");
                return CommonUtils.createError(msg, e);
            } finally {
                observer.operationFinished(receiptHandle.getValue());
            }
        });
    }

    public static Object purgeQueue(Environment env, BObject bClient, BString queueurl) {
        SqsClient sqsClient = (SqsClient) bClient.getNativeData(NATIVE_SQS_CLIENT);
        SqsEventObserver observer = SqsEventObserver.of(bClient);
        SqsTracingUtil.startCall(env, observer, SqsEventObserver.queueNameOf(queueurl.getValue()));

        return env.yieldAndRun(() -> {
            try {
                PurgeQueueRequest request = PurgeQueueRequest.builder()
                        .queueUrl(queueurl.getValue())
                        .build();
                sqsClient.purgeQueue(request);
                observer.linkState(true);
                return null;
            } catch (Exception e) {
                observer.failed(e);
                String msg = "Failed to purge queue: " + Objects.requireNonNullElse(e.getMessage(), "Unknown error");
                return CommonUtils.createError(msg, e);
            }

        });
    }

    public static Object tagQueue(Environment env, BObject bClient, BString queueUrl, BMap<BString, Object> bTags) {
        SqsClient sqsClient = (SqsClient) bClient.getNativeData(NATIVE_SQS_CLIENT);
        SqsEventObserver observer = SqsEventObserver.of(bClient);
        SqsTracingUtil.startCall(env, observer, SqsEventObserver.queueNameOf(queueUrl.getValue()));

        return env.yieldAndRun(() -> {
            try {
                Map<String, String> tags = new HashMap<>();
                for (var entrySet : bTags.entrySet()) {
                    BString tagKey = (BString) entrySet.getKey();
                    Object value = entrySet.getValue();
                    if (value != null) {
                        tags.put(tagKey.getValue(), value.toString());
                    }
                }
                TagQueueRequest request = TagQueueRequest.builder()
                        .queueUrl(queueUrl.getValue())
                        .tags(tags)
                        .build();
                sqsClient.tagQueue(request);
                observer.linkState(true);
                return null;
            } catch (Exception e) {
                observer.failed(e);
                String msg = "Failed to tag queue: " + Objects.requireNonNullElse(e.getMessage(), "Unknown error");
                return CommonUtils.createError(msg, e);
            }
        });
    }

    public static Object untagQueue(Environment env, BObject bClient, BString queueUrl, BArray bTagKeys) {
        SqsClient sqsClient = (SqsClient) bClient.getNativeData(NATIVE_SQS_CLIENT);
        SqsEventObserver observer = SqsEventObserver.of(bClient);
        SqsTracingUtil.startCall(env, observer, SqsEventObserver.queueNameOf(queueUrl.getValue()));

        return env.yieldAndRun(() -> {
            try {
                List<String> tagKeys = new ArrayList<>();
                for (int i = 0; i < bTagKeys.size(); i++) {
                    Object val = bTagKeys.get(i);
                    if (val instanceof BString bString) {
                        tagKeys.add(bString.getValue());
                    }
                }
                UntagQueueRequest request = UntagQueueRequest.builder()
                        .queueUrl(queueUrl.getValue())
                        .tagKeys(tagKeys)
                        .build();
                sqsClient.untagQueue(request);
                observer.linkState(true);
                return null;
            } catch (Exception e) {
                observer.failed(e);
                String msg = "Failed to untag queue: " + Objects.requireNonNullElse(e.getMessage(), "Unknown error");
                return CommonUtils.createError(msg, e);
            }
        });
    }

    public static Object listQueueTags(Environment env, BObject bClient, BString queueUrl) {
        SqsClient sqsClient = (SqsClient) bClient.getNativeData(NATIVE_SQS_CLIENT);
        SqsEventObserver observer = SqsEventObserver.of(bClient);
        SqsTracingUtil.startCall(env, observer, SqsEventObserver.queueNameOf(queueUrl.getValue()));

        return env.yieldAndRun(() -> {
            try {
                ListQueueTagsRequest request = ListQueueTagsRequest.builder()
                        .queueUrl(queueUrl.getValue())
                        .build();
                ListQueueTagsResponse response = sqsClient.listQueueTags(request);
                observer.linkState(true);
                return ListQueueTagsMapper.getNativeListQueueTagsResponse(response);
            } catch (Exception e) {
                observer.failed(e);
                String msg = "Failed to list queue tags: "
                        + Objects.requireNonNullElse(e.getMessage(), "Unknown error");
                return CommonUtils.createError(msg, e);
            }
        });
    }

    public static Object startMessageMoveTask(Environment env, BObject bClient, BString sourceArn,
            BMap<BString, Object> bConfig) {
        SqsClient sqsClient = (SqsClient) bClient.getNativeData(NATIVE_SQS_CLIENT);
        SqsEventObserver observer = SqsEventObserver.of(bClient);
        SqsTracingUtil.startCall(env, observer, SqsEventObserver.queueNameOf(sourceArn.getValue()));

        return env.yieldAndRun(() -> {
            try {
                StartMessageMoveTaskRequest request = StartMessageMoveTaskMapper
                        .getNativeStartMessageMoveTaskRequest(sourceArn, bConfig);
                StartMessageMoveTaskResponse response = sqsClient.startMessageMoveTask(request);
                observer.linkState(true);
                return StartMessageMoveTaskMapper.getNativeStartMessageMoveTaskResponse(response);
            } catch (Exception e) {
                observer.failed(e);
                String msg = "Failed to start message move task: "
                        + Objects.requireNonNullElse(e.getMessage(), "Unknown error");
                return CommonUtils.createError(msg, e);
            }
        });
    }

    public static Object cancelMessageMoveTask(Environment env, BObject bClient, BString taskHandle) {
        SqsClient sqsClient = (SqsClient) bClient.getNativeData(NATIVE_SQS_CLIENT);
        SqsEventObserver observer = SqsEventObserver.of(bClient);
        SqsTracingUtil.startCall(env, observer, null);

        return env.yieldAndRun(() -> {
            try {
                CancelMessageMoveTaskRequest request = CancelMessageMoveTaskRequest.builder()
                        .taskHandle(taskHandle.getValue())
                        .build();
                CancelMessageMoveTaskResponse response = sqsClient.cancelMessageMoveTask(request);
                observer.linkState(true);
                return CancelMessageMoveTaskMapper.getNativeCancelMessageMoveTaskResponse(response);
            } catch (Exception e) {
                observer.failed(e);
                String msg = "Failed to cancel message move task: "
                        + Objects.requireNonNullElse(e.getMessage(), "Unknown error");
                return CommonUtils.createError(msg, e);
            }
        });
    }

    public static Object close(Environment env, BObject bClient) {
        if (!(bClient.getNativeData(NATIVE_CLIENT_CLOSED) instanceof AtomicBoolean closed)
                || !closed.compareAndSet(false, true)) {
            return null;
        }
        SqsEventObserver observer = SqsEventObserver.of(bClient);
        observer.tagRuntimeCall(env, null);
        Object client = bClient.getNativeData(NATIVE_SQS_CLIENT);
        try {
            if (client instanceof SqsClient sqsClient) {
                // This also releases the configured credentials provider, along with any
                // STS/SSO client and background refresh thread it holds.
                sqsClient.close();
            }
            // Clear the stale reference
            bClient.addNativeData(NATIVE_SQS_CLIENT, null);
        } catch (Exception e) {
            String errorMsg = String.format("Error occurred while closing the SQS client: %s",
                    Objects.requireNonNullElse(e.getMessage(), "Unknown error"));
            return CommonUtils.createError(errorMsg, e);
        } finally {
            observer.closed();
        }
        return null;
    }
}
