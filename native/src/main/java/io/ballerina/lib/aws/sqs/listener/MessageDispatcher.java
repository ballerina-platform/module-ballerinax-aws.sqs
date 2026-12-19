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

import java.util.HashMap;
import java.util.Map;
import java.util.Objects;

import io.ballerina.lib.aws.sqs.CommonUtils;
import io.ballerina.lib.aws.sqs.client.NativeClientAdaptor;
import io.ballerina.lib.aws.sqs.mappers.ReceiveMessageMapper;
import io.ballerina.lib.aws.sqs.observability.SqsEventObserver;
import io.ballerina.lib.aws.sqs.observability.SqsObservabilityConstants;
import io.ballerina.lib.aws.sqs.observability.SqsTracingUtil;
import io.ballerina.runtime.api.Environment;
import io.ballerina.runtime.api.Runtime;
import io.ballerina.runtime.api.concurrent.StrandMetadata;
import io.ballerina.runtime.api.types.Parameter;
import io.ballerina.runtime.api.types.RemoteMethodType;
import io.ballerina.runtime.api.types.Type;
import io.ballerina.runtime.api.types.TypeTags;
import io.ballerina.runtime.api.utils.TypeUtils;
import io.ballerina.runtime.api.values.BError;
import io.ballerina.runtime.api.values.BMap;
import io.ballerina.runtime.api.values.BObject;
import io.ballerina.runtime.api.values.BString;
import io.ballerina.runtime.observability.ObservabilityConstants;
import io.ballerina.runtime.observability.ObserverContext;
import io.ballerina.runtime.observability.tracer.BSpan;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.Message;

/**
 * Handles the dispatching of received SQS messages to Ballerina services.
 */
public final class MessageDispatcher {

    static final String ON_MESSAGE_METHOD = "onMessage";
    static final String ON_ERROR_METHOD = "onError";

    private final Runtime ballerinaRuntime;
    private final Service nativeService;
    private final Environment environment;

    /**
     * Creates a new message dispatcher.
     *
     * @param env           The Ballerina runtime environment
     * @param nativeService The native service implementation
     */
    public MessageDispatcher(Environment env, Service nativeService) {
        this.environment = env;
        this.ballerinaRuntime = env.getRuntime();
        this.nativeService = nativeService;
    }

    /**
     * Dispatches a received message to the appropriate service method.
     * Each message is dispatched from a new virtual thread, so that every handler run starts from a fresh strand
     * and continues the trace of the message it gets.
     *
     * @param msg            The received SQS message
     * @param forApplication The message as the service gets it, without the attributes read only for tracing
     * @param bListener      The listener instance
     * @param queueUrl       The source queue URL
     * @param autoDelete     Whether to auto-delete messages
     */
    public void dispatch(Message msg, Message forApplication, BObject bListener, String queueUrl,
            boolean autoDelete, OnMsgCallback callback) {
        Thread.startVirtualThread(() -> {
            SqsEventObserver observer = SqsEventObserver.of(bListener);
            String queueName = SqsEventObserver.queueNameOf(queueUrl);
            boolean delivered = false;
            try {
                try {
                    // convert to Ballerina record (single message)
                    BMap<BString, Object> bMsg = ReceiveMessageMapper.getNativeMessage(forApplication);

                    ObserverContext handlerContext = SqsTracingUtil.createHandlerContext(observer, queueName, msg,
                            SqsObservabilityConstants.HANDLER_ON_MESSAGE);
                    // build args of length 1 or 2
                    Object[] args = getOnMessageParams(bMsg, bListener, queueUrl, msg, handlerContext);

                    // invoke onMessage
                    StrandMetadata meta = new StrandMetadata(
                            nativeService.isOnMessageMethodIsolated(), properties(handlerContext));
                    if (args.length > 2 || args.length < 1) {
                        throw CommonUtils.createError(
                                "Invalid number of parameters for onMessage method. Expected 1 or 2, got "
                                        + args.length);
                    }
                    delivered = true;
                    Object result = ballerinaRuntime.callMethod(
                            nativeService.getConsumerService(),
                            ON_MESSAGE_METHOD,
                            meta,
                            args);

                    if (autoDelete) {
                        BError err = autoDelete(bListener, queueUrl, queueName, msg, observer, handlerContext);
                        if (err != null) {
                            // invoke onError for framework error
                            invokeOnError(err, bListener);
                            callback.notifyFailure(err);
                            return;
                        }
                    }
                    callback.notifySuccess(result);
                    // only framework errors
                } catch (BError frameworkError) {
                    skippedUnlessDelivered(observer, queueName, delivered);
                    invokeOnError(frameworkError, bListener);
                    callback.notifyFailure(frameworkError);
                } catch (Throwable unknownErr) {
                    skippedUnlessDelivered(observer, queueName, delivered);
                    BError err = CommonUtils.createError("Unhandled internal error", unknownErr);
                    invokeOnError(err, bListener);
                    callback.notifyFailure(err);
                }
            } catch (Exception e) {
                String errMsg = "Dispatch error: " + Objects.requireNonNullElse(e.getMessage(), "Unknown error");
                BError err = CommonUtils.createError(errMsg, e);
                callback.notifyFailure(err);
            }
        });
    }

