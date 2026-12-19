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

package io.ballerina.lib.aws.sqs.listener;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import io.ballerina.lib.aws.sqs.CommonUtils;
import io.ballerina.lib.aws.sqs.observability.SqsEventObserver;
import io.ballerina.lib.aws.sqs.observability.SqsTracingUtil;
import io.ballerina.runtime.api.values.BError;
import io.ballerina.runtime.api.values.BObject;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.Message;
import software.amazon.awssdk.services.sqs.model.QueueDoesNotExistException;
import software.amazon.awssdk.services.sqs.model.ReceiveMessageRequest;
import software.amazon.awssdk.services.sqs.model.ReceiveMessageResponse;

public class MessageReceiver {
    private static final long STOP_TIMEOUT = 30000;

    private final ScheduledExecutorService executorService = Executors.newScheduledThreadPool(1);
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final AtomicBoolean pollingCancelled = new AtomicBoolean(false);

    private final SqsClient sqsClient;
    private final ReceiveMessageRequest receiveRequest;
    private final MessageDispatcher messageDispatcher;
    private final long pollingInterval;
    private final BObject bListener;
    private final String queueUrl;
    private final String queueName;
    private final boolean autoDelete;
    private final int visibilityTimeout;
    // Message attributes asked for only to read the trace context; they are not handed to the service
    private final List<String> traceAttributes;

    private volatile ScheduledFuture<?> pollingTaskFuture;
    private Runnable stopListener;

    public MessageReceiver(SqsClient sqsClient, String queueUrl, PollingConfig pollingConfig,
            MessageDispatcher messageDispatcher, BObject bListener, boolean autoDelete) {
        this.sqsClient = sqsClient;
        this.queueUrl = queueUrl;
        this.queueName = SqsEventObserver.queueNameOf(queueUrl);
        this.pollingInterval = pollingConfig.pollIntervalInMillis();
        this.bListener = bListener;
        this.messageDispatcher = messageDispatcher;
        this.autoDelete = autoDelete;
        this.visibilityTimeout = pollingConfig.visibilityTimeout();

        ReceiveMessageRequest request = ReceiveMessageRequest.builder()
                .queueUrl(queueUrl)
                .maxNumberOfMessages(1)
                .waitTimeSeconds(pollingConfig.waitTime())
                .visibilityTimeout(pollingConfig.visibilityTimeout())
                .build();
        this.receiveRequest = SqsTracingUtil.withTraceAttributeNames(request);
        this.traceAttributes = this.receiveRequest == request ? List.of()
                : SqsTracingUtil.addedTraceAttributes(request.messageAttributeNames());
    }

    private void poll() {
        SqsEventObserver observer = SqsEventObserver.of(bListener);
        try {
            if (closed.get() || pollingCancelled.get())
                return;

            long pollStart = System.nanoTime();
            ReceiveMessageResponse response;
            try {
                response = sqsClient.receiveMessage(receiveRequest);
            } catch (Exception e) {
                if (!closed.get()) {
                    observer.polled(queueName, pollStart, e);
                }
                throw e;
            }
            // Taken before anything else, so the visibility timeout is counted from when SQS handed the messages out
            Instant receivedAt = observer.now();
            observer.polled(queueName, pollStart, null);
            if (!response.hasMessages())
                return;

            for (Message message : response.messages()) {
                observer.received(queueName, message, visibilityTimeout, Map.of(), receivedAt);
                Semaphore semaphore = new Semaphore(0);
                OnMsgCallback callback = new OnMsgCallback(semaphore);
                messageDispatcher.dispatch(message, SqsTracingUtil.withoutAddedAttributes(message, traceAttributes),
                        bListener, queueUrl, autoDelete, callback);
                try {
                    semaphore.acquire();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    CommonUtils.createError("Message processing interrupted", e);
                    cancelPolling();
                    return;
                }
            }
        } catch (QueueDoesNotExistException e) {
            String msg = "Polling Error: " + Objects.requireNonNullElse(e.getMessage(), "Unknown error");
            BError error = CommonUtils.createError(msg);
            error.printStackTrace();
            cancelPolling();
            if (stopListener != null) {
                // Run on a new thread to avoid deadlocking the executor when stop() awaits termination.
                Thread.startVirtualThread(stopListener::run);
            }
        } catch (Exception e) {
            if (!closed.get()) {
                String msg = "Polling Error: " + Objects.requireNonNullElse(e.getMessage(), "Unknown error");
                BError error = CommonUtils.createError(msg, e);
                error.printStackTrace();
                cancelPolling();
            }
        }
    }

    public void consume() {
        if (this.pollingInterval > 0) {
            this.pollingTaskFuture = this.executorService.scheduleAtFixedRate(
                    this::poll, 0, this.pollingInterval, TimeUnit.MILLISECONDS);
        } else {
            this.pollingTaskFuture = this.executorService.schedule(this::pollContinuously, 0, TimeUnit.MILLISECONDS);
        }
        // A poll that failed before the future was assigned could not cancel it
        if (this.pollingCancelled.get()) {
            this.pollingTaskFuture.cancel(false);
        }
    }

    private void pollContinuously() {
        while (!closed.get() && !pollingCancelled.get() && !Thread.currentThread().isInterrupted()) {
            poll();
        }
    }

    private void cancelPolling() {
        pollingCancelled.set(true);
        if (Objects.nonNull(this.pollingTaskFuture)) {
            this.pollingTaskFuture.cancel(false);
        }
    }

    public void setStopListener(Runnable stopListener) {
        this.stopListener = stopListener;
    }

    public void stop() throws Exception {
        closed.set(true);
        if (Objects.nonNull(this.pollingTaskFuture) && !this.pollingTaskFuture.isCancelled()) {
            this.pollingTaskFuture.cancel(true);
        }
        this.executorService.shutdown();
        try {
            boolean terminated = this.executorService.awaitTermination(STOP_TIMEOUT, TimeUnit.MILLISECONDS);
            if (!terminated) {
                this.executorService.shutdownNow();
            }
        } catch (InterruptedException e) {
            this.executorService.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    public boolean isClosed() {
        return closed.get();
    }

    public String getQueueUrl() {
        return queueUrl;
    }

    public long getPollingInterval() {
        return pollingInterval;
    }
}
