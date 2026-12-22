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

// Client settings tests against a local self-signed HTTPS stub SQS; the proxy tunnel and the timeout are
// covered in native/src/test.

import ballerina/http;
import ballerina/test;
import ballerinax/aws;

const int STUB_SQS_PORT = 28444;
const string STUB_SQS_URL = "https://localhost:28444";
const string STUB_CERT = "tests/resources/server.pem";
const string STUB_QUEUE_URL = "https://stub/000000000000/stub-queue";

listener http:Listener stubSqsListener = new (STUB_SQS_PORT, secureSocket = {
    key: {path: "tests/resources/server.p12", password: "changeit"}
});

service / on stubSqsListener {
    resource function post .() returns http:Response {
        http:Response response = new;
        response.setPayload({"QueueUrls": [STUB_QUEUE_URL]}, "application/x-amz-json-1.0");
        return response;
    }
}

function newStubClient(aws:ClientSecureSocket? secureSocket = ()) returns Client|error {
    return new ({
        region: aws:US_EAST_1,
        auth: {accessKeyId: "AKIATEST", secretAccessKey: "secret"},
        endpoint: {customEndpoint: STUB_SQS_URL},
        secureSocket
    });
}

@test:Config {groups: ["client-settings"]}
function testSelfSignedEndpointRejectedWithoutCert() returns error? {
    Client sqs = check newStubClient();
    ListQueuesResponse|Error result = sqs->listQueues();
    test:assertTrue(result is Error, "a self-signed certificate must not be trusted by default");
    check sqs->close();
}

@test:Config {groups: ["client-settings"]}
function testSelfSignedEndpointAcceptedWithCert() returns error? {
    Client sqs = check newStubClient({cert: STUB_CERT});
    ListQueuesResponse response = check sqs->listQueues();
    test:assertEquals(response.queueUrls, [STUB_QUEUE_URL]);
    check sqs->close();
}

@test:Config {groups: ["client-settings"]}
function testSelfSignedEndpointAcceptedWithTrustStore() returns error? {
    Client sqs = check newStubClient({cert: {path: "tests/resources/server.p12", password: "changeit"}});
    ListQueuesResponse response = check sqs->listQueues();
    test:assertEquals(response.queueUrls.length(), 1);
    check sqs->close();
}

@test:Config {groups: ["client-settings"]}
function testAllSettingsAcceptedAtInit() returns error? {
    Client sqs = check new ({
        region: aws:US_EAST_1,
        auth: {accessKeyId: "AKIATEST", secretAccessKey: "secret"},
        proxy: {host: "proxy.internal", port: 3128, userName: "user", password: "pass"},
        secureSocket: {cert: STUB_CERT},
        timeout: 30,
        retryConfig: {count: 3, interval: 0.5, maxWaitInterval: 10, statusCodes: [503]},
        poolConfig: {maxActiveConnections: 20, waitTime: 5, minEvictableIdleTime: 60}
    });
    check sqs->close();
}

@test:Config {groups: ["client-settings"]}
function testInvalidProxyPortFailsAtInit() {
    Client|Error result = new ({
        region: aws:US_EAST_1,
        auth: {accessKeyId: "AKIATEST", secretAccessKey: "secret"},
        proxy: {host: "proxy.internal", port: 70000}
    });
    test:assertTrue(result is Error, "an invalid proxy port must fail at init");
}

@test:Config {groups: ["client-settings"]}
function testMissingCertFileFailsAtInit() {
    Client|Error result = new ({
        region: aws:US_EAST_1,
        auth: {accessKeyId: "AKIATEST", secretAccessKey: "secret"},
        secureSocket: {cert: "tests/resources/no-such-cert.pem"}
    });
    test:assertTrue(result is Error, "an unreadable certificate must fail at init");
}

@test:Config {groups: ["client-settings"]}
function testCredentialProviderConfigAcceptedAtInit() {
    Client|Error result = new ({
        region: aws:US_EAST_1,
        auth: {accessKeyId: "AKIATEST", secretAccessKey: "secret"},
        proxy: {host: "proxy.internal", port: 3128},
        credentialProviderConfig: {timeout: 5, retryConfig: {count: 1}}
    });
    test:assertTrue(result !is Error, "a valid credentialProviderConfig must be accepted at init");
}

