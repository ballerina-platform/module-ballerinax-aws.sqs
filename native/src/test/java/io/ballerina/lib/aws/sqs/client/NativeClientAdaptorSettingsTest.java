/*
 * Copyright (c) 2026, WSO2 LLC. (http://www.wso2.com).
 *
 * WSO2 LLC. licenses this file to you under the Apache License,
 * Version 2.0 (the "License"); you may not use this file except
 * in compliance with the License.
 * You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied. See the License for the
 * specific language governing permissions and limitations
 * under the License.
 */

package io.ballerina.lib.aws.sqs.client;

import io.ballerina.lib.aws.ClientSettings;
import io.ballerina.lib.aws.sqs.auth.ConnectionConfig;
import io.ballerina.runtime.api.creators.ValueCreator;
import io.ballerina.runtime.api.utils.StringUtils;
import io.ballerina.runtime.api.values.BMap;
import io.ballerina.runtime.api.values.BString;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.exception.SdkClientException;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.sqs.SqsClient;

import java.util.List;

import static io.ballerina.lib.aws.sqs.client.StubServers.respondWith;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

// Sends real ListQueues requests to a local stub SQS to check the shared client settings reach the SQS client.
class NativeClientAdaptorSettingsTest {

    private static final String TLS_DIR = "src/test/resources/tls/";
    private static final String QUEUE_URL = "https://stub/000000000000/stub-queue";
    private static final String LIST_QUEUES_RESPONSE = "{\"QueueUrls\":[\"" + QUEUE_URL + "\"]}";

    private static BMap<BString, Object> map(Object... keyValues) {
        BMap<BString, Object> map = ValueCreator.createMapValue();
        for (int i = 0; i < keyValues.length; i += 2) {
            Object value = keyValues[i + 1];
            map.put(StringUtils.fromString((String) keyValues[i]),
                    value instanceof String s ? StringUtils.fromString(s) : value);
        }
        return map;
    }

    // The settings as init reads them: from the ConnectionConfig map, which includes aws:ClientConfig
    private static ClientSettings settings(Object... keyValues) {
        return ClientSettings.from(map(keyValues));
    }

    private static SqsClient client(String endpoint, ClientSettings settings) {
        return NativeClientAdaptor.buildSqsClient(new ConnectionConfig(Region.US_EAST_1,
                StaticCredentialsProvider.create(AwsBasicCredentials.create("AKIATEST", "secret")),
                map("customEndpoint", endpoint), settings));
    }

    private static String listFirstQueue(String endpoint, ClientSettings settings) {
        try (SqsClient client = client(endpoint, settings)) {
            return client.listQueues().queueUrls().get(0);
        }
    }

    @Test
    void requestGoesThroughTheProxyToTheSqsHost() throws Exception {
        try (StubServers.Stub sqs = StubServers.https(respondWith(200, LIST_QUEUES_RESPONSE));
             StubServers.ConnectProxy proxy = new StubServers.ConnectProxy()) {
            ClientSettings settings = settings(
                    "proxy", map("host", "127.0.0.1", "port", (long) proxy.port(), "userName", "proxyUser",
                            "password", "proxyPass"),
                    "secureSocket", map("cert", TLS_DIR + "server.pem"));
            assertEquals(QUEUE_URL, listFirstQueue("https://localhost:" + sqs.port(), settings));
            assertEquals(List.of("localhost:" + sqs.port()), proxy.connectTargets());
            assertTrue(proxy.proxyAuthorizations().get(0).startsWith("Basic "));
        }
    }

    @Test
    void selfSignedEndpointIsRejectedWithoutACert() throws Exception {
        try (StubServers.Stub sqs = StubServers.https(respondWith(200, LIST_QUEUES_RESPONSE))) {
            assertThrows(SdkClientException.class,
                    () -> listFirstQueue("https://localhost:" + sqs.port(), ClientSettings.NONE));
        }
    }

    @Test
    void selfSignedEndpointIsAcceptedWithTheCert() throws Exception {
        try (StubServers.Stub sqs = StubServers.https(respondWith(200, LIST_QUEUES_RESPONSE))) {
            ClientSettings settings = settings("secureSocket", map("cert", TLS_DIR + "server.pem"));
            assertEquals(QUEUE_URL, listFirstQueue("https://localhost:" + sqs.port(), settings));
        }
    }

    @Test
    void timeoutBoundsTheSocketRead() throws Exception {
        try (StubServers.Stub sqs = StubServers.https(exchange -> {
            try {
                Thread.sleep(3000);
            } catch (InterruptedException ignored) {
                // the test finished
            }
            StubServers.respond(exchange, 200, LIST_QUEUES_RESPONSE);
        })) {
            ClientSettings settings = settings("secureSocket", map("cert", TLS_DIR + "server.pem"),
                    "timeout", ValueCreator.createDecimalValue("0.5"),
                    "retryConfig", map("count", 0L));
            assertThrows(SdkClientException.class,
                    () -> listFirstQueue("https://localhost:" + sqs.port(), settings));
        }
    }

    @Test
    void unreadableCertFailsWhenTheClientIsBuilt() {
        ClientSettings settings = settings("secureSocket", map("cert", "no/such/file.pem"));
        assertThrows(IllegalArgumentException.class, () -> client("https://localhost:1", settings));
    }

    @Test
    void invalidSettingsAreRejectedBeforeAnyRequest() {
        assertThrows(IllegalArgumentException.class,
                () -> settings("proxy", map("host", "proxy", "port", 70000L)));
        assertThrows(IllegalArgumentException.class,
                () -> settings("timeout", ValueCreator.createDecimalValue("-1")));
        assertThrows(IllegalArgumentException.class,
                () -> settings("retryConfig", map("count", -1L)));
    }
}
