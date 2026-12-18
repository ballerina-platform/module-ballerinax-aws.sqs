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

import io.ballerina.runtime.observability.ObserverContext;

import static io.ballerina.lib.aws.sqs.observability.SqsObservabilityConstants.NONE;

/**
 * Observer context of an {@code event_*} metric, with the identity and server tags set.
 *
 * @since 5.1.0
 */
class SqsEventObserverContext extends ObserverContext {

    SqsEventObserverContext(String type, String serverAddress, String serverPort) {
        addTag(SqsObservabilityConstants.TAG_MODULE, SqsObservabilityConstants.MODULE_SQS);
        addTag(SqsObservabilityConstants.TAG_PROTOCOL, SqsObservabilityConstants.PROTOCOL_HTTP);
        addTag(SqsObservabilityConstants.TAG_TYPE, type);
        addTag(SqsObservabilityConstants.TAG_SERVER_ADDRESS, serverAddress != null ? serverAddress : NONE);
        addTag(SqsObservabilityConstants.TAG_SERVER_PORT, serverPort != null ? serverPort : NONE);
    }

    SqsEventObserverContext(String type, String serverAddress, String serverPort, String destination) {
        this(type, serverAddress, serverPort);
        addTag(SqsObservabilityConstants.TAG_DESTINATION_TEMPLATE,
                destination != null && !destination.isEmpty() ? destination : NONE);
        addTag(SqsObservabilityConstants.TAG_DESTINATION_KIND, SqsObservabilityConstants.DESTINATION_KIND_QUEUE);
    }
}