@test:Config {groups: ["client-settings"]}
function testInvalidCredentialProviderConfigFailsAtInit() {
    Client|Error result = new ({
        region: aws:US_EAST_1,
        auth: {accessKeyId: "AKIATEST", secretAccessKey: "secret"},
        credentialProviderConfig: {timeout: 0}
    });
    test:assertTrue(result is Error, "an invalid credentialProviderConfig must fail at init");
}

@test:Config {groups: ["client-settings"]}
function testNonPositiveTimeoutFailsAtInit() {
    Client|Error result = new ({
        region: aws:US_EAST_1,
        auth: {accessKeyId: "AKIATEST", secretAccessKey: "secret"},
        timeout: -1
    });
    test:assertTrue(result is Error, "a negative timeout must fail at init");
}

@test:Config {groups: ["client-settings"]}
function testNegativeRetryCountFailsAtInit() {
    Client|Error result = new ({
        region: aws:US_EAST_1,
        auth: {accessKeyId: "AKIATEST", secretAccessKey: "secret"},
        retryConfig: {count: -1}
    });
    test:assertTrue(result is Error, "a negative retry count must fail at init");
}

function newStubListener(decimal? timeout, int waitTime) returns Listener|Error {
    return new ({
        region: aws:US_EAST_1,
        auth: {accessKeyId: "AKIATEST", secretAccessKey: "secret"},
        endpoint: {customEndpoint: STUB_SQS_URL},
        timeout
    }, {waitTime});
}

@test:Config {groups: ["client-settings"]}
function testListenerTimeoutNotAboveWaitTimeFailsAtInit() {
    Listener|Error equal = newStubListener(20, 20);
    test:assertTrue(equal is Error, "a timeout equal to the wait time must fail at init");
    Listener|Error belowMargin = newStubListener(20.5, 20);
    test:assertTrue(belowMargin is Error, "a timeout less than 1s above the wait time must fail at init");
    if belowMargin is Error {
        test:assertTrue(belowMargin.message().includes("at least 1 second more"), belowMargin.message());
    }
    Listener|Error below = newStubListener(5, 20);
    test:assertTrue(below is Error, "a timeout below the wait time must fail at init");
    if below is Error {
        test:assertTrue(below.message().includes("'timeout'"), below.message());
    }
}

@test:Config {groups: ["client-settings"]}
function testListenerTimeoutAboveWaitTimeAcceptedAtInit() returns error? {
    Listener withTimeout = check newStubListener(21, 20);
    check withTimeout.immediateStop();
    Listener longerTimeout = check newStubListener(25, 20);
    check longerTimeout.immediateStop();
    Listener withoutTimeout = check newStubListener((), 20);
    check withoutTimeout.immediateStop();
}

@test:Config {groups: ["client-settings"]}
function testServiceWaitTimeAboveTimeoutFailsAtAttach() returns error? {
    Listener sqsListener = check newStubListener(10, 5);
    Service svc = @ServiceConfig {
        queueUrl: STUB_QUEUE_URL,
        config: {waitTime: 10}
    } service object {
        isolated remote function onMessage(Message message) returns error? {
        }
    };
    Error? result = sqsListener.attach(svc);
    test:assertTrue(result is Error, "a service wait time not below the timeout must fail at attach");
    check sqsListener.immediateStop();
}

function newStubClientWithTimeout(decimal timeout) returns Client|error {
    return new ({
        region: aws:US_EAST_1,
        auth: {accessKeyId: "AKIATEST", secretAccessKey: "secret"},
        endpoint: {customEndpoint: STUB_SQS_URL},
        secureSocket: {cert: STUB_CERT},
        timeout
    });
}

@test:Config {groups: ["client-settings"]}
function testReceiveWaitTimeNotBelowTimeoutFails() returns error? {
    Client sqsClient = check newStubClientWithTimeout(5);
    foreach int waitTimeSeconds in [5, 10] {
        Message[]|Error result = sqsClient->receiveMessage(STUB_QUEUE_URL, waitTimeSeconds = waitTimeSeconds);
        test:assertTrue(result is Error, string `a wait time of ${waitTimeSeconds}s must fail with a 5s timeout`);
        if result is Error {
            test:assertTrue(result.message().includes("'waitTimeSeconds'"), result.message());
        }
    }
    check sqsClient->close();
}

