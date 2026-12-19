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

// An in-memory stand-in for Amazon SQS that speaks the AWS JSON 1.0 protocol the SDK uses, so that the observability
// tests run without AWS credentials. It implements only what those tests call, with real SQS semantics for receipt
// handles and visibility timeouts, and the MD5 digests the SDK checks on every send and receive.

import ballerina/crypto;
import ballerina/http;
import ballerina/lang.array;
import ballerina/time;

const int MOCK_SQS_PORT = 9590;
const string MOCK_SQS_ENDPOINT = "http://localhost:9590";
const string MOCK_ACCOUNT = "000000000000";
// A message whose body is this fails in a batch send
const string MOCK_FAIL_BODY = "MOCK_FAIL";
// A message whose body is this cannot be deleted: SQS reports its receipt handle as no longer valid
const string MOCK_UNDELETABLE_BODY = "MOCK_UNDELETABLE";

type MockMessage record {|
    string messageId;
    string body;
    map<json> attributes;
    int sentTimestamp;
    string? receiptHandle = ();
    int receiveCount = 0;
    decimal invisibleUntil = 0;
|};

isolated map<MockMessage[]> mockQueues = {};
isolated int mockSequence = 0;

isolated function nextMockId(string prefix) returns string {
    lock {
        mockSequence += 1;
        return string `${prefix}-${mockSequence}`;
    }
}

listener http:Listener mockSqsListener = new (MOCK_SQS_PORT);

service / on mockSqsListener {

    isolated resource function post .(http:Request request) returns http:Response {
        string|http:HeaderNotFoundError target = request.getHeader("X-Amz-Target");
        if target is http:HeaderNotFoundError {
            return mockError("MissingAction", "No X-Amz-Target header");
        }
        string|error payload = request.getTextPayload();
        if payload is error {
            return mockError("MalformedRequest", payload.message());
        }
        json|error parsed = payload.fromJsonString();
        if parsed !is map<json> {
            return mockError("MalformedRequest", "The request body is not a JSON object");
        }
        string operation = target.startsWith("AmazonSQS.") ? target.substring(10) : target;
        json|http:Response result = handleMockOperation(operation, parsed);
        if result is http:Response {
            return result;
        }
        http:Response response = new;
        response.setTextPayload(result.toJsonString(), "application/x-amz-json-1.0");
        return response;
    }
}

isolated function handleMockOperation(string operation, map<json> input) returns json|http:Response {
    match operation {
        "CreateQueue" => {
            string name = input["QueueName"].toString();
            lock {
                if !mockQueues.hasKey(name) {
                    mockQueues[name] = [];
                }
            }
            return {QueueUrl: string `${MOCK_SQS_ENDPOINT}/${MOCK_ACCOUNT}/${name}`};
        }
        "PurgeQueue" => {
            string name = mockQueueName(input);
            lock {
                mockQueues[name] = [];
            }
            return {};
        }
        "SendMessage" => {
            return mockSend(mockQueueName(input), input);
        }
        "SendMessageBatch" => {
            return mockSendBatch(mockQueueName(input), input);
        }
        "ReceiveMessage" => {
            return mockReceive(mockQueueName(input), input);
        }
        "DeleteMessage" => {
            boolean deleted = mockDelete(mockQueueName(input), input["ReceiptHandle"].toString());
            return deleted ? {} : mockError("ReceiptHandleIsInvalid", "The receipt handle is not valid");
        }
        "DeleteMessageBatch" => {
            return mockDeleteBatch(mockQueueName(input), input);
        }
        "ChangeMessageVisibility" => {
            int|error timeout = int:fromString(input["VisibilityTimeout"].toString());
            boolean changed = mockChangeVisibility(mockQueueName(input), input["ReceiptHandle"].toString(),
                    timeout is int ? timeout : 0);
            return changed ? {} : mockError("ReceiptHandleIsInvalid", "The receipt handle is not valid");
        }
        "GetQueueUrl" => {
            string name = input["QueueName"].toString();
            return mockQueueExists(name) ? {QueueUrl: mockUrlOf(name)}
                : mockError("QueueDoesNotExist", "The specified queue does not exist");
        }
        "ListQueues" => {
            string[] urls;
            lock {
                urls = (from string name in mockQueues.keys() select mockUrlOf(name)).cloneReadOnly();
            }
            return {QueueUrls: urls};
        }
        "DeleteQueue" => {
            string name = mockQueueName(input);
            lock {
                _ = mockQueues.removeIfHasKey(name);
            }
            return {};
        }
        "GetQueueAttributes" | "SetQueueAttributes" | "TagQueue" | "UntagQueue" | "ListQueueTags" => {
            if !mockQueueExists(mockQueueName(input)) {
                return mockError("QueueDoesNotExist", "The specified queue does not exist");
            }
            if operation == "GetQueueAttributes" {
                return {Attributes: {VisibilityTimeout: "30"}};
            }
            return operation == "ListQueueTags" ? {Tags: {team: "observability"}} : {};
        }
        "StartMessageMoveTask" => {
            return {TaskHandle: nextMockId("task")};
        }
        "CancelMessageMoveTask" => {
            return {ApproximateNumberOfMessagesMoved: 0};
        }
    }
    return mockError("UnsupportedOperation", string `The mock does not implement ${operation}`);
}

