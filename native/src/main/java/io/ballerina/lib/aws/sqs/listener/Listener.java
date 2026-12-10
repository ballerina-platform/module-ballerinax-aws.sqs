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

import java.time.Duration;
import java.util.Objects;

import io.ballerina.lib.aws.ClientSettings;
import io.ballerina.lib.aws.sqs.CommonUtils;
import io.ballerina.lib.aws.sqs.client.NativeClientAdaptor;
import io.ballerina.runtime.api.Environment;
import io.ballerina.runtime.api.utils.StringUtils;
import io.ballerina.runtime.api.values.BDecimal;
import io.ballerina.runtime.api.values.BError;
import io.ballerina.runtime.api.values.BMap;
import io.ballerina.runtime.api.values.BObject;
import io.ballerina.runtime.api.values.BString;

import software.amazon.awssdk.services.sqs.SqsClient;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Native implementation of the Ballerina AWS SQS Listener.
 * Manages the lifecycle of SQS message polling and service invocation.
 */
public final class Listener {

    static final String NATIVE_POLLING_CONFIG = "native.polling.config";
    static final String NATIVE_SERVICES = "native.services";
    static final String NATIVE_STOPPED = "native.stopped";
    static final String NATIVE_SERVICE = "native.service";
    static final String NATIVE_RECEIVER = "native.receiver";
    private static final BString TIMEOUT = StringUtils.fromString("timeout");
    static final String NATIVE_CLIENT_TIMEOUT = "native.client.timeout";

    private Listener() {
    }

    /**
     * Initializes the SQS listener with the given configuration.
     * Sets up the SQS client and required native data.
     */
    public static Object init(Environment env,
            BObject bListener,
            BMap<BString, Object> connectionConfig,
            BMap<BString, Object> pollingConfig) {
        try {
            // parse and validate polling configuration before creating the client
            PollingConfig pollingCfg = new PollingConfig(pollingConfig);

            // validate the shared client settings, and that the timeout leaves room for long polling
            ClientSettings.from(connectionConfig);
            Duration timeout = getTimeout(connectionConfig);
            pollingCfg.validateTimeout(timeout);
            bListener.addNativeData(NATIVE_CLIENT_TIMEOUT, timeout);

            // create the native SQS client
            SqsClient nativeSqsClient = NativeClientAdaptor.createSqsClient(connectionConfig);
            // set the native client as native data in the listener object
            bListener.addNativeData(NativeClientAdaptor.NATIVE_SQS_CLIENT, nativeSqsClient);

            // store polling configuration
            bListener.addNativeData(NATIVE_POLLING_CONFIG, pollingCfg);

            // initialize empty service registry
            Map<String, Service> services = new ConcurrentHashMap<>();
            bListener.addNativeData(NATIVE_SERVICES, services);

            // initialize listener state (initially stopped)
            AtomicBoolean listenerStopped = new AtomicBoolean(true);
            bListener.addNativeData(NATIVE_STOPPED, listenerStopped);
        } catch (BError e) {
            closeSqsClient(bListener);
            return e;
        } catch (Exception e) {
            closeSqsClient(bListener);
            String msg = "Failed to initialize SQS listener: "
                    + Objects.requireNonNullElse(e.getMessage(), "Unknown error");
            return CommonUtils.createError(msg, e);
        }
        return null;
    }

    /**
     * Reads the optional {@code timeout} (in seconds) of the connection configuration. It has already been
     * validated by {@link ClientSettings#from}, which keeps its value private to the shared library.
     */
    private static Duration getTimeout(BMap<BString, Object> connectionConfig) {
        if (connectionConfig.get(TIMEOUT) instanceof BDecimal timeout) {
            return Duration.ofNanos(timeout.decimalValue().movePointRight(9).longValue());
        }
        return null;
    }

    /**
     * Closes the native SQS client of a listener that failed to initialize. The listener
     * is never started, hence never stopped, so a client created before the failure would
     * otherwise be left open along with its credentials provider.
     */
    private static void closeSqsClient(BObject bListener) {
        try {
            if (bListener.getNativeData(NativeClientAdaptor.NATIVE_SQS_CLIENT) instanceof SqsClient client) {
                client.close();
            }
            bListener.addNativeData(NativeClientAdaptor.NATIVE_SQS_CLIENT, null);
        } catch (Exception e) {
            // Nothing can be done about a failure while cleaning up after another failure.
        }
    }