@test:Config {groups: ["client-settings"]}
function testReceiveWaitTimeBelowTimeoutIsSent() returns error? {
    Client sqsClient = check newStubClientWithTimeout(5);
    Message[]|Error result = sqsClient->receiveMessage(STUB_QUEUE_URL, waitTimeSeconds = 2);
    if result is Error {
        test:assertFalse(result.message().includes("'waitTimeSeconds'"), result.message());
    }
    // Exactly 1s of headroom is enough.
    result = sqsClient->receiveMessage(STUB_QUEUE_URL, waitTimeSeconds = 4);
    if result is Error {
        test:assertFalse(result.message().includes("'waitTimeSeconds'"), result.message());
    }
    check sqsClient->close();
}

@test:Config {groups: ["client-settings"]}
function testTimeoutComparedAtMillisecondPrecision() returns error? {
    // The SDK applies the timeout in whole milliseconds, so 20.9999 seconds takes effect as 20.999 seconds,
    // which is a millisecond short of the 1 second margin over the wait time.
    Listener|Error subMillisecond = newStubListener(20.9999, 20);
    test:assertTrue(subMillisecond is Error, "a timeout a millisecond short of the margin must fail at init");
    Listener oneMillisecond = check newStubListener(21.001, 20);
    check oneMillisecond.immediateStop();

    Client sqsClient = check newStubClientWithTimeout(5.9999);
    Message[]|Error result = sqsClient->receiveMessage(STUB_QUEUE_URL, waitTimeSeconds = 5);
    test:assertTrue(result is Error && result.message().includes("'waitTimeSeconds'"),
            "a timeout a millisecond short of the margin must fail before sending");
    check sqsClient->close();

    // The shared library rounds to nanoseconds first, so 5.9999999996 seconds takes effect as 6000 milliseconds.
    Listener roundedUp = check newStubListener(5.9999999996, 5);
    check roundedUp.immediateStop();
    Client roundedUpClient = check newStubClientWithTimeout(5.9999999996);
    Message[]|Error sent = roundedUpClient->receiveMessage(STUB_QUEUE_URL, waitTimeSeconds = 5);
    if sent is Error {
        test:assertFalse(sent.message().includes("'waitTimeSeconds'"), sent.message());
    }
    check roundedUpClient->close();
}

// A plain-HTTP forward proxy: the SDK sends the request to it in absolute form with the Basic credentials.
const int STUB_PROXY_PORT = 28445;
string? lastProxyAuthorization = ();

listener http:Listener stubProxyListener = new (STUB_PROXY_PORT);

service / on stubProxyListener {
    resource function post [string... path](http:Request request) returns http:Response|error {
        lastProxyAuthorization = check request.getHeader("Proxy-Authorization");
        http:Response response = new;
        response.setPayload({"QueueUrls": [STUB_QUEUE_URL]}, "application/x-amz-json-1.0");
        return response;
    }
}

// The proxy credentials are sent by the SDK's own Apache client, which needs commons-codec (from ballerinax/aws).
@test:Config {groups: ["client-settings"]}
function testStaticCredentialsCallGoesThroughTheProxyWithCredentials() returns error? {
    lastProxyAuthorization = ();
    Client sqs = check new ({
        region: aws:US_EAST_1,
        auth: {accessKeyId: "AKIATEST", secretAccessKey: "secret"},
        endpoint: {customEndpoint: "http://sqs.stub.invalid"},
        proxy: {host: "localhost", port: STUB_PROXY_PORT, userName: "user", password: "pass"}
    });
    ListQueuesResponse response = check sqs->listQueues();
    test:assertEquals(response.queueUrls, [STUB_QUEUE_URL]);
    string? authorization = lastProxyAuthorization;
    test:assertTrue(authorization is string && authorization.startsWith("Basic "), "no Basic Proxy-Authorization");
    check sqs->close();
}