isolated function mockQueueName(map<json> input) returns string {
    string queueUrl = input["QueueUrl"].toString();
    int? slash = queueUrl.lastIndexOf("/");
    return slash is int ? queueUrl.substring(slash + 1) : queueUrl;
}

isolated function mockSend(string queue, map<json> input) returns json|http:Response {
    string body = input["MessageBody"].toString();
    readonly & map<json> attributes = mockAttributesOf(input["MessageAttributes"]).cloneReadOnly();
    string messageId = nextMockId("msg");
    int sentTimestamp = time:utcNow()[0] * 1000;
    boolean queued = false;
    lock {
        MockMessage[]? messages = mockQueues[queue];
        if messages !is () {
            messages.push({messageId, body, attributes, sentTimestamp});
            queued = true;
        }
    }
    if !queued {
        return mockError("QueueDoesNotExist", "The specified queue does not exist");
    }
    map<json> result = {MessageId: messageId, MD5OfMessageBody: md5Hex(body)};
    if attributes.length() > 0 {
        result["MD5OfMessageAttributes"] = attributesMd5(attributes);
    }
    return result;
}

isolated function mockQueueExists(string queue) returns boolean {
    lock {
        return mockQueues.hasKey(queue);
    }
}

isolated function mockSendBatch(string queue, map<json> input) returns json|http:Response {
    if !mockQueueExists(queue) {
        return mockError("QueueDoesNotExist", "The specified queue does not exist");
    }
    json[] successful = [];
    json[] failed = [];
    json entries = input["Entries"];
    if entries !is json[] {
        return mockError("EmptyBatchRequest", "No entries");
    }
    foreach json entry in entries {
        if entry !is map<json> {
            continue;
        }
        string id = entry["Id"].toString();
        string body = entry["MessageBody"].toString();
        if body == MOCK_FAIL_BODY {
            failed.push({Id: id, Code: "InternalError", SenderFault: false, Message: "Simulated failure"});
            continue;
        }
        json|http:Response sent = mockSend(queue, entry);
        if sent is map<json> {
            map<json> result = {Id: id, MessageId: sent["MessageId"], MD5OfMessageBody: sent["MD5OfMessageBody"]};
            if sent.hasKey("MD5OfMessageAttributes") {
                result["MD5OfMessageAttributes"] = sent["MD5OfMessageAttributes"];
            }
            successful.push(result);
        } else {
            failed.push({Id: id, Code: "QueueDoesNotExist", SenderFault: true, Message: "No queue"});
        }
    }
    return {Successful: successful, Failed: failed};
}

isolated function mockReceive(string queue, map<json> input) returns json|http:Response {
    int maxMessages = intOf(input["MaxNumberOfMessages"], 1);
    int visibility = intOf(input["VisibilityTimeout"], 30);
    readonly & string[] attributeNames = stringsOf(input["MessageAttributeNames"]).cloneReadOnly();
    readonly & string[] systemNames = stringsOf(input["MessageSystemAttributeNames"]).cloneReadOnly();
    decimal now = time:monotonicNow();
    json[]? received = ();
    lock {
        MockMessage[]? messages = mockQueues[queue];
        json[] items = [];
        foreach MockMessage message in messages ?: [] {
            if items.length() >= maxMessages {
                break;
            }
            if message.invisibleUntil > now {
                continue;
            }
            message.receiveCount += 1;
            message.receiptHandle = nextMockId("rh");
            message.invisibleUntil = now + <decimal>visibility;
            map<json> selected = {};
            foreach [string, json] [name, value] in message.attributes.entries() {
                if isRequestedAttribute(name, attributeNames) {
                    selected[name] = value;
                }
            }
            map<json> item = {
                MessageId: message.messageId,
                ReceiptHandle: message.receiptHandle,
                MD5OfBody: md5Hex(message.body),
                Body: message.body
            };
            if selected.length() > 0 {
                item["MessageAttributes"] = selected.clone();
                item["MD5OfMessageAttributes"] = attributesMd5(selected);
            }
            if systemNames.length() > 0 {
                item["Attributes"] = {
                    ApproximateReceiveCount: message.receiveCount.toString(),
                    SentTimestamp: message.sentTimestamp.toString()
                };
            }
            items.push(item.clone());
        }
        if messages !is () {
            received = items.cloneReadOnly();
        }
    }
    if received is () {
        return mockError("QueueDoesNotExist", "The specified queue does not exist");
    }
    return received.length() == 0 ? {} : {Messages: received};
}