    // A message the service never got stays in the queue, and SQS delivers it again once it is visible
    private static void skippedUnlessDelivered(SqsEventObserver observer, String queueName, boolean delivered) {
        if (!delivered) {
            observer.skipped(queueName, SqsObservabilityConstants.REASON_VALIDATION_FAILED);
        }
    }

    /**
     * Deletes a message the service has handled, when autoDelete is enabled. The runtime does not see this call, so
     * it is traced and timed here.
     *
     * @return the error of a failed delete, or {@code null}
     */
    private BError autoDelete(BObject bListener, String queueUrl, String queueName, Message msg,
            SqsEventObserver observer, ObserverContext handlerContext) {
        BSpan span = SqsTracingUtil.startAutoDeleteSpan(handlerContext, observer, queueName, msg);
        long startNanos = System.nanoTime();
        Throwable failure = null;
        observer.operationStarted(msg.receiptHandle());
        try {
            SqsClient client = (SqsClient) bListener.getNativeData(NativeClientAdaptor.NATIVE_SQS_CLIENT);
            Caller.deleteMessage(client, queueUrl, msg.receiptHandle());
            observer.linkState(true);
            return null;
        } catch (BError e) {
            failure = e;
            return e;
        } catch (Throwable e) {
            failure = e;
            observer.failed(e);
            String errMsg = "Failed to acknowledge message(s): "
                    + Objects.requireNonNullElse(e.getMessage(), "Unknown error");
            return CommonUtils.createError(errMsg, e);
        } finally {
            observer.autoSettled(queueName, msg.receiptHandle(), startNanos, failure);
            observer.operationFinished(msg.receiptHandle());
            SqsTracingUtil.finishAutoDeleteSpan(span, failure);
        }
    }

    // The observer context goes to the runtime through the strand properties; it starts the handler span from it
    private static Map<String, Object> properties(ObserverContext handlerContext) {
        if (handlerContext == null) {
            return null;
        }
        Map<String, Object> properties = new HashMap<>();
        properties.put(ObservabilityConstants.KEY_OBSERVER_CONTEXT, handlerContext);
        return properties;
    }

    /**
     * Invokes the service's onError method if present.
     *
     * @param error     The error that occurred
     * @param bListener The listener instance
     */
    public void invokeOnError(BError error, BObject bListener) {
        if (nativeService.getOnErrorMethod() != null) {
            try {
                ObserverContext handlerContext = SqsTracingUtil.createHandlerContext(SqsEventObserver.of(bListener),
                        SqsEventObserver.queueNameOf(nativeService.getServiceConfig().queueUrl()), null,
                        SqsObservabilityConstants.HANDLER_ON_ERROR);
                StrandMetadata meta = new StrandMetadata(
                        nativeService.getOnErrorMethod().isIsolated(), properties(handlerContext));
                ballerinaRuntime.callMethod(
                        nativeService.getConsumerService(),
                        ON_ERROR_METHOD,
                        meta,
                        error, true);
            } catch (BError err) {
                String msg = "Failed to invoke onError method: "
                        + Objects.requireNonNullElse(err.getMessage(), "Unknown error");
                // The service's own error handler failed, hence there is nothing left to
                // propagate it to.
                CommonUtils.createError(msg, err).printStackTrace();
            }
        }
    }

    /**
     * Prepares parameters for the onMessage method call.
     */
    private Object[] getOnMessageParams(BMap<BString, Object> bMsg,
            BObject bListener,
            String queueUrl,
            Message msg,
            ObserverContext handlerContext) {
        RemoteMethodType onMsg = nativeService.getOnMessageMethod();
        Parameter[] params = onMsg.getParameters();
        Object[] args = new Object[params.length];

        for (int i = 0; i < params.length; i++) {
            Type paramType = TypeUtils.getReferredType(params[i].type);
            if (paramType.getTag() == TypeTags.RECORD_TYPE_TAG) {
                args[i] = bMsg;
            } else if (paramType.getTag() == TypeTags.OBJECT_TYPE_TAG) {
                BObject caller = ListenerUtils.createCaller(environment, bListener, queueUrl,
                        new AckMessage(msg.messageId(), msg.receiptHandle()));
                SqsTracingUtil.rememberHandler(handlerContext, caller);
                args[i] = caller;
            } else {
                throw new RuntimeException(
                        "onMessage method parameters must be of type sqs:Message or Caller object");
            }
        }
        return args;
    }
}
