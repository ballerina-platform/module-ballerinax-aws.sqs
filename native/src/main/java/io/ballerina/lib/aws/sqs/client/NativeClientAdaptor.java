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

import java.math.RoundingMode;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;

import io.ballerina.lib.aws.ClientConfigUtils;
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
import io.ballerina.runtime.api.Environment;
import io.ballerina.runtime.api.utils.StringUtils;
import io.ballerina.runtime.api.values.BArray;
import io.ballerina.runtime.api.values.BDecimal;
import io.ballerina.runtime.api.values.BMap;
import io.ballerina.runtime.api.values.BObject;
import io.ballerina.runtime.api.values.BString;

import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.SqsClientBuilder;
import software.amazon.awssdk.services.sqs.model.CancelMessageMoveTaskRequest;
import software.amazon.awssdk.services.sqs.model.CancelMessageMoveTaskResponse;
import software.amazon.awssdk.services.sqs.model.ChangeMessageVisibilityRequest;
import software.amazon.awssdk.services.sqs.model.CreateQueueRequest;
import software.amazon.awssdk.services.sqs.model.CreateQueueResponse;
import software.amazon.awssdk.services.sqs.model.DeleteMessageBatchRequest;
import software.amazon.awssdk.services.sqs.model.DeleteMessageBatchResponse;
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
import software.amazon.awssdk.services.sqs.model.PurgeQueueRequest;
import software.amazon.awssdk.services.sqs.model.ReceiveMessageRequest;
import software.amazon.awssdk.services.sqs.model.ReceiveMessageResponse;
import software.amazon.awssdk.services.sqs.model.SendMessageBatchRequest;
import software.amazon.awssdk.services.sqs.model.SendMessageBatchResponse;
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
    public static final String NATIVE_CLIENT_TIMEOUT = "nativeClientTimeout";
    private static final BString TIMEOUT = StringUtils.fromString("timeout");
    private static final BString WAIT_TIME_SECONDS = StringUtils.fromString("waitTimeSeconds");

    private NativeClientAdaptor() {
    }

    /**
     * Creates the native SQS client from a connection configuration that is already read, so that its
     * client settings are validated only once. Ballerina resolves the signatures of this class at compile
     * time, so they take this package's {@link ConnectionConfig} and not the shared library's types.
     */
    public static SqsClient createSqsClient(ConnectionConfig connectionConfig) {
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

    /**
     * Reads the optional {@code timeout} (in seconds) of a connection configuration whose client settings
     * are already validated by {@code ClientSettings.from}, which keeps its value private to the shared library.
     *
     * The value is converted the way it takes effect, so that it is compared with a wait time correctly: the shared
     * library rounds it to nanoseconds, and the SDK's HTTP client then truncates it to whole milliseconds.
     *
     * @return the timeout, or {@code null} when it is not set
     */
    public static Duration getTimeout(BMap<BString, Object> bConnectionConfig) {
        if (bConnectionConfig.get(TIMEOUT) instanceof BDecimal timeout) {
            Duration applied = Duration.ofNanos(timeout.decimalValue().movePointRight(9)
                    .setScale(0, RoundingMode.HALF_UP).longValueExact());
            return Duration.ofMillis(applied.toMillis());
        }
        return null;
    }

    static SqsClient buildSqsClient(ConnectionConfig connectionConfig) {
        SqsClientBuilder builder = SqsClient.builder()
                .region(connectionConfig.region())
                .credentialsProvider(connectionConfig.credentialsProvider());
        EndpointConfigUtils.applyEndpointConfig(builder, connectionConfig.endpointConfig());
        ClientConfigUtils.applyClientConfig(builder, connectionConfig.settings());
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
            bClient.addNativeData(NATIVE_CLIENT_TIMEOUT, getTimeout(bConnectionConfig));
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

        return env.yieldAndRun(() -> {
            try {
                SendMessageRequest request = SendMessageMapper.getNativeSendMessageRequest(queueUrl, messageBody,
                        bConfig);
                SendMessageResponse response = sqsClient.sendMessage(request);
                return SendMessageMapper.getNativeSendMessageResponse(response);
            } catch (Exception e) {
                String msg = "Failed to send message: " + Objects.requireNonNullElse(e.getMessage(), "Unknown error");
                return CommonUtils.createError(msg, e);
            }
        });
    }

    public static Object receiveMessage(Environment env, BObject bClient, BString queueUrl,
            BMap<BString, Object> bConfig) {
        SqsClient sqsClient = (SqsClient) bClient.getNativeData(NATIVE_SQS_CLIENT);
        String timeoutConflict = waitTimeConflict(bClient, bConfig);
        if (timeoutConflict != null) {
            return CommonUtils.createError(timeoutConflict);
        }

        return env.yieldAndRun(() -> {
            try {
                ReceiveMessageRequest request = ReceiveMessageMapper.getNativeReceiveMessageRequest(queueUrl, bConfig);
                ReceiveMessageResponse response = sqsClient.receiveMessage(request);
                return ReceiveMessageMapper.getNativeReceiveMessageResponse(response);
            } catch (Exception e) {
                String msg = "Failed to receive message: "
                        + Objects.requireNonNullElse(e.getMessage(), "Unknown error");
                return CommonUtils.createError(msg, e);
            }
        });
    }

    /**
     * Describes why a long-poll receive cannot complete within the client timeout, or returns null if it can.
     * The timeout bounds the socket read, and the receive holds the connection open for the whole wait time,
     * plus the network round trip, so a call whose timeout does not exceed the wait time by at least
     * {@link CommonUtils#TIMEOUT_MARGIN} would only fail with a generic timeout error.
     */
    private static String waitTimeConflict(BObject bClient, BMap<BString, Object> bConfig) {
        if (!(bClient.getNativeData(NATIVE_CLIENT_TIMEOUT) instanceof Duration timeout)
                || bConfig == null || !bConfig.containsKey(WAIT_TIME_SECONDS)) {
            return null;
        }
        long waitTimeSeconds = bConfig.getIntValue(WAIT_TIME_SECONDS);
        if (timeout.compareTo(Duration.ofSeconds(waitTimeSeconds).plus(CommonUtils.TIMEOUT_MARGIN)) >= 0) {
            return null;
        }
        return "Invalid configuration: 'waitTimeSeconds' (" + waitTimeSeconds + " seconds) must be at least "
                + CommonUtils.TIMEOUT_MARGIN.toSeconds() + " second less than the client 'timeout' ("
                + timeout.toMillis() / 1000.0 + " seconds), as a long-poll response arrives only after the "
                + "full wait plus the network round trip";
    }

    public static Object deleteMessage(Environment env, BObject bClient, BString queueUrl, BString receiptHandle) {
        SqsClient sqsClient = (SqsClient) bClient.getNativeData(NATIVE_SQS_CLIENT);

        return env.yieldAndRun(() -> {
            try {
                DeleteMessageRequest request = DeleteMessageRequest.builder()
                        .queueUrl(queueUrl.getValue())
                        .receiptHandle(receiptHandle.getValue())
                        .build();
                sqsClient.deleteMessage(request);
                return null;
            } catch (Exception e) {
                String msg = "Failed to delete message: " + Objects.requireNonNullElse(e.getMessage(), "Unknown error");
                return CommonUtils.createError(msg, e);
            }
        });
    }

    public static Object sendMessageBatch(Environment env, BObject bClient, BString queueurl, BArray bEntries) {
        SqsClient sqsClient = (SqsClient) bClient.getNativeData(NATIVE_SQS_CLIENT);

        return env.yieldAndRun(() -> {
            try {
                SendMessageBatchRequest request = SendMessageBatchMapper.getNativeSendMessageBatchRequest(queueurl,
                        bEntries);
                SendMessageBatchResponse response = sqsClient.sendMessageBatch(request);
                return SendMessageBatchMapper.getNativeSendMessageBatchResponse(response);
            } catch (Exception e) {
                String msg = "Failed to send batch message: "
                        + Objects.requireNonNullElse(e.getMessage(), "Unknown error");
                return CommonUtils.createError(msg, e);
            }
        });
    }

    public static Object deleteMessageBatch(Environment env, BObject bClient, BString queueUrl, BArray bEntries) {
        SqsClient sqsClient = (SqsClient) bClient.getNativeData(NATIVE_SQS_CLIENT);

        return env.yieldAndRun(() -> {
            try {
                DeleteMessageBatchRequest request = DeleteMessageBatchMapper
                        .getNativeDeleteMessageBatchRequest(queueUrl, bEntries);
                DeleteMessageBatchResponse response = sqsClient.deleteMessageBatch(request);
                return DeleteMessageBatchMapper.getNativeDeleteMessageBatchResponse(response);
            } catch (Exception e) {
                String msg = "Failed to delete batch message: "
                        + Objects.requireNonNullElse(e.getMessage(), "Unknown error");
                return CommonUtils.createError(msg, e);
            }
        });
    }

    public static Object createQueue(Environment env, BObject bClient, BString queueName,
            BMap<BString, Object> bConfig) {
        SqsClient sqsClient = (SqsClient) bClient.getNativeData(NATIVE_SQS_CLIENT);

        return env.yieldAndRun(() -> {
            try {
                CreateQueueRequest request = CreateQueueMapper.getNativeCreateQueueRequest(queueName, bConfig);
                CreateQueueResponse response = sqsClient.createQueue(request);
                return StringUtils.fromString(response.queueUrl());
            } catch (Exception e) {
                String msg = "Failed to create queue: " + Objects.requireNonNullElse(e.getMessage(), "Unknown error");
                return CommonUtils.createError(msg, e);
            }
        });

    }

    public static Object deleteQueue(Environment env, BObject bClient, BString queueUrl) {
        SqsClient sqsClient = (SqsClient) bClient.getNativeData(NATIVE_SQS_CLIENT);

        return env.yieldAndRun(() -> {
            try {
                DeleteQueueRequest request = DeleteQueueRequest.builder()
                        .queueUrl(queueUrl.getValue())
                        .build();
                sqsClient.deleteQueue(request);
                return null;
            } catch (Exception e) {
                String msg = "Failed to delete queue: " + Objects.requireNonNullElse(e.getMessage(), "Unknown error");
                return CommonUtils.createError(msg, e);
            }
        });
    }

    public static Object getQueueUrl(Environment env, BObject bClient, BString queueName,
            BMap<BString, Object> bConfig) {
        SqsClient sqsClient = (SqsClient) bClient.getNativeData(NATIVE_SQS_CLIENT);

        return env.yieldAndRun(() -> {
            try {
                GetQueueUrlRequest request = GetQueueUrlMapper.getNativeGetQueueUrlRequest(queueName, bConfig);
                GetQueueUrlResponse response = sqsClient.getQueueUrl(request);
                return StringUtils.fromString(response.queueUrl());
            } catch (Exception e) {
                String msg = "Failed to get queue URL: " + Objects.requireNonNullElse(e.getMessage(), "Unknown error");
                return CommonUtils.createError(msg, e);
            }
        });
    }

    public static Object listQueues(Environment env, BObject bClient, BMap<BString, Object> bConfig) {
        SqsClient sqsClient = (SqsClient) bClient.getNativeData(NATIVE_SQS_CLIENT);

        return env.yieldAndRun(() -> {
            try {
                ListQueuesRequest request = ListQueuesMapper.getNativeListQueuesRequest(bConfig);
                ListQueuesResponse response = sqsClient.listQueues(request);
                return ListQueuesMapper.getNativeListQueuesResponse(response);
            } catch (Exception e) {
                String msg = "Failed to list queues: " + Objects.requireNonNullElse(e.getMessage(), "Unknown error");
                return CommonUtils.createError(msg, e);
            }
        });
    }

    public static Object getQueueAttributes(Environment env, BObject bClient, BString queueUrl,
            BMap<BString, Object> bConfig) {
        SqsClient sqsClient = (SqsClient) bClient.getNativeData(NATIVE_SQS_CLIENT);

        return env.yieldAndRun(() -> {
            try {
                GetQueueAttributesRequest request = GetQueueAttributesMapper
                        .getNativeGetQueueAttributesRequest(queueUrl, bConfig);
                GetQueueAttributesResponse response = sqsClient.getQueueAttributes(request);
                return GetQueueAttributesMapper.getNativeGetQueueAttributesResponse(response);
            } catch (Exception e) {
                String msg = "Failed to get queue attributes: "
                        + Objects.requireNonNullElse(e.getMessage(), "Unknown error");
                return CommonUtils.createError(msg, e);
            }
        });
    }

    public static Object setQueueAttributes(Environment env, BObject bClient, BString queueUrl,
            BMap<BString, Object> bQueueAttributes) {
        SqsClient sqsClient = (SqsClient) bClient.getNativeData(NATIVE_SQS_CLIENT);

        return env.yieldAndRun(() -> {
            try {
                SetQueueAttributesRequest request = SetQueueAttributesMapper
                        .getNativeSetQueueAttributesRequest(queueUrl, bQueueAttributes);
                sqsClient.setQueueAttributes(request);
                return null;
            } catch (Exception e) {
                String msg = "Failed to set queue attributes: "
                        + Objects.requireNonNullElse(e.getMessage(), "Unknown error");
                return CommonUtils.createError(msg, e);
            }
        });

    }

    public static Object changeMessageVisibility(Environment env, BObject bClient, BString queueUrl,
            BString receiptHandle, long visibilityTimeout) {
        SqsClient sqsClient = (SqsClient) bClient.getNativeData(NATIVE_SQS_CLIENT);

        return env.yieldAndRun(() -> {
            try {
                ChangeMessageVisibilityRequest request = ChangeMessageVisibilityRequest.builder()
                        .queueUrl(queueUrl.getValue())
                        .receiptHandle(receiptHandle.getValue())
                        .visibilityTimeout((int) visibilityTimeout)
                        .build();
                sqsClient.changeMessageVisibility(request);
                return null;

            } catch (Exception e) {
                String msg = "Failed to change message visibility: "
                        + Objects.requireNonNullElse(e.getMessage(), "Unknown error");
                return CommonUtils.createError(msg, e);
            }
        });
    }

    public static Object purgeQueue(Environment env, BObject bClient, BString queueurl) {
        SqsClient sqsClient = (SqsClient) bClient.getNativeData(NATIVE_SQS_CLIENT);

        return env.yieldAndRun(() -> {
            try {
                PurgeQueueRequest request = PurgeQueueRequest.builder()
                        .queueUrl(queueurl.getValue())
                        .build();
                sqsClient.purgeQueue(request);
                return null;
            } catch (Exception e) {
                String msg = "Failed to purge queue: " + Objects.requireNonNullElse(e.getMessage(), "Unknown error");
                return CommonUtils.createError(msg, e);
            }

        });
    }

    public static Object tagQueue(Environment env, BObject bClient, BString queueUrl, BMap<BString, Object> bTags) {
        SqsClient sqsClient = (SqsClient) bClient.getNativeData(NATIVE_SQS_CLIENT);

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
                return null;
            } catch (Exception e) {
                String msg = "Failed to tag queue: " + Objects.requireNonNullElse(e.getMessage(), "Unknown error");
                return CommonUtils.createError(msg, e);
            }
        });
    }

    public static Object untagQueue(Environment env, BObject bClient, BString queueUrl, BArray bTagKeys) {
        SqsClient sqsClient = (SqsClient) bClient.getNativeData(NATIVE_SQS_CLIENT);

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
                return null;
            } catch (Exception e) {
                String msg = "Failed to untag queue: " + Objects.requireNonNullElse(e.getMessage(), "Unknown error");
                return CommonUtils.createError(msg, e);
            }
        });
    }

    public static Object listQueueTags(Environment env, BObject bClient, BString queueUrl) {
        SqsClient sqsClient = (SqsClient) bClient.getNativeData(NATIVE_SQS_CLIENT);

        return env.yieldAndRun(() -> {
            try {
                ListQueueTagsRequest request = ListQueueTagsRequest.builder()
                        .queueUrl(queueUrl.getValue())
                        .build();
                ListQueueTagsResponse response = sqsClient.listQueueTags(request);
                return ListQueueTagsMapper.getNativeListQueueTagsResponse(response);
            } catch (Exception e) {
                String msg = "Failed to list queue tags: "
                        + Objects.requireNonNullElse(e.getMessage(), "Unknown error");
                return CommonUtils.createError(msg, e);
            }
        });
    }

    public static Object startMessageMoveTask(Environment env, BObject bClient, BString sourceArn,
            BMap<BString, Object> bConfig) {
        SqsClient sqsClient = (SqsClient) bClient.getNativeData(NATIVE_SQS_CLIENT);

        return env.yieldAndRun(() -> {
            try {
                StartMessageMoveTaskRequest request = StartMessageMoveTaskMapper
                        .getNativeStartMessageMoveTaskRequest(sourceArn, bConfig);
                StartMessageMoveTaskResponse response = sqsClient.startMessageMoveTask(request);
                return StartMessageMoveTaskMapper.getNativeStartMessageMoveTaskResponse(response);
            } catch (Exception e) {
                String msg = "Failed to start message move task: "
                        + Objects.requireNonNullElse(e.getMessage(), "Unknown error");
                return CommonUtils.createError(msg, e);
            }
        });
    }

    public static Object cancelMessageMoveTask(Environment env, BObject bClient, BString taskHandle) {
        SqsClient sqsClient = (SqsClient) bClient.getNativeData(NATIVE_SQS_CLIENT);

        return env.yieldAndRun(() -> {
            try {
                CancelMessageMoveTaskRequest request = CancelMessageMoveTaskRequest.builder()
                        .taskHandle(taskHandle.getValue())
                        .build();
                CancelMessageMoveTaskResponse response = sqsClient.cancelMessageMoveTask(request);
                return CancelMessageMoveTaskMapper.getNativeCancelMessageMoveTaskResponse(response);
            } catch (Exception e) {
                String msg = "Failed to cancel message move task: "
                        + Objects.requireNonNullElse(e.getMessage(), "Unknown error");
                return CommonUtils.createError(msg, e);
            }
        });
    }

    public static Object close(BObject bClient) {
        if (!(bClient.getNativeData(NATIVE_CLIENT_CLOSED) instanceof AtomicBoolean closed)
                || !closed.compareAndSet(false, true)) {
            return null;
        }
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
        }
        return null;
    }
}