isolated function mockDelete(string queue, string receiptHandle) returns boolean {
    lock {
        MockMessage[]? messages = mockQueues[queue];
        if messages is () {
            return false;
        }
        foreach int i in 0 ..< messages.length() {
            if messages[i].receiptHandle == receiptHandle {
                if messages[i].body == MOCK_UNDELETABLE_BODY {
                    return false;
                }
                _ = messages.remove(i);
                return true;
            }
        }
        return false;
    }
}

isolated function mockDeleteBatch(string queue, map<json> input) returns json|http:Response {
    if !mockQueueExists(queue) {
        return mockError("QueueDoesNotExist", "The specified queue does not exist");
    }
    json[] successful = [];
    json[] failed = [];
    json entries = input["Entries"];
    if entries is json[] {
        foreach json entry in entries {
            if entry is map<json> {
                string id = entry["Id"].toString();
                if mockDelete(queue, entry["ReceiptHandle"].toString()) {
                    successful.push({Id: id});
                } else {
                    failed.push({Id: id, Code: "ReceiptHandleIsInvalid", SenderFault: true,
                        Message: "The receipt handle is not valid"});
                }
            }
        }
    }
    return {Successful: successful, Failed: failed};
}

isolated function mockChangeVisibility(string queue, string receiptHandle, int timeout) returns boolean {
    lock {
        MockMessage[]? messages = mockQueues[queue];
        if messages is () {
            return false;
        }
        foreach MockMessage message in messages {
            if message.receiptHandle == receiptHandle {
                message.invisibleUntil = time:monotonicNow() + <decimal>timeout;
                return true;
            }
        }
        return false;
    }
}

// SQS matches All, .*, an exact name and a prefix up to its dot (orders.*)
isolated function isRequestedAttribute(string name, string[] requested) returns boolean {
    foreach string pattern in requested {
        if pattern == "All" || pattern == ".*" || pattern == name {
            return true;
        }
        if pattern.endsWith(".*") && name.startsWith(pattern.substring(0, pattern.length() - 1)) {
            return true;
        }
    }
    return false;
}

isolated function mockAttributesOf(json attributes) returns map<json> {
    return attributes is map<json> ? attributes : {};
}

isolated function intOf(json value, int defaultValue) returns int {
    if value is int {
        return value;
    }
    return defaultValue;
}

isolated function stringsOf(json value) returns string[] {
    string[] result = [];
    if value is json[] {
        foreach json item in value {
            result.push(item.toString());
        }
    }
    return result;
}

isolated function mockError(string code, string message) returns http:Response {
    http:Response response = new;
    response.statusCode = 400;
    response.setHeader("x-amzn-query-error", string `${code};Sender`);
    response.setTextPayload({__type: string `com.amazonaws.sqs#${code}`, message}.toJsonString(),
            "application/x-amz-json-1.0");
    return response;
}

isolated function md5Hex(string value) returns string {
    return crypto:hashMd5(value.toBytes()).toBase16();
}

// The digest SQS returns for message attributes: for each attribute in name order, the length-prefixed name and data
// type, then a transport byte of 1 and the length-prefixed string value, or 2 and the length-prefixed binary value
isolated function attributesMd5(map<json> attributes) returns string {
    byte[] buffer = [];
    string[] names = attributes.keys().sort(key = isolated function(string name) returns string => name);
    foreach string name in names {
        json attribute = attributes[name];
        if attribute !is map<json> {
            continue;
        }
        appendLengthPrefixed(buffer, name.toBytes());
        appendLengthPrefixed(buffer, attribute["DataType"].toString().toBytes());
        json stringValue = attribute["StringValue"];
        json binaryValue = attribute["BinaryValue"];
        if stringValue is string {
            buffer.push(1);
            appendLengthPrefixed(buffer, stringValue.toBytes());
        } else if binaryValue is string {
            // The JSON protocol carries binary values base64-encoded
            byte[]|error bytes = array:fromBase64(binaryValue);
            buffer.push(2);
            appendLengthPrefixed(buffer, bytes is byte[] ? bytes : []);
        }
    }
    return crypto:hashMd5(buffer).toBase16();
}

isolated function appendLengthPrefixed(byte[] buffer, byte[] value) {
    int length = value.length();
    buffer.push(<byte>((length >> 24) & 0xff), <byte>((length >> 16) & 0xff), <byte>((length >> 8) & 0xff),
            <byte>(length & 0xff));
    buffer.push(...value);
}

isolated function mockUrlOf(string queue) returns string => string `${MOCK_SQS_ENDPOINT}/${MOCK_ACCOUNT}/${queue}`;

isolated function mockQueueDepth(string queue) returns int {
    lock {
        MockMessage[]? messages = mockQueues[queue];
        return messages is () ? 0 : messages.length();
    }
}