    /**
     * Attaches an SQS service to this listener.
     * Each service is mapped to a specific queue URL.
     */
    public static Object attach(Environment env, BObject bListener, BObject bService, Object name) {
        try {
            Service.validateService(bService);
            Service nativeService = new Service(bService);
            ServiceConfig cfg = nativeService.getServiceConfig();

            PollingConfig pollingConfig = (PollingConfig) bListener.getNativeData(NATIVE_POLLING_CONFIG);
            PollingConfig effectiveConfig = cfg.pollingConfig() != null ? cfg.pollingConfig() : pollingConfig;
            if (cfg.pollingConfig() != null) {
                // the listener-level config was validated at init; a service override has to be as well
                effectiveConfig.validateTimeout((Duration) bListener.getNativeData(NATIVE_CLIENT_TIMEOUT));
            }

            MessageDispatcher dispatcher = new MessageDispatcher(env, nativeService);
            MessageReceiver receiver = new MessageReceiver(
                    (SqsClient) bListener.getNativeData(NativeClientAdaptor.NATIVE_SQS_CLIENT),
                    cfg.queueUrl(),
                    effectiveConfig,
                    dispatcher,
                    bListener,
                    cfg.autoDelete());

            Map<String, Service> services = getServices(bListener);
            services.put(cfg.queueUrl(), nativeService);
            bService.addNativeData(NATIVE_SERVICE, nativeService);
            bService.addNativeData(NATIVE_RECEIVER, receiver);
        } catch (BError e) {
            return e;
        } catch (Exception e) {
            return CommonUtils.createError(Objects.requireNonNullElse(e.getMessage(), "Unknown error"), e);
        }
        return null;
    }

    /**
     * Detaches a service from this listener.
     * Stops message polling for the associated queue.
     */
    public static Object detach(Environment env, BObject bListener, BObject bService) {
        try {
            Service nativeService = (Service) bService.getNativeData(NATIVE_SERVICE);
            if (nativeService != null) {
                String queueUrl = nativeService.getServiceConfig().queueUrl();
                getServices(bListener).remove(queueUrl);
            }
        } catch (BError e) {
            return e;
        } catch (Exception e) {
            return CommonUtils.createError(Objects.requireNonNullElse(e.getMessage(), "Unknown error"), e);
        }
        return null;
    }

    /**
     * Starts the listener and begins polling for messages.
     * Creates a virtual thread for each service to poll independently.
     */
    public static Object start(Environment env, BObject bListener) {
        AtomicBoolean stopped = (AtomicBoolean) bListener.getNativeData(NATIVE_STOPPED);
        if (!stopped.compareAndSet(true, false)) {
            return null;
        }
        Map<String, Service> services = getServices(bListener);
        try {
            for (Service service : services.values()) {
                BObject bService = service.getConsumerService();
                MessageReceiver receiver = (MessageReceiver) bService.getNativeData(NATIVE_RECEIVER);
                receiver.setStopListener(() -> gracefulStop(null, bListener));
                receiver.consume();
            }
        } catch (Exception e) {
            stopAllReceivers(services);
            stopped.set(true);
            String msg = "Error occurred while starting the Ballerina AWS SQS listener: "
                    + Objects.requireNonNullElse(e.getMessage(), "Unknown error");
            return CommonUtils.createError(msg, e);
        }
        return null;
    }

    /**
     * Gracefully stops the listener.
     */
    public static Object gracefulStop(Environment env, BObject bListener) {
        AtomicBoolean stopped = (AtomicBoolean) bListener.getNativeData(NATIVE_STOPPED);
        if (stopped.get()) {
            return null;
        }
        stopped.set(true);

        Map<String, Service> services = getServices(bListener);
        try {
            for (Service service : services.values()) {
                BObject bService = service.getConsumerService();
                MessageReceiver receiver = (MessageReceiver) bService.getNativeData(NATIVE_RECEIVER);
                if (receiver != null) {
                    receiver.stop();
                }
            }
            SqsClient client = (SqsClient) bListener.getNativeData(NativeClientAdaptor.NATIVE_SQS_CLIENT);
            if (client != null) {
                client.close();
            }
        } catch (Exception e) {
            return CommonUtils.createError("Error occurred while gracefully stopping the Ballerina AWS SQS listener", e);
        }
        return null;
    }

    /**
     * Immediately stops the listener.
     */
    public static Object immediateStop(Environment env, BObject bListener) {
        AtomicBoolean stopped = (AtomicBoolean) bListener.getNativeData(NATIVE_STOPPED);
        stopped.set(true);

        Map<String, Service> services = getServices(bListener);
        try {
            for (Service service : services.values()) {
                BObject bService = service.getConsumerService();
                MessageReceiver receiver = (MessageReceiver) bService.getNativeData(NATIVE_RECEIVER);
                if (receiver != null) {
                    receiver.stop();
                }
            }
            SqsClient client = (SqsClient) bListener.getNativeData(NativeClientAdaptor.NATIVE_SQS_CLIENT);
            if (client != null) {
                client.close();
            }
        } catch (Exception e) {
            return CommonUtils.createError("Error occurred while immediately stopping the Ballerina AWS SQS listener",
                    e);
        }
        return null;
    }

    /**
     * Retrieves the services map from listener's native data.
     */
    @SuppressWarnings("unchecked")
    private static Map<String, Service> getServices(BObject bListener) {
        return (Map<String, Service>) bListener.getNativeData(NATIVE_SERVICES);
    }

    private static void stopAllReceivers(Map<String, Service> services) {
        for (Service service : services.values()) {
            try {
                BObject bService = service.getConsumerService();
                MessageReceiver receiver = (MessageReceiver) bService.getNativeData(NATIVE_RECEIVER);
                if (receiver != null) {
                    receiver.stop();
                }
            } catch (Exception e) {
            }
        }
    }

    public static Object isLive(Environment env, BObject bListener) {
        AtomicBoolean stopped = (AtomicBoolean) bListener.getNativeData(NATIVE_STOPPED);
        return !stopped.get();
    }
}
